package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.TreeMap;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.scrape.EpisodeDetails;

/**
 * Episode names and stories, a season at a time, for series TMDB identified.
 *
 * <p>A season is asked for once, in the background, the first time one of its
 * episodes is listed, and kept in the state folder; until it has arrived, the
 * listing does without. A kept season is asked for again after a week, since
 * a season still running gains episodes.
 */
final class EpisodeGuide {

    private static final Logger LOG = Logger.getLogger(EpisodeGuide.class.getName());

    private static final Duration KEPT_FOR = Duration.ofDays(7);

    private final Path folder;
    private final BiFunction<Long, Integer, Optional<List<EpisodeDetails>>> fetch;
    private final Executor background;
    private final Map<String, Map<Integer, EpisodeDetails>> seasons = new ConcurrentHashMap<>();
    private final Set<String> asked = ConcurrentHashMap.newKeySet();
    private final Function<Long, Optional<Map<Integer, Integer>>> fetchSizes;
    private final Map<Long, Map<Integer, Integer>> sizes = new ConcurrentHashMap<>();

    /**
     * @param folder     where seasons are kept, one small file each
     * @param fetch      reads a season of a series from TMDB, by its id
     * @param background where seasons are fetched
     */
    EpisodeGuide(Path folder, BiFunction<Long, Integer, Optional<List<EpisodeDetails>>> fetch, Executor background) {
        this(folder, fetch, series -> Optional.empty(), background);
    }

    /** @param fetchSizes reads how many episodes each season of a series has */
    EpisodeGuide(Path folder, BiFunction<Long, Integer, Optional<List<EpisodeDetails>>> fetch,
            Function<Long, Optional<Map<Integer, Integer>>> fetchSizes, Executor background) {
        this.fetchSizes = fetchSizes;
        this.folder = folder;
        this.fetch = fetch;
        this.background = background;
    }

    /** The episode, if its season is at hand; otherwise its season is fetched for next time. */
    Optional<EpisodeDetails> episode(long seriesId, int season, int episode) {
        String key = seriesId + "-s" + season;
        Map<Integer, EpisodeDetails> known = seasons.get(key);
        if (known == null) {
            Path file = folder.resolve(key + ".json");
            Optional<Map<Integer, EpisodeDetails>> kept = read(file, season);
            if (kept.isPresent()) {
                known = kept.get();
                seasons.put(key, known);
            }
            if (kept.isEmpty() || isOld(file) || !isNamed(file)) {
                fetchLater(key, file, seriesId, season);
                // A fetch that is already done is as good as a kept season.
                known = seasons.getOrDefault(key, known);
            }
        }
        return known == null ? Optional.empty() : Optional.ofNullable(known.get(episode));
    }

    /**
     * A season, fetched now if it is not at hand: for work in the background,
     * which may wait.
     */
    Optional<List<EpisodeDetails>> seasonNow(long seriesId, int season) {
        String key = seriesId + "-s" + season;
        Path file = folder.resolve(key + ".json");
        Map<Integer, EpisodeDetails> known = seasons.get(key);
        if (known == null) {
            known = read(file, season).orElse(null);
        }
        if (known == null || isOld(file) || !isNamed(file)) {
            Optional<List<EpisodeDetails>> fetched = fetch.apply(seriesId, season);
            if (fetched.isPresent()) {
                Map<Integer, EpisodeDetails> byNumber = new LinkedHashMap<>();
                fetched.get().forEach(details -> byNumber.put(details.episode(), details));
                write(file, fetched.get());
                known = byNumber;
            }
        }
        if (known == null) {
            return Optional.empty();
        }
        seasons.put(key, known);
        return Optional.of(List.copyOf(known.values()));
    }

    /** How many episodes each season has, fetched now if not at hand. */
    Optional<Map<Integer, Integer>> seasonSizesNow(long seriesId) {
        Map<Integer, Integer> known = sizes.get(seriesId);
        if (known != null) {
            return Optional.of(known);
        }
        Path file = folder.resolve(seriesId + "-seasons.json");
        Optional<Map<Integer, Integer>> found = readSizes(file).filter(kept -> !isOld(file))
                .or(() -> fetchSizes.apply(seriesId).map(fetched -> {
                    writeSizes(file, fetched);
                    return fetched;
                }));
        found.ifPresent(present -> sizes.put(seriesId, present));
        return found;
    }

    /**
     * The episode a number counting from the series' first names, as "Ordinatory
     * 121" does: its season worked out from how many episodes each has. Only
     * a number past the first season counts so: a smaller one is as likely
     * an episode of a season of its own.
     */
    Optional<EpisodeDetails> counted(long seriesId, int number) {
        Optional<Map<Integer, Integer>> perSeason = seasonSizes(seriesId);
        if (perSeason.isEmpty()) {
            return Optional.empty();
        }
        Optional<Integer> firstSeason = perSeason.get().entrySet().stream()
                .filter(season -> season.getKey() >= 1).min(Map.Entry.comparingByKey()).map(Map.Entry::getValue);
        if (firstSeason.isEmpty() || number <= firstSeason.get()) {
            return Optional.empty();
        }
        int before = 0;
        for (Map.Entry<Integer, Integer> season : new TreeMap<>(perSeason.get()).entrySet()) {
            if (season.getKey() < 1) {
                continue;
            }
            if (number <= before + season.getValue()) {
                return episode(seriesId, season.getKey(), number - before);
            }
            before += season.getValue();
        }
        return Optional.empty();
    }

