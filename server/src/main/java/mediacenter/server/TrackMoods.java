package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * Each track's own moods and liveliness, as the text model knows the song,
 * rather than its album's: asked in the background about a batch of tracks
 * at a time, by their artist, album and title, and kept in the state folder.
 * Mixes order tracks by these where they are known.
 */
final class TrackMoods {

    private static final Logger LOG = Logger.getLogger(TrackMoods.class.getName());

    static final String FILE = "music-track-labels.json";

    /** Tracks told to the model at once. */
    static final int BATCH = 40;

    /** The rest between batches, and after a run of failures. */
    static final Duration REST = Duration.ofSeconds(5);
    static final Duration RESTING = Duration.ofMinutes(10);

    /** How long after a pass the music is looked through for tracks not labelled. */
    static final Duration AGAIN = Duration.ofHours(6);

    /** A track's moods, from the albums' list, and its energy, 1 (very quiet) to 5 (loud and fast). */
    record Label(List<String> moods, int energy) {
    }

    private final Path file;
    private final Path folder;
    private final SmartSoundtrack.Model model;
    private final Supplier<Soundtrack.Tracks> tracks;
    private final Map<String, Label> labels = new ConcurrentHashMap<>();
    private final Activity activity = new Activity();
    private volatile Thread thread;

    /**
     * @param folder the slideshows' music, whose tracks are labelled
     * @param tracks its tracks, as the soundtrack finds them
     */
    TrackMoods(Path stateDirectory, Path folder, SmartSoundtrack.Model model, Supplier<Soundtrack.Tracks> tracks) {
        this.file = stateDirectory.resolve(FILE);
        this.folder = folder.toAbsolutePath().normalize();
        this.model = model;
        this.tracks = tracks;
        read();
    }

    /** The track's own label, where it was given one. */
    Optional<Label> of(Path track) {
        Path file = track.toAbsolutePath().normalize();
        if (!file.startsWith(folder)) {
            return Optional.empty();
        }
        return Optional.ofNullable(labels.get(folder.relativize(file).toString().replace('\\', '/')));
    }

    /** What the labelling is doing, for the status page. */
    Activity activity() {
        return activity;
    }

    void start() {
        thread = Thread.ofVirtual().name("track-moods").start(this::run);
    }

    void stop() {
        Thread running = thread;
        if (running != null) {
            running.interrupt();
        }
    }

