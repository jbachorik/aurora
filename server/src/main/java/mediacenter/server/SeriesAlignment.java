package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.media.EpisodeOrder;
import mediacenter.media.VideoFiles;
import mediacenter.scrape.EpisodeDetails;
import mediacenter.scrape.EpisodeTags;
import mediacenter.scrape.NamingConventions;
import mediacenter.scrape.OllamaTitleService;
import mediacenter.scrape.SeriesEvidenceCollector;
import mediacenter.server.EpisodeAlignment.Slot;
import mediacenter.server.EpisodeAlignment.Video;

/**
 * The episodes a series' videos stand for where their names do not say, worked
 * out once for the whole series by {@link EpisodeAlignment} and kept in the
 * state folder, one file per series folder. It is worked out again only when
 * the videos or TMDB's episode list change, so the judge is asked once.
 */
final class SeriesAlignment {

    private static final Logger LOG = Logger.getLogger(SeriesAlignment.class.getName());

    /** How far below the series folder its videos may be: season, and a disc or part folder. */
    static final int DEPTH = 2;

    /** The longest stretch put to the judge; a longer one is past its care. */
    static final int MOST_ASKED = 160;

    private static final Duration JUDGE_TIMEOUT = Duration.ofMinutes(3);

    private final Path folder;
    private final EpisodeGuide guide;
    private final Executor executor;
    private final Supplier<EpisodeAlignment.Judge> judge;
    private final Map<Path, Map<String, int[]>> known = new ConcurrentHashMap<>();
    private final Set<Path> started = ConcurrentHashMap.newKeySet();

    /**
     * @param folder where the alignments are kept
     * @param judge  the judge of the moment, from the settings of the moment
     */
    SeriesAlignment(Path folder, EpisodeGuide guide, Executor executor, Supplier<EpisodeAlignment.Judge> judge) {
        this.folder = folder;
        this.guide = guide;
        this.executor = executor;
        this.judge = judge;
    }

    /**
     * Where a series' video stands, as season, episode and part (0 for a whole
     * episode, 1 or 2 for a double's halves), if the alignment placed it.
     */
    Optional<int[]> placed(Path seriesFolder, Path video) {
        Map<String, int[]> placed = known.computeIfAbsent(seriesFolder,
                key -> read(fileFor(key)).map(Kept::placed).orElse(Map.of()));
        return Optional.ofNullable(placed.get(relative(seriesFolder, video)));
    }

    /**
     * Works out a series' alignment in the background, once while the server
     * runs; with the videos and episode list as they were, it is only read back.
     *
     * @param own where a video's own name places it, given the season its folder names
     */
    void request(Path seriesFolder, long seriesId, BiFunction<Path, Optional<Integer>, Optional<int[]>> own) {
        if (!started.add(seriesFolder)) {
            return;
        }
        executor.execute(() -> {
            try {
                work(seriesFolder, seriesId, own);
            } catch (RuntimeException e) {
                LOG.log(Level.INFO, e, () -> "Could not line up the episodes of " + seriesFolder);
            }
        });
    }

