package mediacenter.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import mediacenter.history.HistoryStore;
import mediacenter.history.PlaybackHistory;
import mediacenter.history.PlaybackHistoryEntry;
import mediacenter.history.ResumePoint;
import mediacenter.history.WatchedStore;
import mediacenter.history.WatchedVideos;

/**
 * Watched marks and resume points, in the files the JavaFX application reads.
 *
 * <p>{@code watched.json} and {@code history.json} are the application's own,
 * in its own format and keyed the same way — by the file's full path — so a
 * film watched on the television is marked in the media center and the other
 * way round, wherever the two share a data directory.
 *
 * <p>Sharing means the other head may have written since this one last read.
 * Each file is therefore read again before it is changed whenever its
 * modification time has moved, so neither head writes over the other's marks.
 */
final class ViewingState {

    private final WatchedStore watchedStore;
    private final HistoryStore historyStore;
    private WatchedVideos watched;
    private PlaybackHistory history;
    private FileTime watchedStamp;
    private FileTime historyStamp;

    ViewingState(Path stateDirectory) {
        this.watchedStore = new WatchedStore(stateDirectory);
        this.historyStore = new HistoryStore(stateDirectory);
        this.watched = watchedStore.load();
        this.history = historyStore.load();
        this.watchedStamp = stamp(watchedStore.file());
        this.historyStamp = stamp(historyStore.file());
    }

    synchronized boolean isWatched(Path video) {
        refresh();
        return watched.isWatched(video);
    }

    synchronized Optional<ResumePoint> resume(Path video) {
        refresh();
        return history.resume(video);
    }

    /**
     * Records how far a viewing has got.
     *
     * <p>Far enough that only the credits can be left, and the video is marked
     * watched and its resume point forgotten — the next viewing starts at the
     * beginning. Anything short of that is where the next viewing resumes.
     *
     * @return whether the video is watched now
     */
    synchronized boolean report(Path video, String title, ResumePoint point) {
        refresh();
        boolean finished = point.countsAsWatched();
        history.recordProgress(video, title, Instant.now(), finished ? Optional.empty() : Optional.of(point));
        historyStore.save(history);
        historyStamp = stamp(historyStore.file());
        if (finished && watched.mark(video)) {
            watchedStore.save(watched);
            watchedStamp = stamp(watchedStore.file());
        }
        return watched.isWatched(video);
    }

    /**
     * Marks videos watched, as finishing them would: the mark is set and where
     * a viewing stopped is forgotten.
     *
     * @return how many of them changed
     */
    synchronized int markWatched(List<Path> videos) {
        refresh();
        int changed = 0;
        boolean historyChanged = false;
        for (Path video : videos) {
            boolean marked = watched.mark(video);
            boolean forgot = history.forgetResume(video);
            historyChanged |= forgot;
            if (marked || forgot) {
                changed++;
            }
        }
        if (historyChanged) {
            historyStore.save(history);
            historyStamp = stamp(historyStore.file());
        }
        if (changed > 0) {
            watchedStore.save(watched);
            watchedStamp = stamp(watchedStore.file());
        }
        return changed;
    }

    /**
     * Clears the watched mark from a video. Where its viewing stopped is kept:
     * that is a separate question.
     *
     * @return whether the mark was cleared
     */
    synchronized boolean markUnwatched(Path video) {
        refresh();
        boolean changed = watched.reset(video);
        if (changed) {
            watchedStore.save(watched);
            watchedStamp = stamp(watchedStore.file());
        }
        return changed;
    }

    /**
     * Starts a folder over: clears the watched marks from everything inside
     * it, and forgets every viewing there, where each stopped and which was
     * seen last, so that continuing a series begins at its first episode.
     *
     * @return whether anything was cleared
     */
    synchronized boolean startOver(Path folder) {
        refresh();
        boolean marks = watched.resetBelow(folder);
        boolean viewings = history.forgetBelow(folder);
        if (viewings) {
            historyStore.save(history);
            historyStamp = stamp(historyStore.file());
        }
        if (marks) {
            watchedStore.save(watched);
            watchedStamp = stamp(watchedStore.file());
        }
        return marks || viewings;
    }

    /**
     * What has been seen, at one moment: when each video was last played, of
     * those the history still holds, and which are marked watched.
     */
    record Seen(Map<Path, Instant> played, Set<Path> watched) {
    }

    synchronized Seen seen() {
        refresh();
        Map<Path, Instant> played = new LinkedHashMap<>();
        for (PlaybackHistoryEntry entry : history.entries()) {
            played.putIfAbsent(entry.mediaPath(), entry.lastPlayed());
        }
        return new Seen(played, Set.copyOf(watched.paths()));
    }

    /**
     * Forgets where the last viewing of a video stopped: the next one starts
     * at the beginning.
     *
     * @return whether there was a position to forget
     */
    synchronized boolean forgetResume(Path video) {
        refresh();
        boolean changed = history.forgetResume(video);
        if (changed) {
            historyStore.save(history);
            historyStamp = stamp(historyStore.file());
        }
        return changed;
    }

    /**
     * Carries the watched mark and the resume point of a file over to the one
     * that took its place.
     */
    synchronized void move(Path from, Path to) {
        refresh();
        if (history.move(from, to)) {
            historyStore.save(history);
            historyStamp = stamp(historyStore.file());
        }
        if (watched.move(from, to)) {
            watchedStore.save(watched);
            watchedStamp = stamp(watchedStore.file());
        }
    }

    /** Picks up what another head wrote since the files were last read here. */
    private void refresh() {
        FileTime watchedNow = stamp(watchedStore.file());
        if (!watchedNow.equals(watchedStamp)) {
            watched = watchedStore.load();
            watchedStamp = watchedNow;
        }
        FileTime historyNow = stamp(historyStore.file());
        if (!historyNow.equals(historyStamp)) {
            history = historyStore.load();
            historyStamp = historyNow;
        }
    }

    private static FileTime stamp(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }
}
