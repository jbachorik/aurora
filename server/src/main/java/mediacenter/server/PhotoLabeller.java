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
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicInteger failures = new AtomicInteger();
    private volatile Thread thread;

    /** @param megabits how much of the network reading photographs may take, in megabits a second */
    PhotoLabeller(Photos photos, Labeller labeller, Supplier<List<Path>> roots, Predicate<String> hiddenFolder,
            int megabits) {
        this(photos, labeller, Optional.empty(), roots, hiddenFolder, megabits);
    }

    /**
     * @param turner     finds photographs stored turned, besides labelling them; none when not wanted
     * @param megabits   how much of the network reading photographs may take, in megabits a second
     */
    PhotoLabeller(Photos photos, Labeller labeller, Optional<PhotoTurns.Turner> turner, Supplier<List<Path>> roots,
            Predicate<String> hiddenFolder, int megabits) {
        this.photos = photos;
        this.labeller = labeller;
        this.turner = turner;
        this.roots = roots;
        this.hiddenFolder = hiddenFolder;
        this.bytesPerSecond = Math.max(1, megabits) * 1_000_000L / 8;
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
                for (Path root : roots.get()) {
                    walk(root, 0);
                }
                photos.saveLabels();
                int labelled = photos.labelledCount();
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
        Listing listing = Listings.read(folder, hiddenFolder);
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
        if (!labelling && !turning) {
            return;
        }
        long started = System.nanoTime();
        // Which way up first, so that it is labelled standing upright.
        boolean done = !turning || photos.findTurn(photo, turner.get());
        if (labelling) {
            done = photos.label(photo, labeller) && done;
        }
        if (done) {
            failures.set(0);
        } else if (failures.incrementAndGet() >= FAILURES_IN_A_ROW) {
            LOG.info(() -> "Labelling photographs failed " + FAILURES_IN_A_ROW + " times in a row; resting");
            failures.set(0);
            Thread.sleep(AFTER_FAILURES);
        }
        // The photograph was read whole, for its small copy and its header: no faster than the share allows.
        long allowedNanos = size * 1_000_000_000L / bytesPerSecond;
        long rest = allowedNanos - (System.nanoTime() - started);
        if (rest > 0) {
            Thread.sleep(Duration.ofNanos(rest));
        }
    }
}
