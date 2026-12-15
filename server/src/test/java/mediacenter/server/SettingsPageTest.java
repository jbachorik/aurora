package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.config.DataDirectories;
import mediacenter.config.TvSettings;
import mediacenter.json.Json;
import mediacenter.json.JsonValue.JsonObject;

/** Looking at and changing the configuration from the settings page. */
class SettingsPageTest {

    @TempDir
    Path temp;

    private Path file;
    private Path state;
    private final AtomicInteger restarts = new AtomicInteger();
    private SettingsPage page;
    private TvServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        Path library = Files.createDirectories(temp.resolve("library"));
        state = temp.resolve("state");
        file = temp.resolve("tv.json");
        Files.writeString(file, """
                {
                  "mediaRoots": [{"name": "Video", "path": %s}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0},
                  "ingest": {"tmdbApiKey": "the-real-key"}
                }
                """.formatted(quoted(library), quoted(state)));
        TvSettings settings = TvSettings.read(file);
        // The default TvSettings.read itself falls back on.
        page = new SettingsPage(file, settings, DataDirectories.defaultDirectory(), restarts::incrementAndGet);
        server = new TvServer(settings, Optional.of(page));
        server.start();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    @DisplayName("every setting is shown, defaults too, but an API key only as a mask")
    void showsEverySettingButNoKeys() throws Exception {
        JsonObject body = Json.parseObject(get("/api/settings").body());
        JsonObject settings = (JsonObject) body.get("settings").orElseThrow();
        // The file keeps the key under "ingest", where keys lived first; it is
        // shown, masked, in the scraper section it has moved to.
        JsonObject scraper = (JsonObject) settings.get("scraper").orElseThrow();
        JsonObject conversion = (JsonObject) settings.get("conversion").orElseThrow();

        assertEquals(SettingsPage.SECRET_MASK, scraper.string("tmdbApiKey").orElseThrow());
        assertEquals("", scraper.string("tvdbApiKey").orElseThrow());
        assertEquals("", scraper.string("jevApiKey").orElseThrow());
        assertTrue(((JsonObject) settings.get("ingest").orElseThrow()).get("tmdbApiKey").isEmpty());
        assertTrue(conversion.get("downloadFfmpeg").isPresent());
        assertEquals(file.toString(), body.string("file").orElseThrow());
        assertFalse(get("/api/settings").body().contains("the-real-key"));
    }

    @Test
    @DisplayName("a saved change is written out, the old file kept, and the server told to restart")
    void savesAChange() throws Exception {
        JsonObject shown = (JsonObject) Json.parseObject(get("/api/settings").body()).get("settings").orElseThrow();
        String before = Files.readString(file);
        String changed = Json.write(shown).replace("\"enabled\": false", "\"enabled\": true");

        HttpResponse<String> response = post(changed, true, null);

        assertEquals(200, response.statusCode(), response.body());
        TvSettings saved = TvSettings.read(file);
        assertTrue(saved.conversion().enabled());
        // The mask sent back kept the key there was.
        assertEquals(Optional.of("the-real-key"), saved.ingest().scraper().tmdbApiKey());
        assertEquals(before, Files.readString(page.backup()));
        assertEquals(1, restarts.get());
    }

    @Test
    @DisplayName("the file keeps only what differs from the defaults")
    void writesOnlyWhatIsNotDefault() throws Exception {
        String changed = Json.write(page.shown()).replace("\"verifyDecode\": true", "\"verifyDecode\": false");

        page.save(Json.parseObject(changed));

        JsonObject written = Json.parseObject(Files.readString(file));
        // The key moved from "ingest" to "scraper" on the way.
        assertEquals(Set.of("mediaRoots", "stateDirectory", "server", "scraper", "conversion"),
                written.members().keySet());
        assertEquals(Set.of("bindAddress", "port"),
                ((JsonObject) written.get("server").orElseThrow()).members().keySet());
        assertEquals(Set.of("tmdbApiKey"),
                ((JsonObject) written.get("scraper").orElseThrow()).members().keySet());
        assertEquals(Optional.of("the-real-key"), TvSettings.read(file).scraping().services().tmdbApiKey());
        assertEquals(Set.of("verifyDecode"),
                ((JsonObject) written.get("conversion").orElseThrow()).members().keySet());
        assertFalse(TvSettings.read(file).conversion().verifyDecode());
    }

    @Test
    @DisplayName("a new key replaces the old one, and an emptied one is removed")
    void changesKeys() throws Exception {
        JsonObject shown = page.shown();
        page.save(Json.parseObject(Json.write(shown).replace(SettingsPage.SECRET_MASK, "new-key")));
        assertEquals(Optional.of("new-key"), TvSettings.read(file).ingest().scraper().tmdbApiKey());

        page.save(Json.parseObject(Json.write(shown).replace(SettingsPage.SECRET_MASK, "")));
        assertEquals(Optional.empty(), TvSettings.read(file).ingest().scraper().tmdbApiKey());
    }

    @Test
    @DisplayName("what would not be saved as asked is refused, and the file is left alone")
    void refusesWhatCannotBeSaved() throws Exception {
        String shown = Json.write(page.shown());
        String before = Files.readString(file);

        for (String wrong : new String[] {
                shown.replace("\"port\": 0", "\"port\": 70000"),
                shown.replace("\"port\": 0", "\"port\": 80.5"),
                shown.replaceFirst("\"confidenceThreshold\": [0-9.]+", "\"confidenceThreshold\": 2"),
                shown.replaceFirst("\"timeoutMinutes\": [0-9.]+", "\"timeoutMinutes\": -1"),
                shown.replaceFirst("\"path\": \"[^\"]*\"", "\"path\": \"\""),
        }) {
            HttpResponse<String> response = post(wrong, true, null);
            assertEquals(400, response.statusCode(), wrong);
            assertTrue(Json.parseObject(response.body()).string("error").isPresent());
        }
        assertEquals(before, Files.readString(file));
        assertFalse(Files.exists(page.backup()));
        assertEquals(0, restarts.get());
    }

    @Test
    @DisplayName("only the server's own page can change settings, not one from another site")
    void refusesOtherSitesPages() throws Exception {
        String shown = Json.write(page.shown());

        assertEquals(403, post(shown, false, null).statusCode());
        assertEquals(403, post(shown, true, "http://evil.example").statusCode());
        assertEquals(200, post(shown, true, "http://127.0.0.1:" + server.port()).statusCode());
    }

    @Test
    @DisplayName("a server started without a file it can change shows its settings but saves none")
    void withoutAFileNothingIsSaved() throws Exception {
        server.close();
        server = new TvServer(TvSettings.read(file));
        server.start();

        JsonObject body = Json.parseObject(get("/api/settings").body());
        assertEquals(Optional.of(false), body.get("editable").map(value -> value.toString().contains("true")));
        assertEquals(409, post(Json.write(page.shown()), true, null).statusCode());
    }

    @Test
    @DisplayName("the settings page itself is served")
    void servesThePage() throws Exception {
        assertEquals(200, get("/tv/settings").statusCode());
        assertTrue(get("/tv/settings").body().contains("settings.js"));
        assertEquals(200, get("/tv/settings.js").statusCode());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String body, boolean ownHeader, String origin) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri("/api/settings"))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (ownHeader) {
            request.header("X-Aurora-Settings", "1");
        }
        if (origin != null) {
            request.header("Origin", origin);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private static String quoted(Path path) {
        return "\"" + path.toString().replace("\\", "\\\\") + "\"";
    }
}
