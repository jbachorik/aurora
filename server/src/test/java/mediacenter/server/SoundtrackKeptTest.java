package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SoundtrackKeptTest {

    @TempDir
    Path temp;

    /** The tracks once the folder has been looked through, waiting for the look in the background. */
    private static List<String> looked(Soundtrack soundtrack) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Soundtrack.Tracks tracks = soundtrack.tracks();
            if (tracks.complete() && !tracks.tracks().isEmpty()) {
                return tracks.tracks();
            }
            Thread.sleep(25);
        }
        return soundtrack.tracks().tracks();
    }

    /** Waits for a look in the background to end, so that nothing is written once the test is over. */
    private static void settled(Soundtrack soundtrack) throws InterruptedException {
        for (int i = 0; i < 200 && soundtrack.looking(); i++) {
            Thread.sleep(25);
        }
        assertFalse(soundtrack.looking(), "the look through the folder ended");
    }

    @Test
    @DisplayName("the tracks found are there at once after a start, before the folder is looked through again")
    void keptBetweenStarts() throws IOException, InterruptedException {
        Path music = Files.createDirectories(temp.resolve("music/Artist/Album"));
        Files.writeString(music.resolve("01 One.mp3"), "x");
        Files.writeString(music.resolve("02 Two.mp3"), "x");
        Path kept = temp.resolve("state/soundtrack-tracks.json");
        List<String> first = looked(new Soundtrack(Optional.of(temp.resolve("music")), Clock.systemUTC(), Optional.of(kept)));
        assertEquals(2, first.size());
        assertTrue(Files.isRegularFile(kept));

        Soundtrack again = new Soundtrack(Optional.of(temp.resolve("music")), Clock.systemUTC(), Optional.of(kept));
        Soundtrack.Tracks atOnce = again.tracks();
        assertTrue(atOnce.complete());
        assertEquals(first, atOnce.tracks());
        settled(again);
    }

    @Test
    @DisplayName("a look that finds nothing, as when the share cannot be reached, keeps what was found before")
    void nothingFoundKeepsBefore() throws IOException, InterruptedException {
        Path music = Files.createDirectories(temp.resolve("music/Artist/Album"));
        Files.writeString(music.resolve("01 One.mp3"), "x");
        Path kept = temp.resolve("state/soundtrack-tracks.json");
        looked(new Soundtrack(Optional.of(temp.resolve("music")), Clock.systemUTC(), Optional.of(kept)));
        Files.delete(music.resolve("01 One.mp3"));

        Soundtrack again = new Soundtrack(Optional.of(temp.resolve("music")), Clock.systemUTC(), Optional.of(kept));
        again.tracks();
        settled(again);
        assertEquals(List.of("Artist/Album/01 One.mp3"), again.tracks().tracks());
        assertFalse(Files.readString(kept).contains("\"tracks\":[]"));
    }
}
