package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SlideshowMusicTest {

    private static SlideshowMusic.Known known(Integer energy, String... genres) {
        return new SlideshowMusic.Known(Optional.ofNullable(energy), List.of(genres));
    }

    @Test
    @DisplayName("only tracks no livelier than allowed play, and never skipped artists or genres")
    void softAndNotSkipped() {
        Map<String, SlideshowMusic.Known> about = Map.of(
                "Quiet Band/Evenings/01 Lullaby.mp3", known(1, "folk"),
                "Quiet Band/Evenings/02 Stomp.mp3", known(4, "folk"),
                "Iron Choir/Thunder/01 Ballad.mp3", known(2, "heavy metal"),
                "Shouters - Live/03 Slow One.mp3", known(2, "rock"),
                "Harbour Trio/Tides/01 Waves.flac", known(2, "jazz"),
                "New Arrivals/First/01 Unknown.mp3", known(null));
        List<String> tracks = List.of("Quiet Band/Evenings/01 Lullaby.mp3", "Quiet Band/Evenings/02 Stomp.mp3",
                "Iron Choir/Thunder/01 Ballad.mp3", "Shouters - Live/03 Slow One.mp3",
                "Harbour Trio/Tides/01 Waves.flac", "New Arrivals/First/01 Unknown.mp3");

        assertEquals(List.of("Quiet Band/Evenings/01 Lullaby.mp3", "Harbour Trio/Tides/01 Waves.flac"),
                SlideshowMusic.suiting(tracks, about::get, 2, List.of("metal", "shouters")));
    }

    @Test
    @DisplayName("with nothing labelled soft enough, every track not skipped plays rather than none")
    void noneSoftEnough() {
        List<String> tracks = List.of("A/One.mp3", "B/Two.mp3", "C/Three.mp3");
        Map<String, SlideshowMusic.Known> about = Map.of("A/One.mp3", known(5), "B/Two.mp3", known(null, "punk rock"),
                "C/Three.mp3", known(null));
        assertEquals(List.of("A/One.mp3", "C/Three.mp3"), SlideshowMusic.suiting(tracks, about::get, 2, List.of("punk")));
    }

    @Test
    @DisplayName("an artist matches a whole folder name, or one starting with it and a dash, never part of a name")
    void artistMatchesFolders() {
        assertTrue(SlideshowMusic.skips("Shouters/Album/01.mp3", List.of(), List.of("shouters")));
        assertTrue(SlideshowMusic.skips("Shouters - Album/01.mp3", List.of(), List.of("Shouters")));
        assertFalse(SlideshowMusic.skips("The Shouters Revival/Album/01.mp3", List.of(), List.of("Shouters")));
        assertFalse(SlideshowMusic.skips("Album/Shouters.mp3", List.of(), List.of("Shouters")));
        assertFalse(SlideshowMusic.skips("Shouters/Album/01.mp3", List.of(), List.of()));
    }
}
