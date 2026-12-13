package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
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
import mediacenter.media.ExifFacts;
import mediacenter.media.ExifFacts.Position;

/**
 * What is shown beside a photograph besides its date: where it was taken,
 * named from its GPS position, and a line about it a vision model wrote. The
 * lines are written when a photograph is first shown, or about to be, and kept
 * on the server's disk.
 */
final class PhotoNotes {

    private static final Logger LOG = Logger.getLogger(PhotoNotes.class.getName());

    /** Lines written at once. */
    static final int DESCRIBING_AT_ONCE = 2;

    /** Lines waiting beyond those; more are asked for again when the page asks again. */
    static final int WAITING = 6;

    /** Positions remembered, so stepping back and forth reads no header twice. */
    static final int POSITIONS_KEPT = 4096;

    /**
     * Writes a line about a photograph given as a small JPEG, told what is
     * known about it; an empty line when there is nothing particular to say.
     */
    @FunctionalInterface
    interface Describer {
        Optional<String> describe(byte[] jpeg, String known);
    }

    /**
     * Labels are written told what is known about the photograph, and say
     * nothing rather than something that would fit any; those labelled
     * before that are labelled again, kept meanwhile for finding.
     */
    static final int LABELS_VERSION = 2;

    /**
     * What is kept about a photograph labelled for finding it: the model's
     * line, tags and count of people, and where and when it was taken.
     */
    record Labelled(String description, List<String> tags, int people, Optional<String> place, long taken) {
        Labelled {
            tags = List.copyOf(tags);
        }
    }

    /** Labels kept on disk after so many more. */
    static final int LABELS_SAVED_EVERY = 25;

    static final String LABELS_FILE = "photo-labels.json";

    /** A photograph's line: written, or being written. */
    record Description(Optional<String> text, boolean describing) {
    }

