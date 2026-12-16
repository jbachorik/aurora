package mediacenter.server;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * The shares' time, shared out between the people using the server and the
 * work it does behind them.
 *
 * <p>A share read by several things at once can slow to a crawl for all of
 * them: a NAS's disks seeking between a dozen files deliver almost none of
 * any. So the background work (labelling photographs, measuring tempos,
 * identifying titles) reads one piece at a time, and only:
 * <ul>
 *   <li>once nobody has asked for anything for a while, since a television
 *       or a browser in use must never wait behind it, and</li>
 *   <li>for at most a part of the time, resting after each piece long enough
 *       to keep to it, so that whoever starts using the server finds the
 *       shares nearly idle.</li>
 * </ul>
 * A turn already held by the thread is held again at no cost, so a piece of
 * work that is made of others takes its turn once.
 */
final class ShareTurns {

    /** How often a waiting turn looks again whether the people have gone quiet. */
    private static final long LOOK_AGAIN_NANOS = TimeUnit.SECONDS.toNanos(1);

    /** A piece of background work. */
    @FunctionalInterface
    interface Work<T> {
        T call() throws InterruptedException;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    private final long quietNanos;
    private final int percent;
    private final LongSupplier clock;
    private final Sleeper sleeper;
    private final ReentrantLock turn = new ReentrantLock(true);
    private volatile long lastAsked;
    private volatile boolean askedYet;

    /**
     * @param quiet   how long after the last request the background waits
     * @param percent the most of the time the background may read, 1 to 100
     */
    ShareTurns(Duration quiet, int percent) {
        this(quiet, percent, System::nanoTime, nanos -> TimeUnit.NANOSECONDS.sleep(nanos));
    }

    /** No holding back at all: for work that is not the server's own, and for tests. */
    static ShareTurns none() {
        return new ShareTurns(Duration.ZERO, 100);
    }

    ShareTurns(Duration quiet, int percent, LongSupplier clock, Sleeper sleeper) {
        this.quietNanos = quiet.toNanos();
        this.percent = Math.clamp(percent, 1, 100);
        this.clock = clock;
        this.sleeper = sleeper;
    }

    /** Someone asked the server for something: the background holds back. */
    void asked() {
        lastAsked = clock.getAsLong();
        askedYet = true;
    }

    /** Whether the background is holding back for someone using the server now. */
    boolean givingWay() {
        return askedYet && clock.getAsLong() - lastAsked < quietNanos;
    }

    /**
     * Does one piece of background work in its turn: once nobody has asked
     * for a while, alone, and followed by its rest.
     */
    <T> T take(Work<T> work) throws InterruptedException {
        if (turn.isHeldByCurrentThread()) {
            return work.call();
        }
        turn.lockInterruptibly();
        try {
            while (givingWay()) {
                sleeper.sleep(Math.min(LOOK_AGAIN_NANOS, quietNanos - (clock.getAsLong() - lastAsked)));
            }
            long started = clock.getAsLong();
            try {
                return work.call();
            } finally {
                long took = clock.getAsLong() - started;
                long rest = took * (100 - percent) / percent;
                if (rest > 0) {
                    sleeper.sleep(rest);
                }
            }
        } finally {
            turn.unlock();
        }
    }

    /** {@link #take} for work that throws nothing checked; interrupted, it gives up and answers {@code orElse}. */
    <T> T quietly(Work<T> work, T orElse) {
        try {
            return take(work);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return orElse;
        }
    }
}
