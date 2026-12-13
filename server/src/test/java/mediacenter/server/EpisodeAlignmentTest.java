package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import mediacenter.server.EpisodeAlignment.Judge;
import mediacenter.server.EpisodeAlignment.Slot;
import mediacenter.server.EpisodeAlignment.Video;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EpisodeAlignmentTest {

    /** A season after season of the given sizes. */
    private static List<Slot> slots(int... sizes) {
        List<Slot> slots = new ArrayList<>();
        for (int season = 1; season <= sizes.length; season++) {
            for (int episode = 1; episode <= sizes[season - 1]; episode++) {
                slots.add(new Slot(season, episode, "S" + season + "E" + episode));
            }
        }
        return slots;
    }

    private static Video found(String path, int place) {
        return new Video(path, path, OptionalInt.of(place));
    }

    private static Video unknown(String path) {
        return new Video(path, path, OptionalInt.empty());
    }

    @Test
    @DisplayName("videos between anchors take the episodes between, one by one, where as many")
    void pairsOffInOrder() {
        List<Video> videos = List.of(found("a", 0), unknown("b"), unknown("c"), found("d", 3), unknown("e"));
        Map<String, Slot> placed = EpisodeAlignment.align(videos, slots(5), Judge.NONE);
        assertEquals(Map.of("b", new Slot(1, 2, "S1E2"), "c", new Slot(1, 3, "S1E3"), "e", new Slot(1, 5, "S1E5")),
                placed);
    }

    @Test
    @DisplayName("seasons cut differently on disk still pair off across TMDB's")
    void acrossSeasons() {
        // Two disk seasons of three, TMDB's one of four and one of two: no anchor at all.
        List<Video> videos = List.of(unknown("1/1"), unknown("1/2"), unknown("1/3"),
                unknown("2/1"), unknown("2/2"), unknown("2/3"));
        Map<String, Slot> placed = EpisodeAlignment.align(videos, slots(4, 2), Judge.NONE);
        assertEquals(new Slot(1, 4, "S1E4"), placed.get("2/1"));
        assertEquals(new Slot(2, 2, "S2E2"), placed.get("2/3"));
    }

    @Test
    @DisplayName("where the counts differ the judge is asked, and only its pairs in order are kept")
    void judgeSettles() {
        List<Video> videos = List.of(found("a", 0), unknown("b"), unknown("c"), found("d", 5));
        List<List<Video>> asked = new ArrayList<>();
        Judge judge = (gap, gapSlots) -> {
            asked.add(gap);
            assertEquals(4, gapSlots.size());
            return Optional.of(Map.of(0, 2, 1, 1));
        };
        Map<String, Slot> placed = EpisodeAlignment.align(videos, slots(6), judge);
        assertEquals(List.of(List.of(unknown("b"), unknown("c"))), asked);
        assertEquals(Map.of("b", new Slot(1, 4, "S1E4")), placed, "c's pair runs backwards and is dropped");
    }

    @Test
    @DisplayName("without a judge, a stretch that does not pair off stays unplaced")
    void noJudgeNoGuess() {
        List<Video> videos = List.of(found("a", 0), unknown("b"), found("c", 4));
        assertTrue(EpisodeAlignment.align(videos, slots(5), Judge.NONE).isEmpty());
    }

    @Test
    @DisplayName("past TMDB's last episode nothing is placed")
    void pastTheList() {
        List<Video> videos = List.of(found("a", 1), unknown("b"), unknown("c"));
        assertTrue(EpisodeAlignment.align(videos, slots(2), Judge.NONE).isEmpty());
    }

    @Test
    @DisplayName("a found place out of order anchors nothing and takes no part")
    void outOfOrderAnchor() {
        List<Video> videos = List.of(found("a", 0), found("x", 9), unknown("b"), found("c", 2), unknown("d"));
        assertArrayEquals(new boolean[] {true, false, false, true, false}, EpisodeAlignment.anchors(videos));
        assertEquals(Map.of("b", new Slot(1, 2, "S1E2"), "d", new Slot(1, 4, "S1E4")),
                EpisodeAlignment.align(videos, slots(4), Judge.NONE));
    }

    @Test
    @DisplayName("where TMDB names no episode in a stretch, the judge is not asked")
    void nothingToJudge() {
        List<Video> videos = List.of(unknown("a"), unknown("b"));
        List<Slot> unnamed = List.of(new Slot(1, 1, "Episode 1"), new Slot(1, 2, "Episode 2"),
                new Slot(1, 3, "Эпизод 3"));
        Judge never = (gap, gapSlots) -> {
            throw new AssertionError("asked");
        };
        assertTrue(EpisodeAlignment.align(videos, unnamed, never).isEmpty());
    }

    @Test
    @DisplayName("seasons numbered differently on disk are TMDB's, where they hold as many episodes in order")
    void renumberedSeasons() {
        // Disk: 1 (2 episodes), 2 (3), 11 (2), 12 (2); TMDB: 1, 2, 3, 4 of the same sizes.
        List<Integer> disk = List.of(1, 1, 2, 2, 2, 11, 11, 12, 12);
        Map<Integer, Integer> tmdb = Map.of(0, 5, 1, 2, 2, 3, 3, 2, 4, 2);
        assertEquals(Optional.of(Map.of(1, 1, 2, 2, 11, 3, 12, 4)), EpisodeAlignment.renumbered(disk, tmdb));
        assertEquals(Optional.empty(), EpisodeAlignment.renumbered(List.of(1, 1, 2, 2, 2), Map.of(1, 2, 2, 3)),
                "numbered alike");
        assertEquals(Optional.empty(), EpisodeAlignment.renumbered(List.of(1, 1, 5, 5, 5), Map.of(1, 2, 2, 4)),
                "sizes differ");
        assertEquals(Optional.empty(), EpisodeAlignment.renumbered(List.of(1, 5, 1, 5), Map.of(1, 2, 2, 2)),
                "a season scattered");
    }

    @Test
    @DisplayName("a double TMDB lists as one, twice as long, is split where the disk holds it as two files")
    void doubles() {
        List<Slot> season = List.of(new Slot(6, 14, "a", 23, 0), new Slot(6, 15, "Could Have Been", 45, 0),
                new Slot(6, 16, "Unagi", 22, 0), new Slot(6, 17, "Proposal", 44, 0));
        List<Slot> split = EpisodeAlignment.splitDoubles(season, 6).orElseThrow();
        assertEquals(List.of(new Slot(6, 14, "a", 23, 0), new Slot(6, 15, "Could Have Been", 45, 1),
                new Slot(6, 15, "Could Have Been", 45, 2), new Slot(6, 16, "Unagi", 22, 0),
                new Slot(6, 17, "Proposal", 44, 1), new Slot(6, 17, "Proposal", 44, 2)), split);
        assertEquals(Optional.empty(), EpisodeAlignment.splitDoubles(season, 4), "the disk holds them whole");
        assertEquals(Optional.empty(), EpisodeAlignment.splitDoubles(season, 5), "the counts do not say which");
        assertEquals(Optional.empty(), EpisodeAlignment.splitDoubles(
                List.of(new Slot(1, 1, "x"), new Slot(1, 2, "y")), 3), "lengths not known");
    }
}
