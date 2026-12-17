package mediacenter.history;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Most-recently-played-first list of launched media, bounded so the file stays
 * small and the home screen stays fast.
 */
public final class PlaybackHistory {

    public static final int DEFAULT_CAPACITY = 60;

    private final int capacity;
    private final List<PlaybackHistoryEntry> entries = new ArrayList<>();

    public PlaybackHistory() {
        this(DEFAULT_CAPACITY);
    }

    public PlaybackHistory(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive");
        }
        this.capacity = capacity;
    }

    public static PlaybackHistory of(List<PlaybackHistoryEntry> entries) {
        PlaybackHistory history = new PlaybackHistory();
        history.replaceAll(entries);
        return history;
    }

    /**
     * Records a playback, moving an already-known path back to the front.
     *
     * <p>A resume point the path already carried is kept: this is the launch
     * of a player that will not say where it stopped, which is no reason to
     * forget what another player learned.
     */
    public synchronized void record(Path mediaPath, String displayTitle, Instant timestamp) {
        Optional<ResumePoint> known = resume(mediaPath);
        entries.removeIf(entry -> entry.mediaPath().equals(mediaPath));
        entries.addFirst(new PlaybackHistoryEntry(mediaPath, displayTitle, timestamp, known));
        trim();
    }

    /**
     * Records how far a viewing has got, moving the path to the front.
     *
     * @param resume where it stopped; empty forgets the position, which is
     *               what finishing a video does
     */
    public synchronized void recordProgress(
            Path mediaPath, String displayTitle, Instant timestamp, Optional<ResumePoint> resume) {
        entries.removeIf(entry -> entry.mediaPath().equals(mediaPath));
        entries.addFirst(new PlaybackHistoryEntry(mediaPath, displayTitle, timestamp, resume));
        trim();
    }

    /** Where the last viewing of this file stopped, when that is known. */
    public synchronized Optional<ResumePoint> resume(Path mediaPath) {
        for (PlaybackHistoryEntry entry : entries) {
            if (entry.mediaPath().equals(mediaPath)) {
                return entry.resume();
            }
        }
        return Optional.empty();
    }

    /**
     * Forgets where the last viewing of a file stopped, keeping it in the list
     * where it was: being told to start over is not a fresh viewing.
     *
     * @return whether there was a position to forget
     */
    public synchronized boolean forgetResume(Path mediaPath) {
        for (int i = 0; i < entries.size(); i++) {
            PlaybackHistoryEntry entry = entries.get(i);
            if (entry.mediaPath().equals(mediaPath) && entry.resume().isPresent()) {
                entries.set(i, new PlaybackHistoryEntry(
                        mediaPath, entry.displayTitle(), entry.lastPlayed(), Optional.empty()));
                return true;
            }
        }
        return false;
    }

    /**
     * Forgets every viewing of the files inside a folder, at any depth: a
     * series started over has neither a place to resume nor an episode last
     * seen.
     *
     * @return whether any entry went
     */
    public synchronized boolean forgetBelow(Path folder) {
        return entries.removeIf(entry -> entry.mediaPath().startsWith(folder) && !entry.mediaPath().equals(folder));
    }

    /**
     * Follows a file the library has moved, keeping its place in the list and
     * its timestamp — a reorganised shelf is not a fresh viewing.
     *
     * @return whether an entry actually changed
     */
    public synchronized boolean move(Path from, Path to) {
        for (int i = 0; i < entries.size(); i++) {
            PlaybackHistoryEntry entry = entries.get(i);
            if (entry.mediaPath().equals(from)) {
                entries.set(i, new PlaybackHistoryEntry(
                        to, entry.displayTitle(), entry.lastPlayed(), entry.resume()));
                return true;
            }
        }
        return false;
    }

    /** Newest first. */
    public synchronized List<PlaybackHistoryEntry> entries() {
        return List.copyOf(entries);
    }

    public synchronized List<PlaybackHistoryEntry> mostRecent(int limit) {
        return List.copyOf(entries.subList(0, Math.min(limit, entries.size())));
    }

    public synchronized boolean isEmpty() {
        return entries.isEmpty();
    }

    public synchronized void replaceAll(List<PlaybackHistoryEntry> replacement) {
        entries.clear();
        entries.addAll(replacement);
        entries.sort(Comparator.comparing(PlaybackHistoryEntry::lastPlayed).reversed());
        trim();
    }

    private void trim() {
        while (entries.size() > capacity) {
            entries.removeLast();
        }
    }
}
