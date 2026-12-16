package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.config.TvSettings;
import mediacenter.json.Json;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.scrape.ScrapeLocations;
import mediacenter.scrape.ScrapedMetadata;
import mediacenter.scrape.ScrapedMetadataStore;

/** What scraping learned, kept in the state folder, as the library shows it. */
class ScrapedTitlesTest {

    @TempDir
    Path temp;

    private Path series;
    private TvServer server;
    private final HttpClient client = HttpClient.newHttpClient();
    private final byte[] poster = {9, 8, 7};

    @BeforeEach
    void start() throws Exception {
        Path library = temp.resolve("series");
        Path state = temp.resolve("state");
        series = Files.createDirectories(library.resolve("ordinatory.2010.dvdrip"));
        Files.write(series.resolve("Ordinatory.(01.serija).avi"), new byte[16]);
        Files.createDirectories(library.resolve("Unknown"));
        Files.createDirectories(series.resolve("ordinatory 2"));
        Path secondSeason = Files.createDirectories(series.resolve("Sezon 2"));
        Files.write(secondSeason.resolve("Ordinatory.(01.serija).avi"), new byte[16]);
        Files.write(series.resolve("Ordinatory.s01e02.avi"), new byte[16]);
        // Two seasons TMDB told an earlier run about, kept in the state folder.
        Path episodes = Files.createDirectories(state.resolve(TitleScraping.FOLDER_NAME)
                .resolve(TitleScraping.EPISODES_FOLDER));
        Files.writeString(episodes.resolve("42-s1.json"), """
                {"episodes": [{"episode": 1, "name": "First Day", "overview": "Bykov meets his interns."}]}
                """);
        Files.writeString(episodes.resolve("42-s2.json"), """
                {"episodes": [{"episode": 1, "name": "Back Again"}]}
                """);

        // As the scraper leaves it: in the state folder, not beside the media.
        ScrapeLocations.InFolder locations = ScrapeLocations.inFolder(state.resolve(TitleScraping.FOLDER_NAME));
        ScrapedMetadataStore.series(locations).save(series, new ScrapedMetadata("TMDB", 42, "Ordinatory",
                Optional.of(2010), Optional.of("Young doctors and their mentor."), Optional.empty(),
                "ordinatory.2010.dvdrip", Instant.parse("2026-12-13T10:00:00Z"), Optional.of(1)));
        Files.write(locations.posterTarget(series, "jpg").orElseThrow(), poster);

        String config = """
                {
                  "mediaRoots": [{"name": "Series", "path": %s, "type": "tv"}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0}
                }
                """.formatted(quoted(library), quoted(state));
        server = new TvServer(TvSettings.fromJson(Json.parseObject(config), state));
        server.start();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    @DisplayName("an identified folder shows its title, year and story, and its poster from the state folder")
    void showsWhatWasLearned() throws Exception {
        JsonObject root = Json.parseObject(get("/api/ls?path=Series").body());
        List<JsonObject> rows = root.objectArray("entries");
        JsonObject known = rows.stream().filter(row -> row.string("name").orElseThrow().equals("ordinatory.2010.dvdrip"))
                .findFirst().orElseThrow();
        JsonObject unknown = rows.stream().filter(row -> row.string("name").orElseThrow().equals("Unknown"))
                .findFirst().orElseThrow();

        assertEquals("Ordinatory", known.string("title").orElseThrow());
        assertEquals(Optional.of(2010L), known.longValue("year"));
        assertEquals("Young doctors and their mentor.", known.string("overview").orElseThrow());
        assertEquals("Unknown", unknown.string("title").orElseThrow());
        assertTrue(unknown.get("year").isEmpty());

        HttpResponse<byte[]> art = getBytes(known.string("art").orElseThrow());
        assertEquals(200, art.statusCode());
        assertArrayEquals(poster, art.body());

        // An episode shows its tidied name; the name on disk stays alongside.
        JsonObject folder = Json.parseObject(get("/api/ls?path=Series/ordinatory.2010.dvdrip").body());
        JsonObject episode = folder.objectArray("entries").stream()
                .filter(row -> row.string("type").orElseThrow().equals("video")).findFirst().orElseThrow();
        JsonObject subfolder = folder.objectArray("entries").stream()
                .filter(row -> row.string("type").orElseThrow().equals("dir")).findFirst().orElseThrow();
        // A folder inside keeps its whole name, the parent's echo and all.
        assertEquals("ordinatory 2", subfolder.string("title").orElseThrow());
        // The series' story is the series' row's, not every episode's.
        assertTrue(folder.get("overview").isEmpty());
        assertEquals("Ordinatory.(01.serija).avi", episode.string("name").orElseThrow());
        // An episode TMDB knows shows its name and its own story…
        assertEquals("First Day", episode.string("title").orElseThrow());
        assertEquals(Optional.of(1L), episode.longValue("season"));
        assertEquals(Optional.of(1L), episode.longValue("episode"));
        assertEquals("Bykov meets his interns.", episode.string("overview").orElseThrow());
        // …one it does not reads "Episode 2", with where it stands beside it, never a code…
        JsonObject unknownEpisode = folder.objectArray("entries").stream()
                .filter(row -> row.string("name").orElseThrow().equals("Ordinatory.s01e02.avi")).findFirst().orElseThrow();
        assertEquals("Episode 2", unknownEpisode.string("title").orElseThrow());
        assertEquals(Optional.of(2L), unknownEpisode.longValue("episode"));
        // …and in a season folder, an episode named by its number alone is in that season.
        JsonObject inSeason = Json.parseObject(get("/api/ls?path=Series/ordinatory.2010.dvdrip/Sezon%202").body())
                .objectArray("entries").getFirst();
        assertEquals("Back Again", inSeason.string("title").orElseThrow());
        assertEquals(Optional.of(2L), inSeason.longValue("season"));

        // The media folder holds what it held: nothing was written there.
        try (Stream<Path> files = Files.list(series)) {
            assertEquals(List.of("Ordinatory.(01.serija).avi", "Ordinatory.s01e02.avi", "Sezon 2", "ordinatory 2"),
                    files.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    private HttpResponse<String> get(String pathAndQuery) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(pathAndQuery)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String pathAndQuery) throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(uri(pathAndQuery)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 503) {
                return response;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Still loading: " + pathAndQuery);
    }

    private URI uri(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + server.port() + pathAndQuery);
    }

    private static String quoted(Path path) {
        return "\"" + path.toString().replace("\\", "\\\\") + "\"";
    }
}
