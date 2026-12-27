package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TempoPassTest {

    private static final int TRACKS = 50;

    @TempDir
    Path state;

    /** A clock that moves only when told to; the waiting itself is a moment's real sleep. */
    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private final ShareTurns turns = new ShareTurns(Duration.ofMinutes(1), 100, now::get, nanos -> Thread.sleep(1));
    private final AtomicInteger listed = new AtomicInteger();
    private final AtomicInteger lookedAt = new AtomicInteger();
    private TempoPass pass;

    @AfterEach
    void stop() {
        if (pass != null) {
            pass.stop();
        }
    }

    /** @param watchedFrom the track at which someone starts watching; 0 for never */
    private void start(int watchedFrom) {
        List<String> tracks = IntStream.range(0, TRACKS).mapToObj(i -> i + ".mp3").toList();
        pass = new TempoPass(() -> {
            listed.incrementAndGet();
            return new Soundtrack.Tracks(tracks, true);
        }, track -> {
            if (lookedAt.incrementAndGet() == watchedFrom) {
                turns.asked();
            }
            return Optional.empty();
        }, new TrackTempo(state, Optional::empty), turns);
        pass.start();
    }

    @Test
    @DisplayName("the check of the tracks stops when someone starts watching, and goes on once they are done")
    void waitsPartWay() throws InterruptedException {
        start(10);
        assertTrue(within(() -> lookedAt.get() >= 10));

        Thread.sleep(200);
        assertEquals(10, lookedAt.get(), "no further track is looked at while someone is watching");

        now.addAndGet(TimeUnit.MINUTES.toNanos(2));
        assertTrue(within(() -> lookedAt.get() == TRACKS), "the rest are looked at afterwards");
    }

    @Test
    @DisplayName("with someone watching already, the music is not looked through at all until they are done")
    void waitsToStart() throws InterruptedException {
        turns.asked();
        start(0);

        Thread.sleep(200);
        assertEquals(0, listed.get(), "the music's folder is let be");
        assertEquals(0, lookedAt.get());

        now.addAndGet(TimeUnit.MINUTES.toNanos(2));
        assertTrue(within(() -> lookedAt.get() == TRACKS));
    }

    private static boolean within(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        return condition.getAsBoolean();
    }
}