    private void work(Path seriesFolder, long seriesId, BiFunction<Path, Optional<Integer>, Optional<int[]>> own) {
        List<Slot> slots = slots(seriesId);
        if (slots.isEmpty()) {
            return;
        }
        List<Path> files = videos(seriesFolder);
        String fingerprint = fingerprint(seriesId, seriesFolder, files, slots);
        Path file = fileFor(seriesFolder);
        Optional<Kept> kept = read(file);
        if (kept.isPresent() && kept.get().fingerprint().equals(fingerprint)) {
            known.put(seriesFolder, kept.get().placed());
            return;
        }
        Optional<Map<String, int[]>> renumbered = renumbered(seriesFolder, files, slots);
        if (renumbered.isPresent()) {
            write(file, seriesFolder, fingerprint, renumbered.get());
            known.put(seriesFolder, renumbered.get());
            LOG.info(() -> "Numbered " + renumbered.get().size() + " episodes of " + seriesFolder.getFileName()
                    + " by TMDB's seasons, which the disk numbers differently");
            return;
        }
        // Seasons whose double episodes the disk holds as two files each are
        // placed by their order alone, the files' own tags counting past the merge.
        Map<String, int[]> placed = new LinkedHashMap<>();
        List<Path> rest = new ArrayList<>(files);
        Map<Integer, List<Path>> bySeason = new TreeMap<>();
        for (Path video : files) {
            diskSeason(seriesFolder, video).ifPresent(season ->
                    bySeason.computeIfAbsent(season, key -> new ArrayList<>()).add(video));
        }
        bySeason.forEach((season, videos) -> {
            List<Slot> ofSeason = slots.stream().filter(slot -> slot.season() == season).toList();
            EpisodeAlignment.splitDoubles(ofSeason, videos.size()).ifPresent(split -> {
                for (int i = 0; i < videos.size(); i++) {
                    Slot slot = split.get(i);
                    placed.put(relative(seriesFolder, videos.get(i)),
                            new int[] {slot.season(), slot.episode(), slot.part()});
                }
                rest.removeAll(videos);
            });
        });
        List<Slot> restSlots = slots.stream().filter(slot -> placed.values().stream()
                .noneMatch(place -> place[0] == slot.season())).toList();
        Map<Long, Integer> index = new LinkedHashMap<>();
        for (int i = 0; i < restSlots.size(); i++) {
            index.put(key(restSlots.get(i).season(), restSlots.get(i).episode()), i);
        }
        List<Video> videos = new ArrayList<>();
        for (Path video : rest) {
            OptionalInt anchor = own.apply(video, folderSeason(seriesFolder, video))
                    .map(place -> index.get(key(place[0], place[1])))
                    .map(OptionalInt::of).orElse(OptionalInt.empty());
            videos.add(new Video(relative(seriesFolder, video), video.getFileName().toString(), anchor));
        }
        Map<String, Slot> aligned = EpisodeAlignment.align(videos, restSlots, judge.get());
        aligned.forEach((path, slot) -> placed.put(path, new int[] {slot.season(), slot.episode(), slot.part()}));
        write(file, seriesFolder, fingerprint, placed);
        known.put(seriesFolder, placed);
        LOG.info(() -> "Lined up " + placed.size() + " episodes of " + seriesFolder.getFileName()
                + " with TMDB's list");
    }

    /**
     * Where the disk holds TMDB's seasons under other numbers, each video's
     * place in TMDB's: the same episode of TMDB's season of that turn. Only the
     * videos whose season changes are listed.
     */
    private static Optional<Map<String, int[]>> renumbered(Path seriesFolder, List<Path> files, List<Slot> slots) {
        List<Integer> diskSeasons = new ArrayList<>();
        for (Path video : files) {
            Optional<Integer> season = diskSeason(seriesFolder, video);
            if (season.isEmpty()) {
                return Optional.empty();
            }
            diskSeasons.add(season.get());
        }
        Map<Integer, Integer> sizes = new TreeMap<>();
        slots.forEach(slot -> sizes.merge(slot.season(), 1, Integer::sum));
        return EpisodeAlignment.renumbered(diskSeasons, sizes).map(seasons -> {
            Map<String, int[]> placed = new LinkedHashMap<>();
            Map<Integer, Integer> turn = new TreeMap<>();
            for (int i = 0; i < files.size(); i++) {
                int diskSeason = diskSeasons.get(i);
                int episode = turn.merge(diskSeason, 1, Integer::sum);
                int season = seasons.get(diskSeason);
                if (season != diskSeason) {
                    placed.put(relative(seriesFolder, files.get(i)), new int[] {season, episode, 0});
                }
            }
            return placed;
        });
    }

