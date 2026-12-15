package mediacenter.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EpisodeOrderTest {

    @Test
    @DisplayName("tags, words and leading numbers give a place in the series")
    void readsPositions() {
        assertEquals(position(1, 2), EpisodeOrder.position("Show.S01E02.1080p.mkv"));
        assertEquals(position(2, 10), EpisodeOrder.position("Show 2x10.avi"));
        assertEquals(position(1, 3), EpisodeOrder.position("Series 1 - Episode 3.mp4"));
        assertEquals(position(2, 4), EpisodeOrder.position("Season 2 Ep. 4 - Title.mkv"));
        assertEquals(position(1, 7), EpisodeOrder.position("Pat a Mat - díl 7.avi"));
        assertEquals(position(3, 1), EpisodeOrder.position("Řada 3 díl 1.mkv"));
        assertEquals(position(1, 12), EpisodeOrder.position("Folge 12.mp4"));
        assertEquals(position(1, 5), EpisodeOrder.position("05 - The Hound.avi"));
        assertEquals(position(1, 2), EpisodeOrder.position("Ordinatory.(02.serija).2010.XviD.DVDRip.avi"));
        assertEquals(position(1, 3), EpisodeOrder.position("Krkonoše 3. díl.mp4"));
        assertEquals(position(2, 1), EpisodeOrder.position("Aardvark Lane 201 The Visitor (09-17-65).avi"));
        assertEquals(position(1, 1), EpisodeOrder.position("Tom And Rex - 001 - First Chase (1940).avi"));
        assertEquals(position(1, 45), EpisodeOrder.position("Tom And Rex - 045 - Rex_s Diary (1949).avi"));
        assertEquals(position(1, 7), EpisodeOrder.position("Show - 07 - Title.mkv"));
        // Three digits between dashes without a leading zero stay season and episode.
        assertEquals(position(1, 2), EpisodeOrder.position("Orbit Street - 102 - Title.mkv"));
        assertEquals(position(3, 12), EpisodeOrder.position("Orbit Street - 312 - Title.mkv"));
        assertEquals(position(1, 3), EpisodeOrder.position(
                "Volshebny.les.Tom.3.Kamen.(Rus).Group.avi"));
        assertEquals(position(1, 7), EpisodeOrder.position("Lesnye.druzya.S07.1969-1986.RUS.BDRip.XviD.AC3.-GROUP.avi"));
        assertEquals(position(1, 4), EpisodeOrder.position("Lesnye.druzya.vypusk.4.avi"));
    }

    @Test
    @DisplayName("Tom of Tom and Rex is a name, not a volume")
    void tomIsAName() {
        assertEquals(Optional.empty(), EpisodeOrder.position("Tom And Rex - First Chase.avi"));
    }

    @Test
    @DisplayName("years, resolutions and words that only contain 'ep' are no place")
    void ignoresLookalikes() {
        assertEquals(Optional.empty(), EpisodeOrder.position("2001 - A Space Odyssey.mkv"));
        assertEquals(Optional.empty(), EpisodeOrder.position("Film 1280x720.mp4"));
        assertEquals(Optional.empty(), EpisodeOrder.position("Deep 9.mkv"));
        assertEquals(Optional.empty(), EpisodeOrder.position("Step 3.mkv"));
        assertEquals(Optional.empty(), EpisodeOrder.position("Film.720p.x264.mkv"));
    }

    @Test
    @DisplayName("a run of episodes is ordered by season and episode")
    void ordersEpisodes() {
        List<String> names = sorted(List.of("Show - Episode 10.mkv", "Show - Episode 2.mkv",
                "Show - Season 2 Episode 1.mkv", "Show - Episode 1.mkv"));
        assertEquals(List.of("Show - Episode 1.mkv", "Show - Episode 2.mkv", "Show - Episode 10.mkv",
                "Show - Season 2 Episode 1.mkv"), names);
        assertTrue(EpisodeOrder.isRun(names));
    }

    @Test
    @DisplayName("half of a two-part episode keeps the episode's own number")
    void partIsNotAnEpisode() {
        List<String> names = sorted(List.of(
                "Aardvark Lane 203 The Storm (part 2)(10-01-65).avi",
                "Aardvark Lane 202 The Storm (part 1)(09-24-65).avi",
                "Aardvark Lane 201 The Visitor (09-17-65).avi"));
        assertEquals(List.of("Aardvark Lane 201 The Visitor (09-17-65).avi",
                "Aardvark Lane 202 The Storm (part 1)(09-24-65).avi",
                "Aardvark Lane 203 The Storm (part 2)(10-01-65).avi"), names);
        assertTrue(EpisodeOrder.isRun(names));
    }

    @Test
    @DisplayName("anything else by name, numbers read as numbers")
    void ordersNaturally() {
        List<String> names = sorted(List.of("Movie 10.mkv", "movie 9.mkv", "Another.mkv", "Movie 9.mkv"));
        assertEquals(List.of("Another.mkv", "Movie 9.mkv", "movie 9.mkv", "Movie 10.mkv"), names);
        assertFalse(EpisodeOrder.isRun(names));
        assertFalse(EpisodeOrder.isRun(List.of("Show S01E01.mkv")));
        assertTrue(EpisodeOrder.NATURAL.compare("Season 2", "Season 10") < 0);
        assertTrue(EpisodeOrder.NATURAL.compare("Season 02", "Season 2") != 0);
    }

    private static List<String> sorted(List<String> names) {
        List<String> copy = new ArrayList<>(names);
        EpisodeOrder.sort(copy, Function.identity());
        return copy;
    }

    private static Optional<EpisodeOrder.Position> position(int season, int episode) {
        return Optional.of(new EpisodeOrder.Position(season, episode));
    }
}
