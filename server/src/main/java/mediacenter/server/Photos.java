package mediacenter.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.concurrent.Semaphore;
import java.util.Comparator;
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
 * and the photographs below a folder gathered for a slideshow, in the order
 * they were taken.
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
    private final PhotoDates dates;
    private final PhotoNotes notes;

    Photos(TvSettings.Photos settings, Supplier<Optional<Path>> ffmpeg, Predicate<String> hiddenFolder,
            Executor executor, Clock clock) {
        this(settings, ffmpeg, hiddenFolder, executor, clock, Optional.empty(), Optional.empty());
    }

    /**
     * @param describer writes a line about a photograph, where set up
     * @param places    names where photographs were taken, where wanted
     */
    Photos(TvSettings.Photos settings, Supplier<Optional<Path>> ffmpeg, Predicate<String> hiddenFolder,
            Executor executor, Clock clock, Optional<PhotoNotes.Describer> describer, Optional<Places> places) {
        this.resizer = new PhotoResizer(ffmpeg);
        this.cache = new PhotoCache(settings.cacheDirectory(), settings.cacheMegabytes() * 1024 * 1024, clock);
        this.hiddenFolder = hiddenFolder;
        this.executor = executor;
        this.clock = clock;
        this.slideshowSeconds = settings.slideshowSeconds();
        this.dates = new PhotoDates(settings.cacheDirectory().resolve(DATES_FILE), ZoneId.systemDefault());
        this.notes = new PhotoNotes(settings.cacheDirectory().resolve(DESCRIPTIONS_FILE), describer, places,
                photo -> copy(photo, DESCRIBED_SIZE, DESCRIBED_SIZE));
    }

    /** When the photographs were taken, beside their small copies. */
    static final String DATES_FILE = "dates.json";

    /** The lines written about them. */
    static final String DESCRIPTIONS_FILE = "descriptions.json";

    /** The copy a model looks at: the list's own picture, a few hundred tokens. */
    static final int DESCRIBED_SIZE = 640;

    /**
     * What is shown beside a photograph.
     *
     * @param taken       when, in milliseconds since 1970: its camera's date, else its file's
     * @param describing  whether its line is still being written
     */
    record About(long taken, Optional<String> place, Optional<String> description, boolean describing) {
    }

    /** What is known about the photograph; empty when it is not one. Its line is set to be written. */
    Optional<About> about(Path photo) {
        return about(photo, true);
    }

    /** What is known about the photograph already, nothing set to be written. */
    Optional<About> known(Path photo) {
        return about(photo, false);
    }

    private Optional<About> about(Path photo, boolean describe) {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(photo, BasicFileAttributes.class);
        } catch (IOException e) {
            return Optional.empty();
        }
        if (!attributes.isRegularFile()) {
            return Optional.empty();
        }
        long modified = attributes.lastModifiedTime().toMillis();
        String key = photo + "|" + attributes.size() + "|" + modified;
        long taken = dates.taken(photo, attributes.size(), modified);
        PhotoNotes.Description description = describe ? notes.description(photo, key)
                : new PhotoNotes.Description(notes.written(key), false);
        return Optional.of(new About(taken, notes.place(photo, key), description.text(), description.describing()));
    }

    /** Keeps what was learned. */
    void close() {
        dates.save();
        notes.save();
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

    /** Headers read at once while a slideshow is ordered. */
    static final int DATES_AT_ONCE = 8;

    /**
     * Some of the photographs below a folder, in the order they were taken, as
     * paths relative to it, from a place on. None until every one is found
     * and dated, since the last found may have been taken first.
     *
     * @param found    how many have been found so far
     * @param complete whether the slideshow is ready and there are no more
     */
    record Page(List<String> photos, int next, boolean complete, int found) {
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
                walk.order(dated(walk.photos()));
            } finally {
                walk.finish(clock.instant());
                dates.save();
            }
        });
        return walk;
    }

    /** One photograph found: where it is, and what tells a changed one apart. */
    record Found(String relative, Path path, long size, long lastModified) {
    }

    /** The photographs in the order they were taken; the order they were found among equals. */
    private List<String> dated(List<Found> photos) {
        long[] taken = new long[photos.size()];
        Semaphore reading = new Semaphore(DATES_AT_ONCE);
        List<Thread> readers = new ArrayList<>();
        for (int i = 0; i < photos.size(); i++) {
            int index = i;
            Found photo = photos.get(i);
            reading.acquireUninterruptibly();
            readers.add(Thread.ofVirtual().start(() -> {
                try {
                    taken[index] = dates.taken(photo.path(), photo.size(), photo.lastModified());
                } finally {
                    reading.release();
                }
            }));
        }
        for (Thread reader : readers) {
            try {
                reader.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return ordered(photos, taken);
    }

    /** Sorted by when taken; a stable sort, so photographs of the same moment keep their folders' order. */
    static List<String> ordered(List<Found> photos, long[] taken) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < photos.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingLong(i -> taken[i]));
        return order.stream().map(i -> photos.get(i).relative()).toList();
    }

    /** A folder's own photographs, then its folders', in the order the listing shows them. */
    private void gather(Path base, Path folder, int depth, Walk walk) {
        Listing listing = Listings.read(folder, hiddenFolder);
        List<Found> found = new ArrayList<>();
        for (Entry photo : listing.photos()) {
            Path path = folder.resolve(photo.name());
            found.add(new Found(relative(base, path), path, photo.size(), photo.lastModified()));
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

    /** One folder's photographs being gathered, then put in order. */
    private static final class Walk {

        private final List<Found> found = new ArrayList<>();
        private final Instant started;
        private List<String> ordered = List.of();
        private Instant finished;

        Walk(Instant started) {
            this.started = started;
        }

        /** Adds what one folder holds; false once the slideshow is full. */
        synchronized boolean add(List<Found> photos) {
            for (Found photo : photos) {
                if (found.size() >= MOST) {
                    return false;
                }
                found.add(photo);
            }
            return true;
        }

        synchronized List<Found> photos() {
            return List.copyOf(found);
        }

        synchronized void order(List<String> photos) {
            ordered = photos;
        }

        synchronized void finish(Instant at) {
            if (ordered.isEmpty() && !found.isEmpty()) {
                // Not dated, as when the dating was cut short: the order found.
                ordered = found.stream().map(Found::relative).toList();
            }
            finished = at;
        }

        synchronized boolean stale(Instant now) {
            return finished != null && Duration.between(started, now).compareTo(WALK_KEPT) > 0;
        }

        synchronized Page page(int from, int count) {
            if (finished == null) {
                return new Page(List.of(), from, false, found.size());
            }
            int to = Math.min(ordered.size(), from + count);
            List<String> photos = from >= to ? List.of() : List.copyOf(ordered.subList(from, to));
            return new Page(photos, Math.max(from, to), to >= ordered.size(), ordered.size());
        }
    }
}