    /** The season a video is in on disk: its tag's, or its folder's. */
    private static Optional<Integer> diskSeason(Path seriesFolder, Path video) {
        return EpisodeTags.parse(video.getFileName().toString())
                .map(EpisodeTags.SeasonEpisode::season)
                .or(() -> folderSeason(seriesFolder, video));
    }

    /** Every episode TMDB lists for the series, specials left out, in order. */
    private List<Slot> slots(long seriesId) {
        Optional<Map<Integer, Integer>> sizes = guide.seasonSizesNow(seriesId);
        if (sizes.isEmpty()) {
            return List.of();
        }
        List<Slot> slots = new ArrayList<>();
        for (int season : new TreeMap<>(sizes.get()).keySet()) {
            if (season < 1) {
                continue;
            }
            for (EpisodeDetails details : guide.seasonNow(seriesId, season).orElse(List.of())) {
                slots.add(new Slot(details.season(), details.episode(), details.name(),
                        details.runtimeMinutes(), 0));
            }
        }
        slots.sort(Comparator.comparingInt(Slot::season).thenComparingInt(Slot::episode));
        return slots;
    }

    /** The series' videos in the order they stand: season folders by their season, then as listed. */
    static List<Path> videos(Path seriesFolder) {
        List<Path> found = new ArrayList<>();
        collect(seriesFolder, DEPTH, found);
        return found;
    }

    private static void collect(Path folder, int depth, List<Path> found) {
        List<Path> files = new ArrayList<>();
        List<Path> folders = new ArrayList<>();
        try (Stream<Path> children = Files.list(folder)) {
            children.forEach(child -> {
                if (Files.isDirectory(child)) {
                    folders.add(child);
                } else if (VideoFiles.isVideo(child)) {
                    files.add(child);
                }
            });
        } catch (IOException e) {
            return;
        }
        EpisodeOrder.sort(files, path -> path.getFileName().toString());
        found.addAll(files);
        if (depth > 0) {
            folders.sort(Comparator.<Path, Integer>comparing(
                            path -> SeriesEvidenceCollector.seasonWithin(path.getFileName().toString())
                                    .orElse(Integer.MAX_VALUE))
                    .thenComparing(path -> path.getFileName().toString(), EpisodeOrder.NATURAL));
            folders.forEach(child -> collect(child, depth - 1, found));
        }
    }

    /** The season the nearest folder between the series and the video names. */
    static Optional<Integer> folderSeason(Path seriesFolder, Path video) {
        for (Path folder = video.getParent(); folder != null && !folder.equals(seriesFolder);
                folder = folder.getParent()) {
            Optional<Integer> season = SeriesEvidenceCollector.seasonWithin(folder.getFileName().toString());
            if (season.isPresent()) {
                return season;
            }
        }
        return Optional.empty();
    }

    // -- the judge -------------------------------------------------------------

    /** The judge asking a language model. */
    static EpisodeAlignment.Judge askingModel(OllamaTitleService model) {
        return (videos, slots) -> {
            if (videos.size() > MOST_ASKED || slots.size() > MOST_ASKED) {
                return Optional.empty();
            }
            return model.answer(prompt(videos, slots), videos.get(0).path(), JUDGE_TIMEOUT)
                    .map(SeriesAlignment::pairs);
        };
    }

