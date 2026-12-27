package mediacenter.server;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Finds, in the background, the tempo and sound of every track in the
 * slideshows' music, one track at a time with a rest between, so that mixes start at
 * once rather than reading each tempo from the share first. Tracks whose
 * tempo is known are passed over; a pass is made again now and then for
 * the tracks added since. The share is let be, by the looking as by the
 * measuring, while someone is using the server.
 */
final class TempoPass {

    private static final Logger LOG = Logger.getLogger(TempoPass.class.getName());

    /** The rest between tracks, leaving the share's line to the rest. */
    static final Duration REST = Duration.ofSeconds(2);

    /** How long after a pass the music is looked through for new tracks. */
    static final Duration AGAIN = Duration.ofHours(6);

    private final Supplier<Soundtrack.Tracks> tracks;
    private final Function<String, Optional<Path>> files;
    private final TrackTempo tempos;
    private final Activity activity = new Activity();
    private final ShareTurns turns;
    private volatile Thread thread;

    /**
     * @param tracks the slideshows' music, as the soundtrack finds it
     * @param files  a track's file, by its path in the music
     */
    TempoPass(Supplier<Soundtrack.Tracks> tracks, Function<String, Optional<Path>> files, TrackTempo tempos) {
        this(tracks, files, tempos, ShareTurns.none());
    }

    /** @param turns when the music may be read: never while someone is using the server */
    TempoPass(Supplier<Soundtrack.Tracks> tracks, Function<String, Optional<Path>> files, TrackTempo tempos,
            ShareTurns turns) {
        this.turns = turns;
        this.tracks = tracks;
        this.files = files;
        this.tempos = tempos;
    }

    /** What the pass is doing, for the status page. */
    Activity activity() {
        return activity;
    }

    void start() {
        thread = Thread.ofVirtual().name("tempo-pass").start(this::run);
    }

    void stop() {
        Thread running = thread;
        if (running != null) {
            running.interrupt();
        }
        tempos.save();
    }

    private void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                // Asking for the tracks may have the folder looked through again: that waits for quiet too.
                Soundtrack.Tracks found = turns.take(tracks::get);
                if (!found.complete()) {
                    activity.working("Looking through the slideshows' music for its tracks", 0, 0);
                    Thread.sleep(Duration.ofSeconds(30));
                    continue;
                }
                List<String> order = new ArrayList<>(found.tracks());
                // A random order: an interrupted pass still leaves every part of the music with some.
                Collections.shuffle(order);
                int done = 0;
                int looked = 0;
                for (String track : order) {
                    looked++;
                    int place = looked;
                    int before = done;
                    // Looking whether a track is known reads from the share as well, thousands
                    // of times in a pass: it takes its turn like the measuring.
                    boolean measured = turns.take(() -> {
                        Optional<Path> file = files.apply(track);
                        if (file.isEmpty() || tempos.measured(file.get())) {
                            return false;
                        }
                        activity.working(String.format(
                                "Measuring tracks: %,d of %,d looked at, %,d measured in this pass",
                                place, order.size(), before), place, order.size());
                        tempos.measure(file.get());
                        return true;
                    });
                    if (!measured) {
                        continue;
                    }
                    done++;
                    Thread.sleep(REST);
                }
                tempos.save();
                int finished = done;
                LOG.info(() -> "Tempos found for " + finished + " more tracks");
                activity.waiting(String.format("Every one of the %,d tracks measured; the music is looked through"
                        + " again for new ones", order.size()), order.size(), order.size(), Optional.of(AGAIN));
                Thread.sleep(AGAIN);
            }
        } catch (InterruptedException e) {
            // Stopped with the server; what was found is kept.
        }
    }
}