    /** How many episodes each season has, once fetched; kept beside the seasons. */
    private Optional<Map<Integer, Integer>> seasonSizes(long seriesId) {
        Map<Integer, Integer> known = sizes.get(seriesId);
        if (known != null) {
            return Optional.of(known);
        }
        Path file = folder.resolve(seriesId + "-seasons.json");
        Optional<Map<Integer, Integer>> kept = readSizes(file);
        kept.ifPresent(found -> sizes.put(seriesId, found));
        if ((kept.isEmpty() || isOld(file)) && asked.add(seriesId + "-seasons")) {
            try {
                background.execute(() -> fetchSizes.apply(seriesId).ifPresent(found -> {
                    sizes.put(seriesId, found);
                    writeSizes(file, found);
                }));
            } catch (RejectedExecutionException e) {
                asked.remove(seriesId + "-seasons");
            }
        }
        return Optional.ofNullable(sizes.get(seriesId)).or(() -> kept);
    }

    private static Optional<Map<Integer, Integer>> readSizes(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            Map<Integer, Integer> found = new TreeMap<>();
            for (JsonObject item : Json.parseObject(Files.readString(file, StandardCharsets.UTF_8))
                    .objectArray("seasons")) {
                Optional<Long> season = item.longValue("season");
                Optional<Long> episodes = item.longValue("episodes");
                if (season.isPresent() && episodes.isPresent()) {
                    found.put(season.get().intValue(), episodes.get().intValue());
                }
            }
            return Optional.of(found);
        } catch (IOException | JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static void writeSizes(Path file, Map<Integer, Integer> found) {
        List<JsonValue> items = new ArrayList<>();
        new TreeMap<>(found).forEach((season, episodes) -> items.add(new JsonObject(Map.of(
                "season", new JsonNumber(season), "episodes", new JsonNumber(episodes)))));
        keep(file, new JsonObject(Map.of("seasons", new JsonArray(items))));
    }

    private void fetchLater(String key, Path file, long seriesId, int season) {
        if (!asked.add(key)) {
            return;
        }
        try {
            background.execute(() -> fetch.apply(seriesId, season).ifPresent(episodes -> {
                Map<Integer, EpisodeDetails> byNumber = new LinkedHashMap<>();
                episodes.forEach(details -> byNumber.put(details.episode(), details));
                seasons.put(key, byNumber);
                write(file, episodes);
            }));
        } catch (RejectedExecutionException e) {
            asked.remove(key);
        }
    }

    /**
     * Whether a kept season was fetched with names in the series' own language
     * where English has only placeholders, and with each episode's length;
     * one kept before is fetched again.
     */
    private static boolean isNamed(Path file) {
        try {
            JsonObject kept = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            return kept.booleanValue("named", false) && kept.booleanValue("runtimes", false);
        } catch (IOException | JsonException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isOld(Path file) {
        try {
            return Files.getLastModifiedTime(file).toInstant().isBefore(Instant.now().minus(KEPT_FOR));
        } catch (IOException e) {
            return true;
        }
    }

    private static Optional<Map<Integer, EpisodeDetails>> read(Path file, int season) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            Map<Integer, EpisodeDetails> byNumber = new LinkedHashMap<>();
            for (JsonObject item : Json.parseObject(Files.readString(file, StandardCharsets.UTF_8))
                    .objectArray("episodes")) {
                Optional<Long> number = item.longValue("episode");
                Optional<String> name = item.nonBlankString("name");
                if (number.isPresent() && name.isPresent()) {
                    byNumber.put(number.get().intValue(), new EpisodeDetails(season, number.get().intValue(),
                            name.get(), item.nonBlankString("overview"),
                            item.longValue("runtime").map(Long::intValue).orElse(0)));
                }
            }
            return Optional.of(byNumber);
        } catch (IOException | JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static void write(Path file, List<EpisodeDetails> episodes) {
        List<JsonValue> items = new ArrayList<>();
        for (EpisodeDetails details : episodes) {
            Map<String, JsonValue> item = new LinkedHashMap<>();
            item.put("episode", new JsonNumber(details.episode()));
            item.put("name", new JsonString(details.name()));
            details.overview().ifPresent(overview -> item.put("overview", new JsonString(overview)));
            if (details.runtimeMinutes() > 0) {
                item.put("runtime", new JsonNumber(details.runtimeMinutes()));
            }
            items.add(new JsonObject(item));
        }
        keep(file, new JsonObject(Map.of("episodes", new JsonArray(items), "named", new JsonBoolean(true),
                "runtimes", new JsonBoolean(true))));
    }

    /** One writer at a time: a season fetched in the background and on demand at once is kept once. */
    private static synchronized void keep(Path file, JsonObject document) {
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(file.getFileName() + ".part");
            Files.writeString(partial, Json.write(document), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the episodes in " + file + ": " + e.getMessage());
        }
    }
}
