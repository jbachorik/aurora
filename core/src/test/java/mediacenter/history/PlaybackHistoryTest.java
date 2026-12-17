package mediacenter.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlaybackHistoryTest {

    private static final Instant BASE = Instant.parse("2026-01-01T20:00:00Z");

    @Test
    void newestEntryComesFirst() {
        PlaybackHistory history = new PlaybackHistory();

        history.record(Path.of("/media/a.mkv"), "A", BASE);
        history.record(Path.of("/media/b.mkv"), "B", BASE.plusSeconds(60));

        assertEquals(List.of("B", "A"),
                history.entries().stream().map(PlaybackHistoryEntry::displayTitle).toList());
    }

    @Test
    @DisplayName("forgetting where a video stopped keeps its place and its timestamp")
    void forgettingAResumePointKeepsTheEntry() {
        PlaybackHistory history = new PlaybackHistory();
        Path film = Path.of("film.mkv");
        Path other = Path.of("other.mkv");
        history.recordProgress(film, "Film", Instant.ofEpochSecond(10), Optional.of(ResumePoint.ofSeconds(300, 1200)));
        history.recordProgress(other, "Other", Instant.ofEpochSecond(20), Optional.empty());

        assertTrue(history.forgetResume(film));

        assertEquals(Optional.empty(), history.resume(film));
        assertEquals(List.of(other, film), history.entries().stream().map(PlaybackHistoryEntry::mediaPath).toList());
        assertEquals(Instant.ofEpochSecond(10), history.entries().get(1).lastPlayed());
        assertFalse(history.forgetResume(film));
        assertFalse(history.forgetResume(Path.of("never.mkv")));
    }

    @Test
    @DisplayName("a folder started over forgets every viewing inside it, and only those")
    void forgettingAFolderForgetsWhatIsInside() {
        PlaybackHistory history = new PlaybackHistory();
        Path series = Path.of("/media/Series");
        history.recordProgress(series.resolve("Season 1/one.mkv"), "One", BASE, Optional.empty());
        history.recordProgress(series.resolve("two.mkv"), "Two", BASE.plusSeconds(60),
                Optional.of(ResumePoint.ofSeconds(300, 1200)));
        history.record(Path.of("/media/Series Two/one.mkv"), "Other", BASE.plusSeconds(120));

        assertTrue(history.forgetBelow(series));

        assertEquals(List.of("Other"),
                history.entries().stream().map(PlaybackHistoryEntry::displayTitle).toList());
        assertFalse(history.forgetBelow(series));
    }

    @Test
    @DisplayName("a moved file keeps its place and its timestamp in the history")
    void aMovedFileKeepsItsEntry() {
        PlaybackHistory history = new PlaybackHistory();
        history.record(Path.of("/media/Heat.1995.mkv"), "Heat 1995", BASE);
        history.record(Path.of("/media/b.mkv"), "B", BASE.plusSeconds(60));

        assertTrue(history.move(
                Path.of("/media/Heat.1995.mkv"),
                Path.of("/media/Heat.1995/Heat.1995.mkv")));

        PlaybackHistoryEntry moved = history.entries().getLast();
        assertEquals(Path.of("/media/Heat.1995/Heat.1995.mkv"), moved.mediaPath());
        assertEquals("Heat 1995", moved.displayTitle());
        assertEquals(BASE, moved.lastPlayed());
        assertFalse(history.move(Path.of("/media/unknown.mkv"), Path.of("/media/x.mkv")));
    }

    @Test
    @DisplayName("replaying a title moves it back to the front instead of duplicating it")
    void replayingMovesTheEntryToTheFront() {
        PlaybackHistory history = new PlaybackHistory();
        history.record(Path.of("/media/a.mkv"), "A", BASE);
        history.record(Path.of("/media/b.mkv"), "B", BASE.plusSeconds(60));

        history.record(Path.of("/media/a.mkv"), "A", BASE.plusSeconds(120));

        assertEquals(2, history.entries().size());
        assertEquals("A", history.entries().getFirst().displayTitle());
        assertEquals(BASE.plusSeconds(120), history.entries().getFirst().lastPlayed());
    }

    @Test
    void theOldestEntriesFallOffTheEnd() {
        PlaybackHistory history = new PlaybackHistory(3);

        for (int i = 0; i < 5; i++) {
            history.record(Path.of("/media/" + i + ".mkv"), "Title " + i, BASE.plusSeconds(i));
        }

        assertEquals(List.of("Title 4", "Title 3", "Title 2"),
                history.entries().stream().map(PlaybackHistoryEntry::displayTitle).toList());
    }

    @Test
    void mostRecentNeverAsksForMoreThanItHas() {
        PlaybackHistory history = new PlaybackHistory();
        assertTrue(history.isEmpty());
        assertTrue(history.mostRecent(10).isEmpty());

        history.record(Path.of("/media/a.mkv"), "A", BASE);

        assertEquals(1, history.mostRecent(10).size());
        assertFalse(history.isEmpty());
    }

    @Test
    void loadedEntriesAreSortedNewestFirst() {
        PlaybackHistory history = PlaybackHistory.of(List.of(
                new PlaybackHistoryEntry(Path.of("/media/old.mkv"), "Old", BASE),
                new PlaybackHistoryEntry(Path.of("/media/new.mkv"), "New", BASE.plusSeconds(600))));

        assertEquals(List.of("New", "Old"),
                history.entries().stream().map(PlaybackHistoryEntry::displayTitle).toList());
    }

    @Test
    void entriesNeedAPathATitleAndATimestamp() {
        assertThrows(IllegalArgumentException.class,
                () -> new PlaybackHistoryEntry(null, "A", BASE));
        assertThrows(IllegalArgumentException.class,
                () -> new PlaybackHistoryEntry(Path.of("/a.mkv"), " ", BASE));
        assertThrows(IllegalArgumentException.class,
                () -> new PlaybackHistoryEntry(Path.of("/a.mkv"), "A", null));
    }

    @Test
    @DisplayName("history survives a save/load round trip")
    void roundTripsThroughTheStore(@TempDir Path temp) {
        HistoryStore store = new HistoryStore(temp);
        PlaybackHistory history = new PlaybackHistory();
        history.record(Path.of("\\\\synology\\video\\Movies\\Dune.mkv"), "Dune", BASE);
        history.record(Path.of("/media/Arrival.mkv"), "Arrival", BASE.plusSeconds(30));

        assertTrue(store.save(history));
        PlaybackHistory reloaded = store.load();

        assertEquals(List.of("Arrival", "Dune"),
                reloaded.entries().stream().map(PlaybackHistoryEntry::displayTitle).toList());
        assertEquals(Path.of("\\\\synology\\video\\Movies\\Dune.mkv"),
                reloaded.entries().getLast().mediaPath());
        assertEquals(BASE, reloaded.entries().getLast().lastPlayed());
    }

    @Test
    void missingHistoryFileLoadsAsEmpty(@TempDir Path temp) {
        assertTrue(new HistoryStore(temp).load().isEmpty());
    }

    @Test
    void corruptHistoryIsQuarantined(@TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("history.json"), "not json at all");

        assertTrue(new HistoryStore(temp).load().isEmpty());
        assertTrue(Files.isRegularFile(temp.resolve("history.json.corrupt")));
    }

    @Test
    void entriesWithoutAPathAreSkipped(@TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("history.json"),
                "{\"entries\":[{\"title\":\"Broken\"},{\"path\":\"/media/ok.mkv\",\"title\":\"Ok\"}]}");

        PlaybackHistory history = new HistoryStore(temp).load();

        assertEquals(1, history.entries().size());
        assertEquals("Ok", history.entries().getFirst().displayTitle());
    }

    @Test
    @DisplayName("a resume point is stored, read back, and survives a launch that knows no position")
    void resumePointsAreKept(@TempDir Path temp) {
        Path film = Path.of("/media/Dune.mp4");
        PlaybackHistory history = new PlaybackHistory();
        history.recordProgress(film, "Dune", BASE, Optional.of(ResumePoint.ofSeconds(1500, 9300)));

        // What the JavaFX application does when it hands the file to VLC.
        history.record(film, "Dune", BASE.plusSeconds(60));
        assertEquals(Optional.of(ResumePoint.ofSeconds(1500, 9300)), history.resume(film));

        HistoryStore store = new HistoryStore(temp);
        assertTrue(store.save(history));
        PlaybackHistory reloaded = store.load();
        assertEquals(Optional.of(ResumePoint.ofSeconds(1500, 9300)), reloaded.resume(film));
        assertEquals(BASE.plusSeconds(60), reloaded.entries().getFirst().lastPlayed());

        reloaded.recordProgress(film, "Dune", BASE.plusSeconds(120), Optional.empty());
        assertTrue(reloaded.resume(film).isEmpty());
        assertTrue(reloaded.resume(Path.of("/media/unknown.mp4")).isEmpty());
    }

    @Test
    @DisplayName("a history file written before resume points existed still loads, and is written unchanged")
    void filesWithoutResumePointsStayAsTheyWere(@TempDir Path temp) throws Exception {
        String before = "{\"entries\":[{\"path\":\"/media/a.mkv\",\"title\":\"A\","
                + "\"lastPlayed\":\"2026-01-01T20:00:00Z\"}]}";
        HistoryStore store = new HistoryStore(temp);
        Files.writeString(store.file(), before);

        PlaybackHistory history = store.load();
        assertEquals(1, history.entries().size());
        assertTrue(history.entries().getFirst().resume().isEmpty());

        assertTrue(store.save(history));
        String after = Files.readString(store.file());
        assertFalse(after.contains("position"));
        assertFalse(after.contains("duration"));
    }

    @Test
    void ninetyPercentCountsAsWatched() {
        assertFalse(ResumePoint.ofSeconds(89, 100).countsAsWatched());
        assertTrue(ResumePoint.ofSeconds(90, 100).countsAsWatched());
        // An unknown duration can never be "nearly finished".
        assertFalse(ResumePoint.ofSeconds(500, 0).countsAsWatched());
    }
}