    private void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Soundtrack.Tracks found = tracks.get();
                if (!found.complete()) {
                    activity.working("Looking through the slideshows' music for its tracks", 0, 0);
                    Thread.sleep(Duration.ofSeconds(30));
                    continue;
                }
                int all = found.tracks().size();
                List<String> unlabelled = found.tracks().stream().filter(track -> !labels.containsKey(track)).toList();
                int done = 0;
                int failures = 0;
                for (int from = 0; from < unlabelled.size(); from += BATCH) {
                    List<String> batch = unlabelled.subList(from, Math.min(unlabelled.size(), from + BATCH));
                    activity.working(String.format("%,d of %,d tracks labelled", labelled(found), all),
                            labelled(found), all);
                    Map<String, Label> answered = label(batch);
                    if (answered.isEmpty()) {
                        if (++failures >= 3) {
                            LOG.info("The model is not labelling tracks; trying again later");
                            activity.resting("The model is not labelling tracks; it is let be for a while", RESTING);
                            Thread.sleep(RESTING);
                            failures = 0;
                        }
                    } else {
                        failures = 0;
                        labels.putAll(answered);
                        done += answered.size();
                        save();
                    }
                    Thread.sleep(REST);
                }
                int labelled = done;
                if (labelled > 0) {
                    LOG.info(() -> "Labelled " + labelled + " tracks with their own moods");
                }
                activity.waiting(String.format("%,d of %,d tracks labelled; the music is looked through again"
                        + " for new ones", labelled(found), all), labelled(found), all, Optional.of(AGAIN));
                Thread.sleep(AGAIN);
            }
        } catch (InterruptedException e) {
            // Stopped with the server; what was labelled is kept.
        }
    }

    /** How many of the tracks found have a label. */
    private long labelled(Soundtrack.Tracks found) {
        return found.tracks().stream().filter(labels::containsKey).count();
    }

    /** Asks about one batch; the labels answered, by track. */
    private Map<String, Label> label(List<String> batch) {
        Optional<JsonObject> answer = model.answer(prompt(batch), batch.size() + " tracks");
        return answer.map(found -> labels(found, batch)).orElse(Map.of());
    }

    static String prompt(List<String> batch) {
        StringBuilder prompt = new StringBuilder("Songs are being labelled so that a DJ can order them, one running "
                + "into the next. For each numbered track below (artist — album — title, from its folders), judge "
                + "the song itself, not its album as a whole.\n"
                + "Answer with JSON only: {\"tracks\": [{\"n\": number, \"moods\": [one to three of "
                + String.join(", ", SmartSoundtrack.MOODS) + "], \"energy\": a number from 1 (very quiet) to 5 "
                + "(loud and fast)}]}, one entry for each track. If you do not know a song, judge by its names.\n\n");
        for (int i = 0; i < batch.size(); i++) {
            prompt.append(i + 1).append(": ").append(described(batch.get(i))).append('\n');
        }
        return prompt.toString();
    }

    /** "Artist — Album — Title" from "Artist/Album/03 - Title.mp3". */
    static String described(String track) {
        List<String> parts = List.of(track.split("/"));
        List<String> folders = parts.subList(0, parts.size() - 1);
        String title = MusicFiles.title(parts.getLast(), folders);
        List<String> named = new ArrayList<>(folders);
        named.add(title);
        return String.join(" — ", named);
    }

    /** The labels in an answer, by track: moods only from the list, energy kept within 1 to 5. */
    static Map<String, Label> labels(JsonObject answer, List<String> batch) {
        Map<String, Label> found = new LinkedHashMap<>();
        if (!(answer.members().get("tracks") instanceof JsonArray entries)) {
            return found;
        }
        for (JsonValue entry : entries.elements()) {
            if (!(entry instanceof JsonObject item) || !(item.members().get("n") instanceof JsonNumber(double n))) {
                continue;
            }
            int index = (int) Math.round(n) - 1;
            if (index < 0 || index >= batch.size()) {
                continue;
            }
            Set<String> moods = new LinkedHashSet<>();
            if (item.members().get("moods") instanceof JsonArray list) {
                for (JsonValue value : list.elements()) {
                    if (value instanceof JsonString text) {
                        String mood = text.value().strip().toLowerCase(Locale.ROOT);
                        if (SmartSoundtrack.MOODS.contains(mood) && moods.size() < 3) {
                            moods.add(mood);
                        }
                    }
                }
            }
            if (moods.isEmpty()) {
                continue;
            }
            int energy = item.members().get("energy") instanceof JsonNumber(double value)
                    ? (int) Math.max(1, Math.min(5, Math.round(value))) : 3;
            found.put(batch.get(index), new Label(List.copyOf(moods), energy));
        }
        return found;
    }

    private synchronized void save() {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        labels.forEach((track, label) -> {
            Map<String, JsonValue> item = new LinkedHashMap<>();
            item.put("m", new JsonArray(label.moods().stream().<JsonValue>map(JsonString::new).toList()));
            item.put("e", new JsonNumber(label.energy()));
            members.put(track, new JsonObject(item));
        });
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the tracks' labels in " + file + ": " + e.getMessage());
        }
    }

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)).members().forEach((track, value) -> {
                if (value instanceof JsonObject item && item.members().get("m") instanceof JsonArray moods
                        && item.members().get("e") instanceof JsonNumber(double energy)) {
                    List<String> names = moods.elements().stream().filter(JsonString.class::isInstance)
                            .map(mood -> ((JsonString) mood).value()).toList();
                    labels.put(track, new Label(names, (int) energy));
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not read the tracks' labels in " + file);
        }
    }
}
