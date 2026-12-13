package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MusicVideosTest {

    @TempDir
    Path folder;

    @Test
    @DisplayName("the video has the track's first sound and a small black picture, no longer than the sound")
    void command() {
        List<String> command = MusicVideos.command(Path.of("ffmpeg"), Path.of("song.mp3"), Path.of("out.mp4"));
        assertEquals("ffmpeg", command.getFirst());
        assertEquals("out.mp4", command.getLast());
        assertTrue(String.join(" ", command).contains("-map 0:v -map 1:a:0 -shortest"));
        assertTrue(String.join(" ", command).contains("-c:a aac"));
    }

    @Test
    @DisplayName("without ffmpeg nothing is made, and nothing is left behind")
    void withoutFfmpeg() throws IOException {
        Path track = folder.resolve("song.mp3");
        Files.writeString(track, "not really music");
        MusicVideos videos = new MusicVideos(folder.resolve("videos"), Optional::empty);
        assertEquals(Optional.empty(), videos.video(track));
        assertTrue(Files.notExists(folder.resolve("videos")) || Files.list(folder.resolve("videos")).findAny().isEmpty());
    }
}
