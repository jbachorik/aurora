package mediacenter.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Optional;

import mediacenter.history.HistoryStore;
import mediacenter.history.PlaybackHistory;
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