    private final Path file;
    private final Optional<Describer> describer;
    private final Optional<Places> places;
    private final Function<Path, Optional<Path>> smallCopy;
    private final Map<String, String> lines = new ConcurrentHashMap<>();
    private final Path labelsFile;
    private final Map<String, Labelled> labels = new ConcurrentHashMap<>();
    /** The photographs labelled as they are labelled now, by key. */
    private final Set<String> current = ConcurrentHashMap.newKeySet();
    private int unsavedLabels;
    private final Set<String> failed = ConcurrentHashMap.newKeySet();
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final Semaphore describing = new Semaphore(DESCRIBING_AT_ONCE);
    private final Map<String, Optional<Position>> positions = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Optional<Position>> eldest) {
            return size() > POSITIONS_KEPT;
        }
    };
    private volatile boolean changed;

    /**
     * @param smallCopy a small copy of a photograph, for the model to look at
     */
    PhotoNotes(Path file, Optional<Describer> describer, Optional<Places> places,
            Function<Path, Optional<Path>> smallCopy) {
        this.file = file;
        this.describer = describer;
        this.places = places;
        this.smallCopy = smallCopy;
        this.labelsFile = file.resolveSibling(LABELS_FILE);
        read();
        readLabels();
    }

    /** Where the photograph was taken, named; empty without a position, a list of towns, or a town near. */
    Optional<String> place(Path photo, String key) {
        if (places.isEmpty()) {
            return Optional.empty();
        }
        Optional<Position> position;
        synchronized (positions) {
            position = positions.get(key);
        }
        if (position == null) {
            position = ExifFacts.read(photo).position();
            synchronized (positions) {
                positions.put(key, position);
            }
        }
        return position.flatMap(places.get()::name);
    }

    /** The photograph's line if it was written already; nothing is set to be written. */
    Optional<String> written(String key) {
        return Optional.ofNullable(lines.get(key))
                .or(() -> current.contains(key) ? Optional.ofNullable(labels.get(key)).map(Labelled::description)
                        : Optional.empty());
    }

    // -- labels, for finding photographs ---------------------------------------------

    /** Whether the photograph is labelled as photographs are labelled now. */
    boolean labelled(String key) {
        return current.contains(key);
    }

    int labelledCount() {
        return labels.size();
    }

    /** Every photograph labelled, by its key: its path, size and time. */
    Map<String, Labelled> labels() {
        return Map.copyOf(labels);
    }

    /** Keeps a photograph's label, on disk with the next few. */
    void remember(String key, Labelled label) {
        labels.put(key, label);
        current.add(key);
        boolean due;
        synchronized (this) {
            due = ++unsavedLabels >= LABELS_SAVED_EVERY;
        }
        if (due) {
            saveLabels();
        }
    }

    synchronized void saveLabels() {
        if (unsavedLabels == 0) {
            return;
        }
        unsavedLabels = 0;
        Map<String, JsonValue> members = new LinkedHashMap<>();
        labels.forEach((key, label) -> {
            Map<String, JsonValue> entry = new LinkedHashMap<>();
            entry.put("d", new JsonString(label.description()));
            entry.put("t", new JsonArray(label.tags().stream().<JsonValue>map(JsonString::new).toList()));
            entry.put("p", new JsonNumber(label.people()));
            label.place().ifPresent(place -> entry.put("w", new JsonString(place)));
            entry.put("at", new JsonNumber(label.taken()));
            if (current.contains(key)) {
                entry.put("v", new JsonNumber(LABELS_VERSION));
            }
            members.put(key, new JsonObject(entry));
        });
        try {
            Files.createDirectories(labelsFile.getParent());
            Path partial = labelsFile.resolveSibling(LABELS_FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, labelsFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the photographs' labels in " + labelsFile + ": " + e.getMessage());
        }
    }

    private void readLabels() {
        if (!Files.isRegularFile(labelsFile)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(labelsFile, StandardCharsets.UTF_8)).members().forEach((key, value) -> {
                if (value instanceof JsonObject entry) {
                    // A line left empty, as now it may be, is a label all the same.
                    entry.string("d").ifPresent(description -> {
                        List<String> tags = new ArrayList<>();
                        entry.get("t").ifPresent(list -> {
                            if (list instanceof JsonArray array) {
                                array.elements().forEach(item -> {
                                    if (item instanceof JsonString(String tag)) {
                                        tags.add(tag);
                                    }
                                });
                            }
                        });
                        int people = entry.get("p").map(n -> n instanceof JsonNumber(double d) ? (int) d : 0).orElse(0);
                        long taken = entry.get("at").map(n -> n instanceof JsonNumber(double d) ? (long) d : 0L).orElse(0L);
                        labels.put(key, new Labelled(description, tags, people, entry.nonBlankString("w"), taken));
                        if (entry.get("v").map(v -> v instanceof JsonNumber(double version)
                                && version >= LABELS_VERSION).orElse(false)) {
                            current.add(key);
                        }
                    });
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not read the photographs' labels in " + labelsFile, e);
        }
    }

    /**
     * The photograph's line, if written; else it is set to be written, unless
     * it could not be before.
     *
     * @param known what is known about it, told to the model
     */
    Description description(Path photo, String key, Supplier<String> known) {
        // Still being written, or not yet kept on disk.
        if (pending.contains(key)) {
            return new Description(Optional.empty(), true);
        }
        String line = lines.get(key);
        if (line == null && current.contains(key)) {
            line = labels.get(key).description();
        }
        if (line != null) {
            return new Description(Optional.of(line), false);
        }
        if (describer.isEmpty() || failed.contains(key)) {
            return new Description(Optional.empty(), false);
        }
        if (pending.size() >= DESCRIBING_AT_ONCE + WAITING) {
            // Busy: the page asks again, and it is taken then.
            return new Description(Optional.empty(), true);
        }
        if (pending.add(key)) {
            Thread.ofVirtual().name("describing").start(() -> describe(photo, key, known));
        }
        return new Description(Optional.empty(), true);
    }

    private void describe(Path photo, String key, Supplier<String> known) {
        describing.acquireUninterruptibly();
        try {
            Optional<String> line = smallCopy.apply(photo).flatMap(copy -> {
                try {
                    return describer.get().describe(Files.readAllBytes(copy), known.get());
                } catch (IOException e) {
                    return Optional.empty();
                }
            });
            if (line.isPresent()) {
                lines.put(key, line.get());
                changed = true;
                save();
            } else {
                failed.add(key);
            }
        } catch (RuntimeException e) {
            failed.add(key);
            LOG.log(Level.INFO, () -> "Could not describe " + photo + ": " + e.getMessage());
        } finally {
            pending.remove(key);
            describing.release();
        }
    }

    /** Keeps the lines written, if any are new. */
    synchronized void save() {
        if (!changed) {
            return;
        }
        changed = false;
        Map<String, JsonValue> members = new LinkedHashMap<>();
        lines.forEach((key, line) -> members.put(key, new JsonString(line)));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(file.getFileName() + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the photographs' descriptions in " + file + ": " + e.getMessage());
        }
    }

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)).members().forEach((key, value) -> {
                if (value instanceof JsonString(String line)) {
                    lines.put(key, line);
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not read the photographs' descriptions in " + file);
        }
    }
}
