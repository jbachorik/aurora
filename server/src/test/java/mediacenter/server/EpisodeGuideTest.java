package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.scrape.EpisodeDetails;

class EpisodeGuideTest {

    @TempDir
    Path temp;

    private final List<String> fetched = new ArrayList<>();

    private Optional<List<EpisodeDetails>> fetch(long series, int season) {
        fetched.add(series + "-s" + season);
        return Optional.of(List.of(new EpisodeDetails(season, 1, "Pilot", Optional.of("It begins.")),
                new EpisodeDetails(season, 2, "Second", Optional.empty())));
    }

    @Test
    @DisplayName("a season is fetched once, in the background, kept, and read back after a restart")
    void fetchesASeasonOnceAndKeepsIt() {
        List<Runnable> later = new ArrayList<>();
        Executor background = later::add;
        EpisodeGuide guide = new EpisodeGuide(temp, this::fetch, background);

        assertEquals(Optional.empty(), guide.episode(1668, 1, 1), "not at hand yet");
        assertEquals(Optional.empty(), guide.episode(1668, 1, 2));
        assertEquals(1, later.size(), "asked for once");
        later.forEach(Runnable::run);

        assertEquals(Optional.of(new EpisodeDetails(1, 1, "Pilot", Optional.of("It begins."))), guide.episode(1668, 1, 1));
        assertEquals(Optional.empty(), guide.episode(1668, 1, 9), "no such episode");
        assertTrue(Files.isRegularFile(temp.resolve("1668-s1.json")));

        EpisodeGuide restarted = new EpisodeGuide(temp, this::fetch, Runnable::run);
        assertEquals(Optional.of("Second"), restarted.episode(1668, 1, 2).map(EpisodeDetails::name));
        assertEquals(List.of("1668-s1"), fetched, "the kept season is not asked for again");
    }
}