    /** The question put to the model. Pure, so tests can hold it still. */
    static String prompt(List<Video> videos, List<Slot> slots) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("Line up a TV series' video files with the episodes TMDB lists for it.\n")
                .append("Both lists are in order. Rules:\n")
                .append("- Keep the order: a later file never gets an earlier episode.\n")
                .append("- A file may say its episode by its title, a number, or only its place.\n")
                .append("- TMDB may lack episodes, number them differently or merge two into one; ")
                .append("the files may skip some.\n")
                .append("- Leave out a file you cannot place with some confidence.\n")
                .append(NamingConventions.SERIES).append('\n')
                .append("Files:\n");
        for (int i = 0; i < videos.size(); i++) {
            prompt.append(i).append(": ").append(videos.get(i).path()).append('\n');
        }
        prompt.append("\nEpisodes:\n");
        for (int i = 0; i < slots.size(); i++) {
            Slot slot = slots.get(i);
            prompt.append(i).append(": S").append(slot.season()).append('E').append(slot.episode())
                    .append(" \"").append(slot.name()).append("\"\n");
        }
        prompt.append("\nAnswer with JSON only: {\"pairs\": [[fileNumber, episodeNumber], ...]}");
        return prompt.toString();
    }

    /** Reads the model's pairs, skipping any that are not two numbers. */
    static Map<Integer, Integer> pairs(JsonObject answer) {
        Map<Integer, Integer> pairs = new LinkedHashMap<>();
        for (JsonValue pair : answer.get("pairs").filter(JsonArray.class::isInstance).map(value -> ((JsonArray) value).elements())
                .orElse(List.of())) {
            if (pair instanceof JsonArray both && both.elements().size() == 2
                    && both.elements().get(0) instanceof JsonNumber video
                    && both.elements().get(1) instanceof JsonNumber slot) {
                pairs.putIfAbsent((int) video.value(), (int) slot.value());
            }
        }
        return pairs;
    }

    // -- keeping ---------------------------------------------------------------

    private record Kept(String fingerprint, Map<String, int[]> placed) {
    }

    private Path fileFor(Path seriesFolder) {
        return folder.resolve(digest(seriesFolder.toString()).substring(0, 24) + ".json");
    }

    private static Optional<Kept> read(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            JsonObject document = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            Map<String, int[]> placed = new LinkedHashMap<>();
            document.get("episodes").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                    .ifPresent(episodes -> episodes.members().forEach((path, value) -> {
                if (value instanceof JsonArray place && place.elements().size() >= 2
                        && place.elements().get(0) instanceof JsonNumber season
                        && place.elements().get(1) instanceof JsonNumber episode) {
                    int part = place.elements().size() > 2 && place.elements().get(2) instanceof JsonNumber half
                            ? (int) half.value() : 0;
                    placed.put(path, new int[] {(int) season.value(), (int) episode.value(), part});
                }
            }));
            return Optional.of(new Kept(document.nonBlankString("fingerprint").orElse(""), Map.copyOf(placed)));
        } catch (IOException | JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static void write(Path file, Path seriesFolder, String fingerprint, Map<String, int[]> placed) {
        Map<String, JsonValue> episodes = new LinkedHashMap<>();
        placed.forEach((path, place) -> episodes.put(path, new JsonArray(List.of(
                new JsonNumber(place[0]), new JsonNumber(place[1]), new JsonNumber(place.length > 2 ? place[2] : 0)))));
        Map<String, JsonValue> document = new LinkedHashMap<>();
        document.put("folder", new JsonString(seriesFolder.toString()));
        document.put("fingerprint", new JsonString(fingerprint));
        document.put("episodes", new JsonObject(episodes));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(file.getFileName() + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(document)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, e, () -> "Could not keep the episode alignment of " + seriesFolder);
        }
    }

    private static String fingerprint(long seriesId, Path seriesFolder, List<Path> files, List<Slot> slots) {
        StringBuilder text = new StringBuilder().append(seriesId).append('\n');
        files.forEach(file -> text.append(relative(seriesFolder, file)).append('\n'));
        slots.forEach(slot -> text.append(slot.season()).append(':').append(slot.episode()).append(' ')
                .append(slot.name()).append(' ').append(slot.runtime()).append('\n'));
        return digest(text.toString());
    }

    private static String relative(Path seriesFolder, Path video) {
        return seriesFolder.relativize(video).toString().replace('\\', '/');
    }

    private static long key(int season, int episode) {
        return ((long) season << 32) | (episode & 0xffffffffL);
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
