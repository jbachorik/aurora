package mediacenter.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.media.TvReadiness.Verdict;

class TvReadinessTest {

    @TempDir
    Path temp;

    @Test
    @DisplayName("H.264 with AAC and the index in front is ready, and its duration is read")
    void aFaststartH264FileIsReady() throws IOException {
        Verdict verdict = TvReadiness.inspect(write("film.mp4", Mp4Samples.movie("avc1", "mp4a", 5400, true)));

        assertTrue(verdict.ready());
        assertEquals("", verdict.reason());
        assertEquals(Optional.of(Duration.ofSeconds(5400)), verdict.duration());
    }

    @Test
    void hevcIsReadyToo() throws IOException {
        assertTrue(TvReadiness.inspect(write("a.mp4", Mp4Samples.movie("hvc1", "mp4a", 60, true))).ready());
        assertTrue(TvReadiness.inspect(write("b.m4v", Mp4Samples.movie("hev1", "mp4a", 60, true))).ready());
    }

    @Test
    void aSilentFilmIsReady() throws IOException {
        assertTrue(TvReadiness.inspect(write("silent.mp4", Mp4Samples.movie("avc1", null, 60, true))).ready());
    }

    @Test
    @DisplayName("an index behind the media is not ready, but the duration is still known")
    void anIndexAtTheEndIsNotReady() throws IOException {
        Verdict verdict = TvReadiness.inspect(write("film.mp4", Mp4Samples.movie("avc1", "mp4a", 90, false)));

        assertFalse(verdict.ready());
        assertEquals("index at the end (not faststart)", verdict.reason());
        assertEquals(Optional.of(Duration.ofSeconds(90)), verdict.duration());
    }

    @Test
    @DisplayName("MPEG-4 audio is told apart by its descriptor: AAC is ready, MP3 is not")
    void mpeg4AudioIsReadFromItsDescriptor() throws IOException {
        assertTrue(TvReadiness.inspect(write("aac.mp4", Mp4Samples.movieWithMpeg4Audio(0x40, 60))).ready());
        assertTrue(TvReadiness.inspect(write("aac2.mp4", Mp4Samples.movieWithMpeg4Audio(0x67, 60))).ready());

        Verdict mp3 = TvReadiness.inspect(write("mp3.mp4", Mp4Samples.movieWithMpeg4Audio(0x6B, 60)));
        assertFalse(mp3.ready());
        assertEquals("audio is mp3", mp3.reason());
        assertEquals(Optional.of(Duration.ofSeconds(60)), mp3.duration());
    }

    @Test
    void codecsATelevisionMayNotKnowAreNotReady() throws IOException {
        Verdict video = TvReadiness.inspect(write("old.mp4", Mp4Samples.movie("mp4v", "mp4a", 60, true)));
        assertFalse(video.ready());
        assertEquals("video is mp4v", video.reason());

        Verdict audio = TvReadiness.inspect(write("surround.mp4", Mp4Samples.movie("avc1", "ac-3", 60, true)));
        assertFalse(audio.ready());
        assertEquals("audio is ac-3", audio.reason());
    }

    @Test
    @DisplayName("other containers are ruled out by name, without being parsed as MP4")
    void otherContainersAreNotReady() throws IOException {
        // The content is a perfectly good MP4: the name alone decides.
        Verdict verdict = TvReadiness.inspect(write("film.mkv", Mp4Samples.movie("avc1", "mp4a", 60, true)));

        assertFalse(verdict.ready());
        assertEquals("MKV container", verdict.reason());
        assertFalse(TvReadiness.isCandidate("film.avi"));
        assertTrue(TvReadiness.isCandidate("Film.MP4"));
    }

    @Test
    void garbageAndMissingFilesAreNotReady() throws IOException {
        assertFalse(TvReadiness.inspect(write("junk.mp4", "this is not a video".getBytes())).ready());
        assertFalse(TvReadiness.inspect(write("empty.mp4", new byte[0])).ready());
        assertFalse(TvReadiness.inspect(temp.resolve("missing.mp4")).ready());
    }

    private Path write(String name, byte[] content) throws IOException {
        Path file = temp.resolve(name);
        Files.write(file, content);
        return file;
    }
}
