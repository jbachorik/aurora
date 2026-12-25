package mediacenter.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Mp4CutTest {

    @TempDir
    Path temp;

    @Test
    @DisplayName("a film cut at 33 s begins at the keyframe at 30 s, with that moment's pictures and sound")
    void aCutBeginsAtTheKeyframeBefore() throws IOException {
        byte[] film = Mp4Film.ofSeconds(60);
        Mp4Cut cut = cut(film, 33, OptionalDouble.empty()).orElseThrow();

        assertEquals(30, cut.start(), 0.001);
        byte[] whole = whole(film, cut);
        assertEquals(cut.size(), whole.length);
        assertEquals(List.of(60, 62, 64), firstOfChunks(whole, 0).subList(0, 3));
        assertEquals(List.of(Mp4Film.SOUNDS + 30, Mp4Film.SOUNDS + 31), firstOfChunks(whole, 1).subList(0, 2));
        assertEquals(30, firstOfChunks(whole, 0).size());

        TvReadiness.Verdict verdict = TvReadiness.inspect(write(whole));
        assertTrue(verdict.duration().equals(Optional.of(Duration.ofSeconds(30))), verdict.toString());
    }

    @Test
    @DisplayName("a jump forward that would land behind where it set out goes to the next keyframe")
    void aJumpForwardGoesForward() throws IOException {
        byte[] film = Mp4Film.ofSeconds(60);

        assertEquals(35, cut(film, 33, OptionalDouble.of(32)).orElseThrow().start(), 0.001);
        assertEquals(30, cut(film, 33, OptionalDouble.of(24)).orElseThrow().start(), 0.001);
        assertEquals(55, cut(film, 59, OptionalDouble.of(57)).orElseThrow().start(), 0.001);
    }

    @Test
    @DisplayName("a cut can be cut again, and one at its own start is the same")
    void aCutIsAFilm() throws IOException {
        byte[] film = Mp4Film.ofSeconds(60);
        byte[] once = whole(film, cut(film, 20, OptionalDouble.empty()).orElseThrow());

        Mp4Cut again = cut(once, 16, OptionalDouble.empty()).orElseThrow();
        assertEquals(15, again.start(), 0.001);
        assertEquals(70, firstOfChunks(whole(once, again), 0).getFirst());
    }

    @Test
    void whatIsNotAFilmHasNoCut() throws IOException {
        assertTrue(cut(new byte[] {1, 2, 3}, 5, OptionalDouble.empty()).isEmpty());
        assertTrue(cut(Mp4Samples.movie("avc1", "mp4a", 60, true), 5, OptionalDouble.empty()).isEmpty());
        byte[] film = Mp4Film.ofSeconds(60);
        assertTrue(cut(java.util.Arrays.copyOf(film, film.length - 40), 5, OptionalDouble.empty()).isEmpty());
    }

    private Optional<Mp4Cut> cut(byte[] film, double seconds, OptionalDouble after) throws IOException {
        try (FileChannel channel = FileChannel.open(write(film))) {
            return Mp4Cut.at(channel, seconds, after);
        }
    }

    private Path write(byte[] film) throws IOException {
        return Files.write(temp.resolve("film.mp4"), film);
    }

    private static byte[] whole(byte[] film, Mp4Cut cut) {
        return ByteBuffer.allocate((int) cut.size()).put(cut.head()).put(film, (int) cut.from(), (int) cut.length())
                .array();
    }

    /** The number held by the first sample of each of a track's chunks, found by the offsets in the index. */
    private static List<Integer> firstOfChunks(byte[] film, int track) {
        String text = new String(film, StandardCharsets.ISO_8859_1);
        int at = text.indexOf("stco");
        for (int i = 0; i < track; i++) {
            at = text.indexOf("stco", at + 4);
        }
        ByteBuffer bytes = ByteBuffer.wrap(film);
        List<Integer> found = new ArrayList<>();
        for (int i = 0; i < bytes.getInt(at + 8); i++) {
            found.add(bytes.getInt(bytes.getInt(at + 12 + 4 * i)));
        }
        return found;
    }
}
