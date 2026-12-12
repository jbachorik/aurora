package mediacenter.server;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.JsonException;
import mediacenter.json.JsonFiles;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.media.TvReadiness;
import mediacenter.media.TvReadiness.Verdict;

/**
 * What is known about each video file — whether a television can play it as it
 * is, and how long it runs — learned in the background and remembered.
 *
 * <p>Finding out means opening the file on the share, which is exactly the
 * read that can stall. So a listing never waits for it: a file nobody has
 * looked at yet is answered "not known yet" and inspected behind the answer,
 * a few files at a time, and the next listing has the fact. Facts are keyed by
 * size and modification time, so a file that is replaced is looked at again,
 * and they are kept on disk so a restart does not re-read the library.
 *
 * <p>A file that is not an MP4 is never opened at all: its name already says
 * a television cannot play it.
 */
final class MediaFacts implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(MediaFacts.class.getName());

    /** Headers read at once. Each is one short read; a stalled share holds only these. */
    private static final int PARALLEL_PROBES = 3;

    /** How long changes gather before they are written, so a folder is one write. */
    private static final long SAVE_DELAY_MILLIS = 2_000;

    record Fact(long size, long lastModified, boolean ready, String reason, Optional<Duration> duration) {
    }

    private final Path file;
    private final Function<Path, Verdict> inspector;
    private final Map<Path, Fact> facts = new ConcurrentHashMap<>();
    private final Set<Path> inFlight = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore permits = new Semaphore(PARALLEL_PROBES);
    private final AtomicBoolean savePending = new AtomicBoolean();

    MediaFacts(Path file) {
        this(file, TvReadiness::inspect);
    }

    MediaFacts(Path file, Function<Path, Verdict> inspector) {
        this.file = file;
        this.inspector = inspector;
        load();
    }

    /**
     * What is known about a file of this size and age.
     *
     * @return empty when it has not been inspected yet — it is being, now
     */
    Optional<Fact> lookup(Path video, long size, long lastModified) {
        String name = video.getFileName().toString();
        if (!TvReadiness.isCandidate(name)) {
            // Decided by the name, at no cost; the reason is the verdict's own
            // wording, obtained without touching the file.
            return Optional.of(new Fact(size, lastModified, false, containerReason(name), Optional.empty()));
        }
        Fact known = facts.get(video);
        if (known != null && known.size() == size && known.lastModified() == lastModified) {
            return Optional.of(known);
        }
        if (inFlight.add(video)) {
            executor.execute(() -> inspect(video, size, lastModified));
        }
        return Optional.empty();
    }

    private void inspect(Path video, long size, long lastModified) {
        try {
            permits.acquire();
            try {
                Verdict verdict = inspector.apply(video);
                facts.put(video, new Fact(size, lastModified, verdict.ready(), verdict.reason(), verdict.duration()));
            } finally {
                permits.release();
            }
            saveSoon();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Could not inspect " + video);
        } finally {
            inFlight.remove(video);
        }
    }

    private static String containerReason(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "not an MP4" : fileName.substring(dot + 1).toUpperCase() + " container";
    }

    // -- persistence ---------------------------------------------------------------

    private void saveSoon() {
        if (!savePending.compareAndSet(false, true)) {
            return;
        }
        executor.execute(() -> {
            try {
                Thread.sleep(SAVE_DELAY_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            savePending.set(false);
            save();
        });
    }

    synchronized void save() {
        List<JsonValue> items = new ArrayList<>();
        facts.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    Fact fact = entry.getValue();
                    Map<String, JsonValue> members = new LinkedHashMap<>();
                    members.put("path", new JsonString(entry.getKey().toString()));
                    members.put("size", new JsonNumber(fact.size()));
                    members.put("modified", new JsonNumber(fact.lastModified()));
                    members.put("ready", new JsonBoolean(fact.ready()));
                    members.put("reason", new JsonString(fact.reason()));
                    fact.duration().ifPresent(duration ->
                            members.put("duration", new JsonNumber(duration.toMillis() / 1000.0)));
                    items.add(new JsonObject(members));
                });
        try {
            JsonFiles.write(file, new JsonObject(Map.of("files", new JsonArray(items))));
        } catch (IOException e) {
            LOG.log(Level.WARNING, e, () -> "Could not write " + file);
        }
    }

    private void load() {
        try {
            Optional<JsonObject> document = JsonFiles.readObject(file);
            if (document.isEmpty()) {
                return;
            }
            for (JsonObject item : document.get().objectArray("files")) {
                Optional<String> path = item.nonBlankString("path");
                Optional<Long> size = item.longValue("size");
                Optional<Long> modified = item.longValue("modified");
                if (path.isEmpty() || size.isEmpty() || modified.isEmpty()) {
                    continue;
                }
                Optional<Duration> duration = item.get("duration")
                        .flatMap(value -> value instanceof JsonNumber(double seconds)
                                ? Optional.of(Duration.ofMillis(Math.round(seconds * 1000)))
                                : Optional.<Duration>empty());
                facts.put(Path.of(path.get()), new Fact(
                        size.get(), modified.get(), item.booleanValue("ready", false),
                        item.string("reason").orElse(""), duration));
            }
        } catch (IOException | JsonException | RuntimeException e) {
            // Only a cache: whatever it held is found out again.
            LOG.log(Level.INFO, () -> "Starting without remembered media facts: " + e);
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
        save();
    }
}
