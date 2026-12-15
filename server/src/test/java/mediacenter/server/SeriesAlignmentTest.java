package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.server.EpisodeAlignment.Slot;
import mediacenter.server.EpisodeAlignment.Video;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SeriesAlignmentTest {

    @TempDir
    Path series;

    private void touch(String path) throws IOException {
        Path file = series.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "");
    }

    @Test
    @DisplayName("videos come in season order, by the season their folder names, not by the folder's name")
    void diskOrder() throws IOException {
        touch("10 Show.(10.sezon)/Show.02.mkv");
        touch("10 Show.(10.sezon)/Show.01.mkv");
        touch("02 Show.(2.sezon)/Show.01.mkv");
        touch("07.8.9 Show.s7-9/Show.s8/Show.01.mkv");
        touch("07.8.9 Show.s7-9/Show.s7/Show.01.mkv");
        touch("notes.txt");
        List<String> order = SeriesAlignment.videos(series).stream()
                .map(path -> series.relativize(path).toString().replace('\\', '/')).toList();
        assertEquals(List.of("02 Show.(2.sezon)/Show.01.mkv", "07.8.9 Show.s7-9/Show.s7/Show.01.mkv",
                "07.8.9 Show.s7-9/Show.s8/Show.01.mkv", "10 Show.(10.sezon)/Show.01.mkv",
                "10 Show.(10.sezon)/Show.02.mkv"), order);
        assertEquals(Optional.of(8), SeriesAlignment.folderSeason(series,
                series.resolve("07.8.9 Show.s7-9/Show.s8/Show.01.mkv")));
    }

    @Test
    @DisplayName("the judge is shown both lists numbered, and its pairs are read back")
    void question() throws JsonException {
        String prompt = SeriesAlignment.prompt(
                List.of(new Video("S10/Show.01.mkv", "Show.01.mkv", OptionalInt.empty())),
                List.of(new Slot(4, 21, "Пилот")));
        assertTrue(prompt.contains("0: S10/Show.01.mkv"), prompt);
        assertTrue(prompt.contains("0: S4E21 \"Пилот\""), prompt);
        assertTrue(prompt.contains("bare S07"), prompt);
        assertEquals(Map.of(0, 3, 2, 5),
                SeriesAlignment.pairs(Json.parseObject("{\"pairs\": [[0, 3], [1], [2, 5], [0, 9], \"x\"]}")));
    }
}
