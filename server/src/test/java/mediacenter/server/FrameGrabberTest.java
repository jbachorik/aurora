package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FrameGrabberTest {

    @Test
    @DisplayName("stills come from around the middle, clear of intros and credits")
    void takesStillsFromTheMiddle() {
        assertEquals(List.of(0.4, 0.5, 0.6), FrameGrabber.positions(3));
        assertEquals(List.of(0.5), FrameGrabber.positions(1));
    }

    @Test
    @DisplayName("without ffmpeg, or a length to cut at, there are no stills")
    void needsFfmpegAndALength() {
        assertEquals(List.of(), new FrameGrabber(Optional::empty, video -> Optional.of(Duration.ofMinutes(90)))
                .frames(Path.of("film.mkv"), 3));
        assertEquals(List.of(), new FrameGrabber(() -> Optional.of(Path.of("ffmpeg")), video -> Optional.empty())
                .frames(Path.of("film.mkv"), 3));
    }
}
