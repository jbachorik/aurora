package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * The music played during slideshows: every track in one folder and the
 * folders in it, found in the background and looked for again now and then.
 * What was found is kept in a file, so that after a start the music is there
 * at once while the folder is looked through again; a look that finds
 * nothing, as when the share cannot be reached, does not replace it. Only
 * what is in that folder is served.
 */
final class Soundtrack {

    private static final Logger LOG = Logger.getLogger(Soundtrack.class.getName());

    static final int DEPTH = 8;
    static final int MOST = 20_000;

    /** How long the tracks found are trusted before the folder is looked through again. */
    static final Duration KEPT = Duration.ofMinutes(30);

    /** The tracks, as paths relative to the folder with '/'. */
    record Tracks(List<String> tracks, boolean complete) {
    }

    private final Optional<Path> folder;
    private final Clock clock;
    private final Optional<Path> kept;
    private List<String> found = List.of();
    private Instant foundAt;
    private boolean looking;

    Soundtrack(Optional<Path> folder, Clock clock) {
        this(folder, clock, Optional.empty());
    }

    /** @param kept the file the tracks found are kept in between starts */
    Soundtrack(Optional<Path> folder, Clock clock, Optional<Path> kept) {
        this.folder = folder.map(path -> path.toAbsolutePath().normalize());
        this.clock = clock;
        this.kept = kept;
        this.found = read();
        // Known from before: there at once, and looked for again shortly.
        this.foundAt = found.isEmpty() ? null : clock.instant().minus(KEPT).minusSeconds(1);
    }

    boolean configured() {
        return folder.isPresent();
    }

    /** The tracks found; while the folder is first looked through, none and not complete. */
    synchronized Tracks tracks() {
        if (folder.isEmpty()) {
            return new Tracks(List.of(), true);
        }
        Instant now = clock.instant();
        boolean stale = foundAt == null || Duration.between(foundAt, now).compareTo(KEPT) > 0;
        if (stale && !looking) {
            looking = true;
            Thread.ofVirtual().name("soundtrack").start(this::look);
        }
        return new Tracks(found, foundAt != null);
    }

    /** Whether the folder is being looked through now, in the background. */
    synchronized boolean looking() {
        return looking;
    }

    private void look() {
        Path base = folder.orElseThrow();
        List<String> tracks = MusicFiles.below(base, DEPTH, MOST, name -> false);
        LOG.info(() -> "Found " + tracks.size() + " tracks for slideshows in " + base);
        synchronized (this) {
            if (tracks.isEmpty() && !found.isEmpty()) {
                LOG.info(() -> "Keeping the " + found.size() + " tracks found before");
            } else {
                found = tracks;
                write(tracks);
            }
            foundAt = clock.instant();
            looking = false;
        }
    }

    private List<String> read() {
        if (kept.isEmpty() || folder.isEmpty() || !Files.isRegularFile(kept.get())) {
            return List.of();
        }
        try {
            JsonObject saved = Json.parseObject(Files.readString(kept.get(), StandardCharsets.UTF_8));
            if (!saved.nonBlankString("folder").orElse("").equals(folder.get().toString())) {
                return List.of();
            }
            List<String> tracks = new ArrayList<>();
            if (saved.members().get("tracks") instanceof JsonArray array) {
                for (JsonValue value : array.elements()) {
                    if (value instanceof JsonString track) {
                        tracks.add(track.value());
                    }
                }
            }
            LOG.info(() -> "Slideshow music known from before: " + tracks.size() + " tracks");
            return List.copyOf(tracks);
        } catch (IOException | JsonException | RuntimeException e) {
            return List.of();
        }
    }

    private void write(List<String> tracks) {
        if (kept.isEmpty() || folder.isEmpty()) {
            return;
        }
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("folder", new JsonString(folder.get().toString()));
        members.put("tracks", new JsonArray(tracks.stream().<JsonValue>map(JsonString::new).toList()));
        Path partial = kept.get().resolveSibling(kept.get().getFileName() + ".partial");
        try {
            Files.createDirectories(kept.get().getParent());
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, kept.get(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.info(() -> "Could not keep the slideshow music's list: " + e.getMessage());
        }
    }

    static boolean isTrack(Path file) {
        Path name = file.getFileName();
        return name != null && MusicFiles.isAudioFileName(name.toString());
    }

    /** The file of a track, if it is one inside the folder. */
    Optional<Path> file(String track) {
        if (folder.isEmpty() || track == null || track.isBlank()) {
            return Optional.empty();
        }
        Path base = folder.get();
        Path file;
        try {
            file = base.resolve(track.replace('\\', '/')).normalize();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        if (!file.startsWith(base) || file.equals(base) || !isTrack(file) || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        return Optional.of(file);
    }
}
