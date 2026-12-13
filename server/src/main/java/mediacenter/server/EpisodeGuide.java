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

    /**
     * @param folder     where seasons are kept, one small file each
     * @param fetch      reads a season of a series from TMDB, by its id
     * @param background where seasons are fetched
     */
    EpisodeGuide(Path folder, BiFunction<Long, Integer, Optional<List<EpisodeDetails>>> fetch, Executor background) {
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
            if (kept.isEmpty() || isOld(file)) {
                fetchLater(key, file, seriesId, season);
            }
        }
        return known == null ? Optional.empty() : Optional.ofNullable(known.get(episode));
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
                            name.get(), item.nonBlankString("overview")));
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
            items.add(new JsonObject(item));
        }
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(file.getFileName() + ".part");
            Files.writeString(partial, Json.write(new JsonObject(Map.of("episodes", new JsonArray(items)))),
                    StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the episodes in " + file + ": " + e.getMessage());
        }
    }
}
