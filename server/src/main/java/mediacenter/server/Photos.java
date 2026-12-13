package mediacenter.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Predicate;
import java.util.function.Supplier;

import mediacenter.config.TvSettings;
import mediacenter.server.Listings.Entry;
import mediacenter.server.Listings.Listing;

/**
 * Photographs for the television: each made small enough for its screen when
 * it is first asked for and kept in a room of a set size on the server's disk,
 * and the photographs below a folder gathered for a slideshow.
 */
final class Photos {

    /** Sizes are rounded up to steps of this, so a few copies serve every screen. */
    static final int STEP = 320;

    /** The largest copy made: a 4K screen. */
    static final int MOST_WIDE = 3840;
    static final int MOST_HIGH = 2160;

    /** How deep a slideshow looks below its folder. */
    static final int DEPTH = 12;

    /** The most photographs a slideshow holds. */
    static final int MOST = 50_000;

    /** How long a gathered slideshow is reused before the folders are walked again. */
    static final Duration WALK_KEPT = Duration.ofMinutes(10);

    private final PhotoResizer resizer;
    private final PhotoCache cache;
    private final Predicate<String> hiddenFolder;
    private final Executor executor;
    private final Clock clock;
    private final int slideshowSeconds;
    private final Map<Path, Walk> walks = new ConcurrentHashMap<>();

    Photos(TvSettings.Photos settings, Supplier<Optional<Path>> ffmpeg, Predicate<String> hiddenFolder,
            Executor executor, Clock clock) {
        this.resizer = new PhotoResizer(ffmpeg);
        this.cache = new PhotoCache(settings.cacheDirectory(), settings.cacheMegabytes() * 1024 * 1024, clock);
        this.hiddenFolder = hiddenFolder;
        this.executor = executor;
        this.clock = clock;
        this.slideshowSeconds = settings.slideshowSeconds();
    }

    int slideshowSeconds() {
        return slideshowSeconds;
    }

    /** A copy of the photograph fitting the size, from the room or made now; empty when unreadable. */
    Optional<Path> copy(Path photo, int width, int height) {
        int[] size = fitted(width, height);
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(photo, BasicFileAttributes.class);
        } catch (IOException e) {
            return Optional.empty();
        }
        if (!attributes.isRegularFile()) {
            return Optional.empty();
        }
        String key = photo + "|" + attributes.size() + "|" + attributes.lastModifiedTime().toMillis()
                + "|" + size[0] + "x" + size[1];
        return cache.copy(key, () -> resizer.resize(photo, size[0], size[1]));
    }

    /** The size asked for, rounded up to a step and no larger than a 4K screen. */
    static int[] fitted(int width, int height) {
        return new int[] {step(width, MOST_WIDE), step(height, MOST_HIGH)};
    }

    private static int step(int asked, int most) {
        int rounded = (Math.max(1, asked) + STEP - 1) / STEP * STEP;
        return Math.min(most, rounded);
    }

    // -- slideshows -------------------------------------------------------------

    /**
     * Some of the photographs below a folder, as paths relative to it, from a
     * place on: those found so far, while the walk carries on behind.
     *
     * @param complete whether the walk has finished, so there are no more
     */
    record Page(List<String> photos, int next, boolean complete) {
    }

    Page page(Path folder, int from, int count) {
        Walk walk = walks.compute(folder, (key, known) ->
                known == null || known.stale(clock.instant()) ? start(key) : known);
        return walk.page(Math.max(0, from), Math.max(1, count));
    }

    private Walk start(Path folder) {
        Walk walk = new Walk(clock.instant());
        executor.execute(() -> {
            try {
                gather(folder, folder, 0, walk);
            } finally {
                walk.finish(clock.instant());
            }
        });
        return walk;
    }

    /** A folder's own photographs, then its folders', in the order the listing shows them. */
    private void gather(Path base, Path folder, int depth, Walk walk) {
        Listing listing = Listings.read(folder, hiddenFolder);
        List<String> found = new ArrayList<>();
        for (Entry photo : listing.photos()) {
            found.add(relative(base, folder.resolve(photo.name())));
        }
        if (!walk.add(found)) {
            return;
        }
        if (depth >= DEPTH) {
            return;
        }
        for (Entry entry : listing.entries()) {
            if (entry.directory()) {
                gather(base, folder.resolve(entry.name()), depth + 1, walk);
            }
        }
    }

    private static String relative(Path base, Path photo) {
        return base.relativize(photo).toString().replace('\\', '/');
    }

    /** One folder's photographs being gathered. */
    private static final class Walk {

        private final List<String> found = new ArrayList<>();
        private final Instant started;
        private Instant finished;

        Walk(Instant started) {
            this.started = started;
        }

        /** Adds what one folder holds; false once the slideshow is full. */
        synchronized boolean add(List<String> photos) {
            for (String photo : photos) {
                if (found.size() >= MOST) {
                    return false;
                }
                found.add(photo);
            }
            return true;
        }

        synchronized void finish(Instant at) {
            finished = at;
        }

        synchronized boolean stale(Instant now) {
            return finished != null && Duration.between(started, now).compareTo(WALK_KEPT) > 0;
        }

        synchronized Page page(int from, int count) {
            int to = Math.min(found.size(), from + count);
            List<String> photos = from >= to ? List.of() : List.copyOf(found.subList(from, to));
            return new Page(photos, Math.max(from, to), finished != null && to >= found.size());
        }
    }
}
