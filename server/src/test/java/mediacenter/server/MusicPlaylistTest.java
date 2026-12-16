package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import mediacenter.json.Json;
import mediacenter.json.JsonException;

class MusicPlaylistTest {

    private static final List<String> TRACKS = List.of("Koop/Waltz/01.mp3", "Koop/Waltz/02.mp3",
            "Metallica/Black/01.mp3", "Pink Martini/Sympathique/01.mp3");

    @Test
    @DisplayName("the model is shown every album with its moods, and its choice, by number, is played")
    void chosen() {
        String[] asked = new String[1];
        MusicPlaylist playlists = new MusicPlaylist(Optional.of((prompt, subject) -> {
            asked[0] = prompt;
            try {
                return Optional.of(Json.parseObject("{\"albums\": [1, 3, 99], \"title\": \"Klidný večer\"}"));
            } catch (JsonException e) {
                throw new AssertionError(e);
            }
        }), new Random(1));
        MusicPlaylist.Playlist playlist = playlists.make("klidný večer", TRACKS, album -> album.startsWith("Koop")
                ? Optional.of(new SmartSoundtrack.Mood(List.of("calm", "dreamy"), 2)) : Optional.empty());
        assertTrue(asked[0].contains("1: Koop / Waltz [calm, dreamy; energy 2]"));
        assertTrue(asked[0].contains("2: Metallica / Black\n"));
        assertEquals("Klidný večer", playlist.title());
        assertEquals(Set.of("Koop/Waltz/01.mp3", "Koop/Waltz/02.mp3", "Pink Martini/Sympathique/01.mp3"),
                Set.copyOf(playlist.tracks()));
    }

    @Test
    @DisplayName("without the model, the albums whose names hold every word")
    void plain() {
        MusicPlaylist.Playlist playlist = new MusicPlaylist(Optional.empty(), new Random(1))
                .make("pink martini", TRACKS, album -> Optional.empty());
        assertEquals(List.of("Pink Martini/Sympathique/01.mp3"), playlist.tracks());
    }

    @Test
    @DisplayName("too many albums to show: an even spread of them")
    void spread() {
        List<String> albums = IntStream.range(0, 4000).mapToObj(i -> "a" + i).toList();
        List<String> shown = MusicPlaylist.shown(albums);
        assertEquals(MusicPlaylist.ALBUMS_SHOWN, shown.size());
        assertEquals("a0", shown.getFirst());
        assertEquals(shown.size(), shown.stream().collect(Collectors.toSet()).size());
    }

    @Test
    @DisplayName("albums chosen before are played as they are now; one gone since is passed over")
    void playChosen() {
        MusicPlaylist.Playlist playlist = new MusicPlaylist(Optional.empty(), new Random(1)).play(
                new MusicPlaylist.Choice(List.of("Koop/Waltz", "Gone/Away"), "Evening", true), TRACKS);
        assertEquals(Set.of("Koop/Waltz/01.mp3", "Koop/Waltz/02.mp3"), Set.copyOf(playlist.tracks()));
        assertEquals("Evening", playlist.title());
    }
}
