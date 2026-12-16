package mediacenter.server;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.server.Listings.Entry;
import mediacenter.server.Listings.Listing;

/**
 * Labels every photograph in the photo roots, in the background, so that
 * they can be found by what they show. One photograph is read at a time and
 * the reading kept under a share of the network: the NAS's line is shared
 * with everything else in the house. What was labelled is kept, so a
 * restart goes on where it stopped; the roots are gone through again now
 * and then for new photographs.
 */
final class PhotoLabeller {

    private static final Logger LOG = Logger.getLogger(PhotoLabeller.class.getName());

    /** Between one pass through the roots and the next. */
    static final Duration BETWEEN_PASSES = Duration.ofHours(6);

    /** After this many failures in a row the model is let be for a while. */
    static final int FAILURES_IN_A_ROW = 5;

    static final Duration AFTER_FAILURES = Duration.ofMinutes(10);

    /** Folders deeper than this are not gone into. */
    static final int DEPTH = 12;

    /** Labels a photograph given as a small JPEG, told what is known about it. */
    @FunctionalInterface
    interface Labeller {
        Optional<Label> label(byte[] jpeg, String known);
    }

    /** The model's answer: a line, tags, how many people. */
    record Label(String description, List<String> tags, int people) {
    }

    private final Photos photos;
    private final Labeller labeller;
    private final Optional<PhotoTurns.Turner> turner;
    private final Supplier<List<Path>> roots;
    private final Predicate<String> hiddenFolder;
    private final long bytesPerSecond;
    private final ShareTurns turns;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicInteger failures = new AtomicInteger();
    private final Activity activity = new Activity();
    /** Photographs met in this pass, and labelled in it. */
    private final AtomicInteger seen = new AtomicInteger();
    private final AtomicInteger newly = new AtomicInteger();
    /** How many photographs the last whole pass met; -1 before one has finished. */
    private volatile int found = -1;
    private volatile Thread thread;

    /** @param megabits how much of the network reading photographs may take, in megabits a second */
    PhotoLabeller(Photos photos, Labeller labeller, Supplier<List<Path>> roots, Predicate<String> hiddenFolder,
            int megabits) {
        this(photos, labeller, Optional.empty(), roots, hiddenFolder, megabits, ShareTurns.none());
    }

    /**
     * @param turner     finds photographs stored turned, besides labelling them; none when not wanted
     * @param megabits   how much of the network reading photographs may take, in megabits a second
     */
    PhotoLabeller(Photos photos, Labeller labeller, Optional<PhotoTurns.Turner> turner, Supplier<List<Path>> roots,
            Predicate<String> hiddenFolder, int megabits) {
        this(photos, labeller, turner, roots, hiddenFolder, megabits, ShareTurns.none());
    }

    /** @param turns when the shares may be read: never while someone is using the server */
    PhotoLabeller(Photos photos, Labeller labeller, Optional<PhotoTurns.Turner> turner, Supplier<List<Path>> roots,
            Predicate<String> hiddenFolder, int megabits, ShareTurns turns) {
        this.turns = turns;
        this.photos = photos;
        this.labeller = labeller;
        this.turner = turner;
        this.roots = roots;
        this.hiddenFolder = hiddenFolder;
        this.bytesPerSecond = Math.max(1, megabits) * 1_000_000L / 8;
    }

    /** What the labelling is doing, for the status page. */
    Activity activity() {
        return activity;
    }

    void start() {
        if (running.compareAndSet(false, true)) {
            thread = Thread.ofVirtual().name("photo-labeller").start(this::run);
        }
    }

    void stop() {
        running.set(false);
        Thread current = thread;
        if (current != null) {
            current.interrupt();
        }
        photos.saveLabels();
    }

    private void run() {
        try {
            while (running.get()) {
                int before = photos.labelledCount();
                seen.set(0);
                newly.set(0);
                for (Path root : roots.get()) {
                    walk(root, 0);
                }
                photos.saveLabels();
                int labelled = photos.labelledCount();
                found = seen.get();
                activity.waiting(String.format("%,d of the %,d photographs labelled; the photo roots are looked"
                        + " through again for new ones", labelled, found), labelled, found,
                        Optional.of(BETWEEN_PASSES));
                long turned = photos.turnedCount();
                LOG.info(() -> "Photographs labelled: " + labelled + ", " + (labelled - before) + " in this pass"
                        + (turner.isPresent() ? "; " + turned + " stored turned" : ""));
                Thread.sleep(BETWEEN_PASSES);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Labelling photographs stopped", e);
        }
    }

    private void walk(Path folder, int depth) throws InterruptedException {
        if (!running.get()) {
            throw new InterruptedException();
        }
        Listing listing = turns.take(() -> Listings.read(folder, hiddenFolder));
        for (Entry photo : listing.photos()) {
            label(folder.resolve(photo.name()), photo.size());
        }
        if (depth >= DEPTH) {
            return;
        }
        for (Entry entry : listing.entries()) {
            if (entry.directory()) {
                walk(folder.resolve(entry.name()), depth + 1);
            }
        }
    }

    private void label(Path photo, long size) throws InterruptedException {
        boolean labelling = !photos.labelled(photo);
        boolean turning = turner.isPresent() && !photos.turnKnown(photo);
        int met = seen.incrementAndGet();
        if (!labelling && !turning) {
            if (met % 100 == 0) {
                report(met);
            }
            return;
        }
        long started = System.nanoTime();
        // Which way up first, so that it is labelled standing upright.
        boolean done = turns.take(() -> {
            boolean well = !turning || photos.findTurn(photo, turner.get());
            if (labelling) {
                well = photos.label(photo, labeller) && well;
            }
            return well;
        });
        if (done) {
            failures.set(0);
            if (labelling) {
                newly.incrementAndGet();
            }
            report(met);
        } else if (failures.incrementAndGet() >= FAILURES_IN_A_ROW) {
            LOG.info(() -> "Labelling photographs failed " + FAILURES_IN_A_ROW + " times in a row; resting");
            failures.set(0);
            activity.resting("The vision model failed " + FAILURES_IN_A_ROW + " times in a row; it is let be"
                    + " for a while", AFTER_FAILURES);
            Thread.sleep(AFTER_FAILURES);
        }
        // The photograph was read whole, for its small copy and its header: no faster than the share allows.
        long allowedNanos = size * 1_000_000_000L / bytesPerSecond;
        long rest = allowedNanos - (System.nanoTime() - started);
        if (rest > 0) {
            Thread.sleep(Duration.ofNanos(rest));
        }
    }

    /** Tells the status page how far this pass has got. */
    private void report(int met) {
        int labelled = photos.labelledCount();
        int known = found;
        String note = known < 0
                ? String.format("%,d labelled; %,d photographs met so far in the first pass through the roots,"
                        + " %,d of them labelled now", labelled, met, newly.get())
                : String.format("%,d of about %,d photographs labelled; %,d labelled in this pass",
                        labelled, Math.max(known, met), newly.get());
        activity.working(note, labelled, known < 0 ? 0 : Math.max(known, met));
    }
}
