package mediacenter.history;

import java.time.Duration;

/**
 * Where a viewing stopped, and how long the whole video runs.
 *
 * <p>Both are kept because the fraction is what matters to a viewer — "forty
 * minutes into a film of two hours" — and because a position past the end of a
 * file that has since been replaced by a shorter cut must not be offered.
 */
public record ResumePoint(Duration position, Duration duration) {

    /** How much of a video must have played before it counts as watched. */
    public static final double WATCHED_FRACTION = 0.9;

    public ResumePoint {
        if (position == null || position.isNegative()) {
            throw new IllegalArgumentException("A resume position must not be negative");
        }
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException("A duration must not be negative");
        }
    }

    public static ResumePoint ofSeconds(double positionSeconds, double durationSeconds) {
        return new ResumePoint(
                Duration.ofMillis(Math.round(Math.max(0, positionSeconds) * 1000)),
                Duration.ofMillis(Math.round(Math.max(0, durationSeconds) * 1000)));
    }

    public double positionSeconds() {
        return position.toMillis() / 1000.0;
    }

    public double durationSeconds() {
        return duration.toMillis() / 1000.0;
    }

    /** How far through the video the position is, 0 when the duration is unknown. */
    public double fraction() {
        return duration.isZero() ? 0 : Math.min(1, (double) position.toMillis() / duration.toMillis());
    }

    /** Whether the viewing got far enough that only the credits can be left. */
    public boolean countsAsWatched() {
        return fraction() >= WATCHED_FRACTION;
    }
}
