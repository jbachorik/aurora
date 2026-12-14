package mediacenter.server;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/** Stopping background work, and waiting a little for it to be over, so nothing is written once closed. */
final class Shutdown {

    /** How long work that was asked to stop may take to stop. */
    static final Duration WAIT = Duration.ofSeconds(5);

    private Shutdown() {
    }

    /** Stops the executors' work and waits, all of them together at most {@link #WAIT}, for it to end. */
    static void now(ExecutorService... executors) {
        for (ExecutorService executor : executors) {
            executor.shutdownNow();
        }
        long until = System.nanoTime() + WAIT.toNanos();
        for (ExecutorService executor : executors) {
            try {
                executor.awaitTermination(Math.max(0, until - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
