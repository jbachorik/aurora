package mediacenter.ingest;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import mediacenter.json.JsonException;
import mediacenter.json.JsonFiles;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * The record of what has been ingested, so that nothing is ingested twice.
 *
 * <p>One entry per source file, recognised again by its path, size and
 * modification time — a file replaced by a different one under the same name
 * is a new file. An entry also remembers what is still owed: an original that
 * could not be moved out of the download folder because something still held
 * it open is tried again on every later run until it goes.
 *
 * <p>Unlike the caches, this file is the tool's memory of what it did to a
 * library, so a ledger that cannot be read stops the run rather than being
 * moved aside for an empty one — an empty ledger would ingest everything again.
 */
final class Ledger {

    /** How often a source that failed is tried again before it is left alone. */
    static final int MAX_ATTEMPTS = 3;

    enum Status {
        /** Converted and filed. */
        DONE,
        /** Filed, but from a damaged source: some of the running time is missing. */
        PARTIAL,
        /** Could not be converted; will be tried again, up to a limit. */
        FAILED
    }

    /**
     * @param destination     where the converted file was put; empty when it failed
     * @param originalPending whether the source still has to be moved away
     * @param originalTarget  where the source is to be moved, while that is pending
     * @param attempts        how many times conversion has been tried
     * @param note            what happened, for a person reading the file
     */
    record Entry(
            Path source,
            long size,
            long lastModified,
            Status status,
            Optional<Path> destination,
            boolean originalPending,
            Optional<Path> originalTarget,
            int attempts,
            String note,
            Instant at) {

        Entry withOriginalMoved() {
            return new Entry(source, size, lastModified, status, destination, false, Optional.empty(),
                    attempts, note, at);
        }
    }

    private final Path file;
    private final Map<Path, Entry> entries = new LinkedHashMap<>();
    private final Set<Path> foldersWithoutVideo = new LinkedHashSet<>();

    private Ledger(Path file) {
        this.file = file;
    }

    /**
     * @throws IOException when the ledger exists but cannot be read or understood
     */
    static Ledger open(Path file) throws IOException {
        Ledger ledger = new Ledger(file);
        Optional<JsonObject> document;
        try {
            document = JsonFiles.readObject(file);
        } catch (JsonException e) {
            throw new IOException("The ledger " + file + " is not valid JSON; fix or remove it by hand", e);
        }
        if (document.isPresent()) {
            for (JsonObject item : document.get().objectArray("files")) {
                readEntry(item).ifPresent(entry -> ledger.entries.put(entry.source(), entry));
            }
            for (JsonObject item : document.get().objectArray("foldersWithoutVideo")) {
                item.nonBlankString("path").map(Path::of).ifPresent(ledger.foldersWithoutVideo::add);
            }
        }
        return ledger;
    }

    Optional<Entry> find(Path source) {
        return Optional.ofNullable(entries.get(source));
    }

    /**
     * Whether this exact file needs nothing more done to it: it was filed, or
     * it has failed as often as it is going to be tried.
     */
    boolean isSettled(Path source, long size, long lastModified) {
        Entry entry = entries.get(source);
        if (entry == null || entry.size() != size || entry.lastModified() != lastModified) {
            return false;
        }
        return entry.status() != Status.FAILED || entry.attempts() >= MAX_ATTEMPTS;
    }

    /** How many times this exact file has been tried already. */
    int attempts(Path source, long size, long lastModified) {
        Entry entry = entries.get(source);
        return entry != null && entry.size() == size && entry.lastModified() == lastModified
                ? entry.attempts()
                : 0;
    }

    void record(Entry entry) {
        entries.put(entry.source(), entry);
    }

    List<Entry> entries() {
        return List.copyOf(entries.values());
    }

    /** Entries whose original is still waiting to be moved out of the download folder. */
    List<Entry> withPendingOriginals() {
        return entries.values().stream().filter(Entry::originalPending).toList();
    }

    /**
     * Notes a download folder that holds no video.
     *
     * @return whether this is the first time — the one time worth a log line
     */
    boolean noteFolderWithoutVideo(Path folder) {
        return foldersWithoutVideo.add(folder);
    }

    void save() throws IOException {
        List<JsonValue> files = new ArrayList<>();
        for (Entry entry : entries.values()) {
            Map<String, JsonValue> members = new LinkedHashMap<>();
            members.put("source", new JsonString(entry.source().toString()));
            members.put("size", new JsonNumber(entry.size()));
            members.put("modified", new JsonNumber(entry.lastModified()));
            members.put("status", new JsonString(entry.status().name()));
            entry.destination().ifPresent(path -> members.put("destination", new JsonString(path.toString())));
            members.put("originalPending", new JsonBoolean(entry.originalPending()));
            entry.originalTarget().ifPresent(path -> members.put("originalTarget", new JsonString(path.toString())));
            members.put("attempts", new JsonNumber(entry.attempts()));
            members.put("note", new JsonString(entry.note()));
            members.put("at", new JsonString(entry.at().toString()));
            files.add(new JsonObject(members));
        }
        List<JsonValue> folders = new ArrayList<>();
        for (Path folder : foldersWithoutVideo) {
            folders.add(new JsonObject(Map.of("path", new JsonString(folder.toString()))));
        }
        Map<String, JsonValue> document = new LinkedHashMap<>();
        document.put("files", new JsonArray(files));
        document.put("foldersWithoutVideo", new JsonArray(folders));
        JsonFiles.write(file, new JsonObject(document));
    }

    private static Optional<Entry> readEntry(JsonObject item) {
        Optional<String> source = item.nonBlankString("source");
        Optional<Long> size = item.longValue("size");
        Optional<Long> modified = item.longValue("modified");
        if (source.isEmpty() || size.isEmpty() || modified.isEmpty()) {
            return Optional.empty();
        }
        Status status;
        try {
            status = Status.valueOf(item.string("status").orElse(""));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        Instant at;
        try {
            at = Instant.parse(item.string("at").orElse(""));
        } catch (RuntimeException e) {
            at = Instant.EPOCH;
        }
        return Optional.of(new Entry(
                Path.of(source.get()), size.get(), modified.get(), status,
                item.nonBlankString("destination").map(Path::of),
                item.booleanValue("originalPending", false),
                item.nonBlankString("originalTarget").map(Path::of),
                item.longValue("attempts").map(Long::intValue).orElse(1),
                item.string("note").orElse(""),
                at));
    }
}
