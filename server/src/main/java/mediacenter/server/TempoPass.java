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
 * the tracks added since.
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
    private volatile Thread thread;

    /**
     * @param tracks the slideshows' music, as the soundtrack finds it
     * @param files  a track's file, by its path in the music
     */
    TempoPass(Supplier<Soundtrack.Tracks> tracks, Function<String, Optional<Path>> files, TrackTempo tempos) {
        this.tracks = tracks;
        this.files = files;
        this.tempos = tempos;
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
                Soundtrack.Tracks found = tracks.get();
                if (!found.complete()) {
                    Thread.sleep(Duration.ofSeconds(30));
                    continue;
                }
                List<String> order = new ArrayList<>(found.tracks());
                // A random order: an interrupted pass still leaves every part of the music with some.
                Collections.shuffle(order);
                int done = 0;
                for (String track : order) {
                    Optional<Path> file = files.apply(track);
                    if (file.isEmpty() || tempos.measured(file.get())) {
                        continue;
                    }
                    tempos.measure(file.get());
                    done++;
                    Thread.sleep(REST);
                }
                tempos.save();
                int finished = done;
                LOG.info(() -> "Tempos found for " + finished + " more tracks");
                Thread.sleep(AGAIN);
            }
        } catch (InterruptedException e) {
            // Stopped with the server; what was found is kept.
        }
    }
}
