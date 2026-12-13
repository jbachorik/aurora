package mediacenter.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * The music played during slideshows: every track in one folder and the
 * folders in it, found in the background and looked for again now and then.
 * Only what is in that folder is served.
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
    private List<String> found = List.of();
    private Instant foundAt;
    private boolean looking;

    Soundtrack(Optional<Path> folder, Clock clock) {
        this.folder = folder.map(path -> path.toAbsolutePath().normalize());
        this.clock = clock;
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

    private void look() {
        Path base = folder.orElseThrow();
        List<String> tracks = MusicFiles.below(base, DEPTH, MOST, name -> false);
        List<String> result = tracks;
        LOG.info(() -> "Found " + result.size() + " tracks for slideshows in " + base);
        synchronized (this) {
            found = result;
            foundAt = clock.instant();
            looking = false;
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
