package mediacenter.server;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * What one of the server's background jobs is doing, for the settings page's
 * status tab: working through n of m, resting after failures, or waiting for
 * its next pass. The job tells it as it goes; the page reads the latest.
 */
final class Activity {

    /** Where a job stands. */
    enum State {
        /** Not under way yet: started with the server, nothing done so far. */
        STARTING,
        /** Going through its work now. */
        WORKING,
        /** Let be for a while after failures. */
        RESTING,
        /** Done for now, until its next pass or until it is asked. */
        WAITING
    }

    /**
     * One moment of a job.
     *
     * @param note  what it is doing, for a person
     * @param done  how much is done, with {@code total}; both 0 when that is not known
     * @param until when it goes on, while it rests or waits for a time
     */
    record Snapshot(State state, String note, long done, long total, Optional<Instant> until) {
    }

    private final Clock clock;
    private volatile Snapshot now;

    Activity() {
        this(Clock.systemUTC());
    }

    Activity(Clock clock) {
        this.clock = clock;
        this.now = new Snapshot(State.STARTING, "", 0, 0, Optional.empty());
    }

    void working(String note, long done, long total) {
        now = new Snapshot(State.WORKING, note, done, total, Optional.empty());
    }

    /** Rests for this long, keeping the counts it had. */
    void resting(String note, Duration rest) {
        Snapshot before = now;
        now = new Snapshot(State.RESTING, note, before.done(), before.total(), Optional.of(clock.instant().plus(rest)));
    }

    /** Done for now; goes on after this long, or when it is asked if there is no time. */
    void waiting(String note, long done, long total, Optional<Duration> next) {
        now = new Snapshot(State.WAITING, note, done, total, next.map(clock.instant()::plus));
    }

    Snapshot snapshot() {
        return now;
    }
}
