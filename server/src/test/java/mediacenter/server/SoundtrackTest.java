package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SoundtrackTest {

    @TempDir
    Path folder;

    private Path file(String path) throws IOException {
        Path file = folder.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "x");
    }

    private static Soundtrack.Tracks found(Soundtrack soundtrack) {
        Instant until = Instant.now().plus(Duration.ofSeconds(10));
        Soundtrack.Tracks tracks = soundtrack.tracks();
        while (!tracks.complete() && Instant.now().isBefore(until)) {
            Thread.onSpinWait();
            tracks = soundtrack.tracks();
        }
        return tracks;
    }

    @Test
    @DisplayName("every track in the folder and its folders is found, nothing else")
    void tracks() throws IOException {
        file("music/Artist/Album/01 - One.mp3");
        file("music/Artist/Album/02 - Two.FLAC");
        file("music/loose.m4a");
        file("music/Artist/Album/cover.jpg");
        file("music/Artist/.hidden.mp3");
        file("elsewhere/outside.mp3");
        Soundtrack soundtrack = new Soundtrack(Optional.of(folder.resolve("music")), Clock.systemUTC());
        assertTrue(soundtrack.configured());
        Soundtrack.Tracks tracks = found(soundtrack);
        assertTrue(tracks.complete());
        assertEquals(List.of("loose.m4a", "Artist/Album/01 - One.mp3", "Artist/Album/02 - Two.FLAC"), tracks.tracks(),
                "a folder's own first, then its folders'");
    }

    @Test
    @DisplayName("only a track inside the folder is served")
    void inside() throws IOException {
        Path track = file("music/Artist/01 - One.mp3");
        file("music/Artist/cover.jpg");
        file("elsewhere/outside.mp3");
        Soundtrack soundtrack = new Soundtrack(Optional.of(folder.resolve("music")), Clock.systemUTC());
        assertEquals(Optional.of(track.toAbsolutePath().normalize()), soundtrack.file("Artist/01 - One.mp3"));
        assertEquals(Optional.empty(), soundtrack.file("../elsewhere/outside.mp3"));
        assertEquals(Optional.empty(), soundtrack.file("Artist/../../elsewhere/outside.mp3"));
        assertEquals(Optional.empty(), soundtrack.file("Artist/cover.jpg"));
        assertEquals(Optional.empty(), soundtrack.file("Artist/missing.mp3"));
        assertEquals(Optional.empty(), soundtrack.file(""));
        assertEquals(Optional.empty(), soundtrack.file(null));
    }

    @Test
    @DisplayName("without a folder there is no music")
    void none() {
        Soundtrack soundtrack = new Soundtrack(Optional.empty(), Clock.systemUTC());
        assertFalse(soundtrack.configured());
        assertEquals(new Soundtrack.Tracks(List.of(), true), soundtrack.tracks());
        assertEquals(Optional.empty(), soundtrack.file("a.mp3"));
    }
}
