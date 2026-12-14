package mediacenter.history;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

/**
 * One "recently played" record.
 *
 * <p>A player that hands the file to VLC records only the fact that it was
 * launched — where VLC stopped is VLC's business. A head that plays the video
 * itself, such as the television server, knows the position and stores it as a
 * {@link ResumePoint}; an entry without one simply has nothing to resume.
 */
public record PlaybackHistoryEntry(
        Path mediaPath, String displayTitle, Instant lastPlayed, Optional<ResumePoint> resume) {

    public PlaybackHistoryEntry {
        if (mediaPath == null) {
            throw new IllegalArgumentException("Media path must not be null");
        }
        if (displayTitle == null || displayTitle.isBlank()) {
            throw new IllegalArgumentException("Display title must not be blank");
        }
        if (lastPlayed == null) {
            throw new IllegalArgumentException("Timestamp must not be null");
        }
        resume = resume == null ? Optional.empty() : resume;
    }

    /** An entry for a launch whose position nobody knows. */
    public PlaybackHistoryEntry(Path mediaPath, String displayTitle, Instant lastPlayed) {
        this(mediaPath, displayTitle, lastPlayed, Optional.empty());
    }
}
