package mediacenter.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.concurrent.Semaphore;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;

import mediacenter.config.TvSettings;
import mediacenter.media.ExifDetails;
import mediacenter.media.ExifOrientation;
import mediacenter.server.Listings.Entry;
import mediacenter.server.Listings.Listing;

/**
 * Photographs for the television: each made small enough for its screen when
 * it is first asked for and kept in a room of a set size on the server's disk,
 * and the photographs below a folder gathered for a slideshow, in the order
 * they were taken.
 */
final class Photos {

    private static final Logger LOG = Logger.getLogger(Photos.class.getName());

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
    private final PhotoTurns turns;
    private final Random random = new Random();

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
        this.turns = new PhotoTurns(settings.cacheDirectory().resolve(TURNS_FILE));
        this.notes = new PhotoNotes(settings.cacheDirectory().resolve(DESCRIPTIONS_FILE), describer, places,
                photo -> copy(photo, DESCRIBED_SIZE, DESCRIBED_SIZE));
    }

    /** When the photographs were taken, beside their small copies. */
    static final String DATES_FILE = "dates.json";

    /** Which photographs are stored turned, found by the vision model. */
    static final String TURNS_FILE = "turns.json";

    /**
     * The lines written about them: told what is known about each, and none
     * where there is nothing particular to say. Those written before, in
     * "descriptions.json", were neither, and are written again.
     */
    static final String DESCRIPTIONS_FILE = "descriptions-2.json";

    /**
     * What is known about a photograph from outside it, told to the model.
     *
     * @param folders its photographs' root's folder and the folders below it that it is in, the nearest last
     * @param given   the labels given it or its folders by hand
     */
    record Known(List<String> folders, List<String> given) {
    }

    private volatile Function<Path, Known> outside = photo -> new Known(List.of(), List.of());

    /** Where the folders a photograph is in, and the labels given it, are found. */
    void knownBy(Function<Path, Known> outside) {
        this.outside = outside;
    }

    /** What cameras and phones put in a file's name, before its number: they tell nothing. */
    private static final Set<String> CAMERA_WORDS = Set.of("dsc", "dscn", "dscf", "img", "pxl", "mvimg", "gopr",
            "dji", "pano", "burst", "vid", "wp", "sam", "photo", "image", "picture", "snapshot", "edited", "copy",
            "kopie", "screenshot", "dcim", "jpeg", "jpg");

    /**
     * A file's name without its extension where someone wrote words in it
     * ("Abergavenny castle1"), not where it is only a camera's numbering
     * ("DSC_0193", "IMG_20190812_101500").
     */
    static Optional<String> telling(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        for (String word : stem.split("[^\\p{L}]+")) {
            if (word.length() >= 3 && !CAMERA_WORDS.contains(word.toLowerCase(Locale.ROOT))) {
                return Optional.of(stem.strip());
            }
        }
        return Optional.empty();
    }

    /** What the model is told about a photograph before it looks at it. */
    String known(Path photo, Optional<String> place, long taken) {
        Known known = outside.apply(photo);
        List<String> lines = new ArrayList<>();
        if (!known.folders().isEmpty()) {
            lines.add("Its folders: " + String.join(" / ", known.folders()));
        }
        telling(String.valueOf(photo.getFileName())).ifPresent(name -> lines.add("Its file name: " + name));
        place.ifPresent(name -> lines.add("Taken at or near: " + name));
        if (taken > 0) {
            lines.add("Taken in: " + DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)
                    .format(Instant.ofEpochMilli(taken).atZone(ZoneId.systemDefault())));
        }
        if (!known.given().isEmpty()) {
            lines.add("The family's own labels for it: " + String.join(", ", known.given()));
        }
        return String.join("\n", lines);
    }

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
        Optional<String> place = notes.place(photo, key);
        if (place.isPresent()) {
            // Where it was taken is known exactly: that is said, and no line is written by the model.
            return Optional.of(new About(taken, place, Optional.empty(), false));
        }
        PhotoNotes.Description description = describe
                ? notes.description(photo, key, () -> known(photo, place, taken))
                : new PhotoNotes.Description(notes.written(key), false);
        // A line left empty said nothing particular: nothing is shown.
        return Optional.of(new About(taken, place, description.text().filter(line -> !line.isBlank()),
                description.describing()));
    }

    // -- labels, for finding photographs -----------------------------------------------

    private static Optional<String> key(Path photo) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(photo, BasicFileAttributes.class);
            return attributes.isRegularFile()
                    ? Optional.of(photo + "|" + attributes.size() + "|" + attributes.lastModifiedTime().toMillis())
                    : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    boolean labelled(Path photo) {
        return key(photo).map(notes::labelled).orElse(true);
    }

    int labelledCount() {
        return notes.labelledCount();
    }

    /** Every photograph labelled: its path, then its label. */
    Map<Path, PhotoNotes.Labelled> labels() {
        Map<Path, PhotoNotes.Labelled> labels = new HashMap<>();
        notes.labels().forEach((key, label) -> {
            int end = key.lastIndexOf('|', key.lastIndexOf('|') - 1);
            if (end > 0) {
                labels.put(Path.of(key.substring(0, end)), label);
            }
        });
        return labels;
    }

    /** Labels the photograph, from a small copy, with where and when it was taken; whether that was done. */
    boolean label(Path photo, PhotoLabeller.Labeller labeller) {
        Optional<String> key = key(photo);
        if (key.isEmpty()) {
            return true;
        }
        Optional<About> about = known(photo);
        String known = about.map(found -> known(photo, found.place(), found.taken())).orElse("");
        // Made afresh, not kept: tens of thousands of copies would push the slideshows' out of the cache.
        Optional<byte[]> jpeg = resizer.resize(photo, DESCRIBED_SIZE, DESCRIBED_SIZE,
                turns.turn(key.get()).orElse(0));
        if (jpeg.isEmpty()) {
            // Not a picture that can be read: nothing for the model to look at, and no failure of
            // the model's, so not one to rest after.
            return true;
        }
        Optional<PhotoLabeller.Label> label = labeller.label(jpeg.get(), known);
        if (label.isEmpty()) {
            return false;
        }
        notes.remember(key.get(), new PhotoNotes.Labelled(label.get().description(), label.get().tags(),
                label.get().people(), about.flatMap(About::place), about.map(About::taken).orElse(0L)));
        return true;
    }

    void saveLabels() {
        notes.saveLabels();
        turns.save();
    }

    // -- all that is known, for the details beside a photograph ------------------------

    /**
     * Everything known about a photograph, nothing asked of the model.
     *
     * @param label  what the model saw in it, where it was labelled
     * @param turn   how far it is turned to stand upright, besides its EXIF; 0 when not
     * @param camera what its camera wrote, in lines
     */
    record Details(About about, Optional<PhotoNotes.Labelled> label, int turn, List<ExifDetails.Fact> camera,
            long size, long modified) {
    }

    Optional<Details> details(Path photo) {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(photo, BasicFileAttributes.class);
        } catch (IOException e) {
            return Optional.empty();
        }
        if (!attributes.isRegularFile()) {
            return Optional.empty();
        }
        Optional<About> about = known(photo);
        if (about.isEmpty()) {
            return Optional.empty();
        }
        String key = photo + "|" + attributes.size() + "|" + attributes.lastModifiedTime().toMillis();
        // Everything the model wrote is shown here, also where the place alone is shown beside the photograph.
        About everything = new About(about.get().taken(), about.get().place(),
                about.get().description().or(() -> notes.written(key).filter(line -> !line.isBlank())), false);
        return Optional.of(new Details(everything, Optional.ofNullable(notes.labels().get(key)),
                turns.turn(key).orElse(0), ExifDetails.read(photo), attributes.size(),
                attributes.lastModifiedTime().toMillis()));
    }

    // -- photographs stored turned ---------------------------------------------------

    /** Whether it is known which way up the photograph stands, or cannot be found out now: ffmpeg is missing. */
    boolean turnKnown(Path photo) {
        return !resizer.makesGrids() || key(photo).map(key -> turns.turn(key).isPresent()).orElse(true);
    }

    long turnedCount() {
        return turns.turnedCount();
    }

    /**
     * Finds whether the photograph is stored turned, asking the model about a
     * small copy; whether that was done. One whose EXIF says how it stands
     * is taken at its word.
     */
    boolean findTurn(Path photo, PhotoTurns.Turner turner) {
        Optional<String> key = key(photo);
        if (key.isEmpty()) {
            return true;
        }
        if (ExifOrientation.degreesFor(photo) != 0) {
            turns.remember(key.get(), 0);
            return true;
        }
        Optional<byte[]> jpeg = resizer.resize(photo, DESCRIBED_SIZE, DESCRIBED_SIZE);
        if (jpeg.isEmpty()) {
            // Not a picture that can be read: nothing to turn.
            turns.remember(key.get(), 0);
            return true;
        }
        Optional<Integer> turn = PhotoTurns.decide(jpeg.get(), turner,
                order -> resizer.grid(jpeg.get(), order), random);
        turn.ifPresent(found -> {
            turns.remember(key.get(), found);
            if (found != 0) {
                LOG.info(() -> "Turned " + found + " degrees to stand upright: " + photo);
            }
        });
        return turn.isPresent();
    }

    /** Keeps what was learned. */
    void close() {
        dates.save();
        turns.save();
        notes.save();
        notes.saveLabels();
    }

    int slideshowSeconds() {
        return slideshowSeconds;
    }

    /**
     * Told apart from copies made before: some phones' photographs once came out with green last rows,
     * and those copies are made again.
     */
    private static final String COPIES_VERSION = "|2";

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
        String photoKey = photo + "|" + attributes.size() + "|" + attributes.lastModifiedTime().toMillis();
        int turn = turns.turn(photoKey).orElse(0);
        String key = photoKey + "|" + size[0] + "x" + size[1] + COPIES_VERSION + (turn == 0 ? "" : "|turned " + turn);
        return cache.copy(key, () -> resizer.resize(photo, size[0], size[1], turn));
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
     * Some of the photographs below a folder, as paths relative to it, from a
     * place on: all of them in the order they were taken, whichever folder
     * they are in; those taken at the same moment in the order the folders
     * list them. They are there once every one is dated, which is quick
     * after the first time, the dates being kept.
     *
     * @param found    how many have been found and dated so far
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

    /** A photograph found, with when it was taken. */
    record Dated(String relative, long taken) {
    }

    /** The photographs with when each was taken, in the order they were found. */
    private List<Dated> dated(List<Found> photos) {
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
        List<Dated> dated = new ArrayList<>();
        for (int i = 0; i < photos.size(); i++) {
            dated.add(new Dated(photos.get(i).relative(), taken[i]));
        }
        return dated;
    }

    /** A folder's own photographs, then its folders', in the order the listing shows them. */
    private void gather(Path base, Path folder, int depth, Walk walk) {
        Listing listing = Listings.read(folder, hiddenFolder);
        List<Found> found = new ArrayList<>();
        for (Entry photo : listing.photos()) {
            Path path = folder.resolve(photo.name());
            found.add(new Found(relative(base, path), path, photo.size(), photo.lastModified()));
        }
        if (!walk.add(dated(walk.room(found))) || walk.full()) {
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

    /** A slideshow's photographs being gathered, then put in the order they were taken. */
    private static final class Walk {

        private final List<Dated> gathered = new ArrayList<>();
        private List<String> ordered = List.of();
        private final Instant started;
        private Instant finished;

        Walk(Instant started) {
            this.started = started;
        }

        /** As many of one folder's photographs as there is still room for. */
        synchronized List<Found> room(List<Found> photos) {
            return photos.subList(0, Math.max(0, Math.min(photos.size(), MOST - gathered.size())));
        }

        /** Adds one folder's photographs; false once the slideshow is full. */
        synchronized boolean add(List<Dated> photos) {
            gathered.addAll(photos);
            return gathered.size() < MOST;
        }

        synchronized boolean full() {
            return gathered.size() >= MOST;
        }

        /** All are found: they are put in the order taken, those of the same moment as they were found. */
        synchronized void finish(Instant at) {
            List<Dated> sorted = new ArrayList<>(gathered);
            sorted.sort(Comparator.comparingLong(Dated::taken));
            ordered = sorted.stream().map(Dated::relative).toList();
            finished = at;
        }

        synchronized boolean stale(Instant now) {
            return finished != null && Duration.between(started, now).compareTo(WALK_KEPT) > 0;
        }

        synchronized Page page(int from, int count) {
            if (finished == null) {
                return new Page(List.of(), from, false, gathered.size());
            }
            int to = Math.min(ordered.size(), from + count);
            List<String> photos = from >= to ? List.of() : List.copyOf(ordered.subList(from, to));
            return new Page(photos, Math.max(from, to), finished != null && to >= ordered.size(), ordered.size());
        }
    }
}
