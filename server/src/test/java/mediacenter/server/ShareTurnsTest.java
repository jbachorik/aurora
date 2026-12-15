package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ShareTurnsTest {

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    /** A clock that moves only when slept on, or told to. */
    private final AtomicLong now = new AtomicLong(1_000 * SECOND);
    private final List<Long> slept = new ArrayList<>();

    private ShareTurns turns(int quietSeconds, int percent) {
        return new ShareTurns(Duration.ofSeconds(quietSeconds), percent, now::get, nanos -> {
            slept.add(nanos);
            now.addAndGet(nanos);
        });
    }

    @Test
    @DisplayName("background work waits until nobody has asked for anything for a while")
    void givesWayToPeople() throws InterruptedException {
        ShareTurns turns = turns(60, 100);
        turns.asked();
        now.addAndGet(20 * SECOND);
        assertTrue(turns.givingWay());

        long[] startedAt = new long[1];
        turns.take(() -> startedAt[0] = now.get());

        assertEquals(1_000 * SECOND + 60 * SECOND, startedAt[0], "a minute after the last request, not before");
        assertFalse(turns.givingWay());
    }

    @Test
    @DisplayName("before anyone has asked, nothing is waited for")
    void nobodyYet() throws InterruptedException {
        ShareTurns turns = turns(60, 100);
        assertFalse(turns.givingWay());
        turns.take(() -> 1);
        assertEquals(List.of(), slept);
    }

    @Test
    @DisplayName("after each piece the work rests, so that it takes no more than its part of the time")
    void restsToKeepToItsPart() throws InterruptedException {
        ShareTurns turns = turns(60, 25);

        turns.take(() -> now.addAndGet(10 * SECOND));

        assertEquals(List.of(30 * SECOND), slept, "ten seconds of reading at a quarter of the time: thirty of rest");
    }

    @Test
    @DisplayName("work made of other work takes its turn once, without waiting on itself")
    void aTurnHeldIsHeldAgain() throws InterruptedException {
        ShareTurns turns = turns(60, 50);

        int answer = turns.take(() -> {
            now.addAndGet(SECOND);
            return turns.take(() -> {
                now.addAndGet(SECOND);
                return 7;
            });
        });

        assertEquals(7, answer);
        assertEquals(List.of(2 * SECOND), slept, "one rest, for both");
    }

    @Test
    @DisplayName("one piece of background work reads at a time")
    void oneAtATime() throws InterruptedException {
        ShareTurns turns = new ShareTurns(Duration.ZERO, 100);
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(8);
        for (int i = 0; i < 8; i++) {
            Thread.ofVirtual().start(() -> {
                turns.quietly(() -> {
                    most.accumulateAndGet(inside.incrementAndGet(), Math::max);
                    Thread.sleep(5);
                    inside.decrementAndGet();
                    return null;
                }, null);
                done.countDown();
            });
        }
        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertEquals(1, most.get());
    }

    @Test
    @DisplayName("without holding back, work is neither delayed nor rested")
    void none() throws InterruptedException {
        ShareTurns turns = ShareTurns.none();
        turns.asked();
        assertFalse(turns.givingWay());
        assertEquals(3, turns.take(() -> 3));
    }
}
