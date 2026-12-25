package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.config.TvSettings;
import mediacenter.convert.FakeFfmpeg;
import mediacenter.history.HistoryStore;
import mediacenter.history.PlaybackHistory;
import mediacenter.history.ResumePoint;
import mediacenter.history.WatchedStore;
import mediacenter.history.WatchedVideos;
import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNull;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.media.Mp4Film;
import mediacenter.media.Mp4Samples;

/** The server end to end, over real HTTP, against a library in a temporary folder. */
class TvServerTest {

    @TempDir
    Path temp;

    private Path library;
    private Path state;
    private TvServer server;
    private final HttpClient client = HttpClient.newHttpClient();
    private byte[] episode;

    @BeforeEach
    void start() throws IOException, JsonException {
        library = temp.resolve("library");
        state = temp.resolve("state");
        Path season = library.resolve("Series").resolve("The Lamplighters").resolve("Season 01");
        Files.createDirectories(season);
        Files.createDirectories(library.resolve("Movies"));
        Files.createDirectories(library.resolve("_originals"));
        Files.createDirectories(library.resolve("_inbox"));
        Files.createDirectories(library.resolve("@eaDir"));
        Files.createDirectories(library.resolve("#recycle"));
        Files.write(library.resolve("_originals").resolve("secret.mp4"), new byte[8]);

        episode = Mp4Samples.movie("avc1", "mp4a", 1320, true);
        Files.write(season.resolve("The.Lamplighters.S01E01.mp4"), episode);
        Files.write(season.resolve("The.Lamplighters.S01E01.vtt"), "WEBVTT\n".getBytes(StandardCharsets.UTF_8));
        Files.write(season.resolve("The.Lamplighters.S01E02.mkv"), new byte[64]);
        Files.write(season.resolve("The.Lamplighters.S01E03.mp4"), Mp4Samples.movie("avc1", "mp4a", 1300, false));
        Files.write(season.resolve("poster.jpg"), new byte[] {1, 2, 3, 4});

        String config = """
                {
                  "mediaRoots": [{"name": "Video", "path": %s}],
                  "hiddenFolderNames": ["@eaDir", "#recycle"],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0}
                }
                """.formatted(quoted(library), quoted(state));
        TvSettings settings = TvSettings.fromJson(Json.parseObject(config), state);
        server = new TvServer(settings);
        server.start();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    // -- converting on demand -------------------------------------------------------

    @Test
    @DisplayName("converting is refused while it is switched off")
    void convertingIsOffUnlessSwitchedOn() throws Exception {
        HttpResponse<byte[]> response = post("/api/convert",
                "{\"path\":\"Video/Series/The Lamplighters/Season 01/The.Lamplighters.S01E02.mkv\"}");

        assertEquals(403, response.statusCode());
        JsonObject entry = listWhenChecked("Video/Series/The Lamplighters/Season 01").objectArray("entries").get(1);
        assertFalse(entry.booleanValue("convertible", true));
    }

    @Test
    @DisplayName("a video converts on request, streams while it does, and its MP4 takes its place")
    void convertsOnRequestAndStreamsMeanwhile() throws Exception {
        server.close();
        FakeFfmpeg ffmpeg = new FakeFfmpeg();
        ffmpeg.outputBytes = episode;
        ffmpeg.holdLive = new CountDownLatch(1);
        String config = """
                {
                  "mediaRoots": [{"name": "Video", "path": %s}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0},
                  "conversion": {"enabled": true, "ffmpegPath": "ffmpeg.exe", "workDirectory": %s,
                                 "minimumFreeSpaceGb": 0, "excludedFolders": ["Movies"]}
                }
                """.formatted(quoted(library), quoted(state), quoted(temp.resolve("work")));
        TvSettings settings = TvSettings.fromJson(Json.parseObject(config), state);
        server = new TvServer(settings,
                new Listings(settings::isHidden, Duration.ofSeconds(4), Duration.ofSeconds(60)),
                new MediaFacts(state.resolve("tv-media-facts.json")),
                replaced -> new Conversions(settings.conversion(), state.resolve(TvServer.CONVERSION_JOURNAL),
                        ffmpeg, replaced));
        server.start();
        String folder = "Video/Series/The Lamplighters/Season 01";
        String mkv = folder + "/The.Lamplighters.S01E02.mkv";

        JsonObject unready = listWhenChecked(folder).objectArray("entries").get(1);
        assertTrue(unready.booleanValue("convertible", false));

        HttpResponse<byte[]> started = post("/api/convert", "{\"path\":\"" + mkv + "\"}");
        assertEquals(200, started.statusCode());
        JsonObject streaming = conversion(mkv, status -> status.get("stream").orElseThrow() instanceof JsonString);
        assertEquals("converting", streaming.string("state").orElseThrow());
        String stream = streaming.string("stream").orElseThrow();
        HttpResponse<byte[]> playlist = get(stream);
        assertEquals(200, playlist.statusCode());
        assertEquals("application/vnd.apple.mpegurl", playlist.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(new String(playlist.body(), StandardCharsets.UTF_8).contains("seg00000.m4s"));
        assertEquals(200, get(stream.replace("index.m3u8", "seg00000.m4s")).statusCode());
        assertEquals(404, get(stream.replace("index.m3u8", "..%2Fsecret")).statusCode());
        // Watching the stream counts for the video itself.
        progress(mkv, 300, 1320);

        ffmpeg.holdLive.countDown();
        JsonObject done = conversion(mkv, status -> status.string("state").orElseThrow().equals("done"));

        String mp4 = folder + "/The.Lamplighters.S01E02.mp4";
        assertEquals(mp4, done.string("result").orElseThrow());
        assertEquals("/media?path=" + encode(mp4), done.string("media").orElseThrow());
        assertEquals(200, get(done.string("media").orElseThrow()).statusCode());
        List<String> names = names(listWhenChecked(folder));
        assertTrue(names.contains("The.Lamplighters.S01E02.mp4"), names.toString());
        assertFalse(names.contains("The.Lamplighters.S01E02.mkv"), names.toString());
        // A report that still names the old file lands on the new one.
        progress(mkv, 400, 1320);
        JsonObject converted = listWhenChecked(folder).objectArray("entries").stream()
                .filter(entry -> entry.string("name").orElseThrow().equals("The.Lamplighters.S01E02.mp4"))
                .findFirst().orElseThrow();
        assertEquals(Optional.of(true), converted.get("tvReady").map(value -> ((JsonBoolean) value).value()));
        assertEquals(400.0, resumeOf(converted).get("position").map(value -> ((JsonNumber) value).value())
                .orElseThrow());

        // Excluded folders are not converted.
        Files.write(library.resolve("Movies").resolve("Film.avi"), new byte[16]);
        assertEquals(403, post("/api/convert", "{\"path\":\"Video/Movies/Film.avi\"}").statusCode());
    }

    @Test
    @DisplayName("a video in a stream-only folder plays converted and stays as it is")
    void streamOnlyFoldersAreWatchedNotReplaced() throws Exception {
        server.close();
        FakeFfmpeg ffmpeg = new FakeFfmpeg();
        ffmpeg.outputBytes = episode;
        Path camera = Files.createDirectories(library.resolve("camera"));
        byte[] clip = {1, 2, 3, 4, 5, 6, 7, 8};
        Files.write(camera.resolve("clip.mkv"), clip);
        String config = """
                {
                  "mediaRoots": [{"name": "Video", "path": %s}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0},
                  "conversion": {"enabled": true, "ffmpegPath": "ffmpeg.exe", "workDirectory": %s,
                                 "minimumFreeSpaceGb": 0, "streamOnlyFolders": ["camera"]}
                }
                """.formatted(quoted(library), quoted(state), quoted(temp.resolve("work")));
        TvSettings settings = TvSettings.fromJson(Json.parseObject(config), state);
        server = new TvServer(settings,
                new Listings(settings::isHidden, Duration.ofSeconds(4), Duration.ofSeconds(60)),
                new MediaFacts(state.resolve("tv-media-facts.json")),
                replaced -> new Conversions(settings.conversion(), state.resolve(TvServer.CONVERSION_JOURNAL),
                        ffmpeg, replaced));
        server.start();

        JsonObject entry = listWhenChecked("Video/camera").objectArray("entries").getFirst();
        assertTrue(entry.booleanValue("convertible", false));
        assertFalse(entry.booleanValue("replaces", true));
        assertEquals(200, post("/api/convert", "{\"path\":\"Video/camera/clip.mkv\"}").statusCode());
        JsonObject done = conversion("Video/camera/clip.mkv", status -> status.string("state").orElseThrow().equals("done"));

        assertFalse(done.get("result").isPresent());
        String media = done.string("media").orElseThrow();
        assertTrue(media.startsWith("/live/") && media.endsWith("/output.mp4"), media);
        HttpResponse<byte[]> played = get(media, "Range", "bytes=0-9");
        assertEquals(206, played.statusCode());
        assertArrayEquals(Arrays.copyOf(episode, 10), played.body());
        assertArrayEquals(clip, Files.readAllBytes(camera.resolve("clip.mkv")));
        assertEquals(List.of("clip.mkv"), names(listWhenChecked("Video/camera")));

        JsonObject listed = status().objectArray("conversions").getFirst();
        assertEquals("clip.mkv", listed.string("name").orElseThrow());
        assertEquals("done", listed.string("state").orElseThrow());
    }

    @Test
    @DisplayName("a film in parts is one row; converting it makes one file of the parts, and without converting they play in turn")
    void aFilmInPartsIsOneFilm() throws Exception {
        server.close();
        Path films = library.resolve("Movies");
        Path folder = Files.createDirectories(films.resolve("Marigold"));
        Files.write(folder.resolve("Marigold.2011.cd1.mp4"), episode);
        Files.write(folder.resolve("Marigold.2011.cd2.mp4"), episode);
        FakeFfmpeg ffmpeg = new FakeFfmpeg();
        ffmpeg.outputBytes = episode;
        String config = """
                {
                  "mediaRoots": [{"name": "Films", "path": %s, "type": "movies"}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0},
                  "conversion": {"enabled": %s, "ffmpegPath": "ffmpeg.exe", "workDirectory": %s,
                                 "minimumFreeSpaceGb": 0}
                }
                """;
        TvSettings off = TvSettings.fromJson(Json.parseObject(config.formatted(quoted(films), quoted(state), "false",
                quoted(temp.resolve("work")))), state);
        server = new TvServer(off);
        server.start();

        List<JsonObject> rows = listWhenChecked("Films/Marigold").objectArray("entries");
        assertEquals(1, rows.size(), rows.toString());
        JsonObject film = rows.getFirst();
        assertEquals("Films/Marigold/Marigold.2011.cd1.mp4", film.string("path").orElseThrow());
        assertEquals(new JsonNumber(2), film.get("parts").orElseThrow());
        assertEquals(new JsonNumber(2640), film.get("duration").orElseThrow(), "as long as both");
        assertFalse(film.string("title").orElseThrow().contains("cd1"), film.toString());
        assertTrue(film.booleanValue("tvReady", false), "converting off: each part plays as it is");
        assertEquals(List.of("Films/Marigold/Marigold.2011.cd1.mp4", "Films/Marigold/Marigold.2011.cd2.mp4"),
                ((JsonArray) film.get("partPaths").orElseThrow()).elements().stream()
                        .map(path -> ((JsonString) path).value()).toList());

        server.close();
        TvSettings on = TvSettings.fromJson(Json.parseObject(config.formatted(quoted(films), quoted(state), "true",
                quoted(temp.resolve("work")))), state);
        server = new TvServer(on,
                new Listings(on::isHidden, Duration.ofSeconds(4), Duration.ofSeconds(60)),
                new MediaFacts(state.resolve("tv-media-facts.json")),
                replaced -> new Conversions(on.conversion(), state.resolve(TvServer.CONVERSION_JOURNAL),
                        ffmpeg, replaced));
        server.start();
        film = listWhenChecked("Films/Marigold").objectArray("entries").getFirst();
        assertFalse(film.booleanValue("tvReady", true), "played as one only once it is one file");
        assertEquals("in 2 parts", film.string("reason").orElseThrow());
        assertTrue(film.booleanValue("convertible", false));

        // Asking for either part converts the film.
        progress("Films/Marigold/Marigold.2011.cd1.mp4", 300, 1320);
        assertEquals(200, post("/api/convert", "{\"path\":\"Films/Marigold/Marigold.2011.cd2.mp4\"}").statusCode());
        JsonObject done = conversion("Films/Marigold/Marigold.2011.cd1.mp4",
                status -> status.string("state").orElseThrow().equals("done"));
        assertEquals("Films/Marigold/Marigold.2011.mp4", done.string("result").orElseThrow());
        assertEquals(List.of("Marigold.2011.mp4"), names(listWhenChecked("Films/Marigold")));
        JsonObject joined = listWhenChecked("Films/Marigold").objectArray("entries").getFirst();
        assertTrue(joined.get("parts").isEmpty());
        assertEquals(new JsonNumber(300), resumeOf(joined).get("position").orElseThrow(),
                "the first part's place is the film's");
    }

    private JsonObject conversion(String path, Predicate<JsonObject> until) throws Exception {
        for (int i = 0; i < 300; i++) {
            HttpResponse<byte[]> response = get("/api/convert?path=" + encode(path));
            if (response.statusCode() == 200) {
                JsonObject status = Json.parseObject(new String(response.body(), StandardCharsets.UTF_8));
                if (until.test(status)) {
                    return status;
                }
                assertFalse(status.string("state").orElseThrow().equals("failed"), status.toString());
            }
            Thread.sleep(20);
        }
        throw new AssertionError("the conversion never got there");
    }

    // -- the status ----------------------------------------------------------------------

    @Test
    @DisplayName("the status names each background job, says why one is off, and lists no conversion yet")
    void statusSaysWhatIsOffAndWhy() throws Exception {
        JsonObject status = status();

        List<JsonObject> jobs = status.objectArray("jobs");
        assertEquals(List.of("photos", "tempo", "albums", "tracks", "topics", "places"),
                jobs.stream().map(job -> job.string("id").orElseThrow()).toList());
        for (JsonObject job : jobs) {
            // Places run without a model too: photographs with a position name their folder's.
            if (job.string("id").orElseThrow().equals("places")) {
                assertFalse(job.string("state").orElseThrow().equals("off"), job.toString());
                continue;
            }
            assertEquals("off", job.string("state").orElseThrow());
            assertFalse(job.string("note").orElseThrow().isBlank(), job.toString());
        }
        assertTrue(status.objectArray("conversions").isEmpty());
    }

    private JsonObject status() throws Exception {
        HttpResponse<byte[]> response = get("/api/status");
        assertEquals(200, response.statusCode());
        return Json.parseObject(new String(response.body(), StandardCharsets.UTF_8));
    }

    // -- listing ---------------------------------------------------------------------

    @Test
    @DisplayName("the top level lists the root, even the only one; the root lists its folders without the hidden ones")
    void listsTheRootWithoutHiddenFolders() throws Exception {
        JsonObject top = list("");
        assertEquals(List.of("Video"), names(top));
        assertFalse(top.booleanValue("loading", true));
        assertEquals(JsonNull.INSTANCE, top.get("parent").orElseThrow());

        JsonObject root = list("Video");
        assertEquals(List.of("Movies", "Series"), names(root));
        assertEquals("", root.string("parent").orElseThrow());
        // The kind of root goes with every folder in it.
        assertEquals("general", root.string("rootType").orElseThrow());
        assertEquals("general", list("Video/Series").string("rootType").orElseThrow());
        assertTrue(top.string("rootType").isEmpty());
    }

    @Test
    @DisplayName("a near miss of the settings address leads there; other addresses offer the way back")
    void forgivesMistypedAddresses() throws Exception {
        for (String typed : List.of("/setting", "/settings/", "/Settings", "/SETTING/")) {
            HttpResponse<byte[]> response = get(typed, "User-Agent", SAMSUNG);
            assertEquals(302, response.statusCode(), typed);
            assertEquals(Optional.of("/tv/settings"), response.headers().firstValue("Location"), typed);
            HttpResponse<byte[]> browser = get(typed);
            assertEquals(302, browser.statusCode(), typed);
            assertEquals(Optional.of("/#/settings"), browser.headers().firstValue("Location"), typed);
        }

        HttpResponse<byte[]> missing = get("/nowhere");
        assertEquals(404, missing.statusCode());
        String page = new String(missing.body(), StandardCharsets.UTF_8);
        assertTrue(page.contains("href=\"/\""), page);
        assertTrue(page.contains("href=\"/settings\""), page);
    }

    /** What the Samsung television's browser calls itself. */
    private static final String SAMSUNG = "Mozilla/5.0 (SMART-TV; LINUX; Tizen 7.0) AppleWebKit/537.36"
            + " (KHTML, like Gecko) 94.0.4606.31/7.0 TV Safari/537.36";

    @Test
    @DisplayName("a television asking for the root is sent to its own page; any other browser gets the web app")
    void televisionsGetTheirOwnPage() throws Exception {
        HttpResponse<byte[]> television = get("/", "User-Agent", SAMSUNG);
        assertEquals(302, television.statusCode());
        assertEquals(Optional.of("/tv/"), television.headers().firstValue("Location"));

        HttpResponse<byte[]> browser = get("/");
        assertEquals(200, browser.statusCode());
        assertTrue(new String(browser.body(), StandardCharsets.UTF_8).contains("app/app.js"));

        HttpResponse<byte[]> page = get("/tv/", "User-Agent", SAMSUNG);
        assertEquals(200, page.statusCode());
        assertTrue(new String(page.body(), StandardCharsets.UTF_8).contains("app.js"));
        assertEquals(Optional.of("/tv/"), get("/tv").headers().firstValue("Location"));
        // Where the television's files were, for a page loaded before they moved.
        assertEquals(200, get("/app.js").statusCode());
        assertEquals(200, get("/tv/keepawake.mp4").statusCode());
    }

    @Test
    @DisplayName("subtitles are found under the video's name, with or without a language")
    void findsSubtitlesWithALanguageInTheName() {
        assertEquals(Optional.of("Film.vtt"),
                TvServer.subtitles("Film.mp4", Set.of("Film.vtt", "Film.en.vtt", "Film.mp4")));
        assertEquals(Optional.of("Film.cs.vtt"),
                TvServer.subtitles("Film.mp4", Set.of("Film.en.vtt", "Film.cs.vtt", "Film.mp4")));
        assertEquals(Optional.of("film.pt-BR.vtt"), TvServer.subtitles("Film.mp4", Set.of("film.pt-BR.vtt")));
        assertEquals(Optional.empty(), TvServer.subtitles("Film.mp4", Set.of("Film.Part2.vtt", "Film.en.srt")));
    }

    @Test
    @DisplayName("every subtitle beside a video is offered, the plain one first, each named by its language")
    void offersEverySubtitle() {
        assertEquals(List.of("Film.vtt", "Film.cs.vtt", "Film.en.vtt"), TvServer.allSubtitles("Film.mp4",
                Set.of("Film.en.vtt", "Film.vtt", "Film.cs.vtt", "Film.Part2.vtt", "Film.mp4")));
        assertEquals("Subtitles", TvServer.subtitleLabel("Film.mp4", "Film.vtt"));
        assertEquals("English", TvServer.subtitleLabel("Film.mp4", "Film.en.vtt"));
        assertEquals("Czech", TvServer.subtitleLabel("Film.mp4", "Film.cs.vtt"));
        assertEquals("Portuguese", TvServer.subtitleLabel("Film.mp4", "film.pt-BR.vtt"));
        assertEquals("xx", TvServer.subtitleLabel("Film.mp4", "Film.xx.vtt"));
    }

    @Test
    @DisplayName("a folder lists its videos with size, readiness, duration and subtitles")
    void listsAFolderOfEpisodes() throws Exception {
        JsonObject folder = listWhenChecked("Video/Series/The Lamplighters/Season 01");

        assertEquals("Season 01", folder.string("name").orElseThrow());
        assertEquals("Video/Series/The Lamplighters", folder.string("parent").orElseThrow());
        List<JsonObject> entries = folder.objectArray("entries");
        assertEquals(3, entries.size());

        JsonObject ready = entries.get(0);
        assertEquals("video", ready.string("type").orElseThrow());
        assertEquals("The.Lamplighters.S01E01.mp4", ready.string("name").orElseThrow());
        assertEquals("Video/Series/The Lamplighters/Season 01/The.Lamplighters.S01E01.mp4", ready.string("path").orElseThrow());
        assertEquals(episode.length, ready.longValue("size").orElseThrow());
        assertTrue(ready.booleanValue("tvReady", false));
        assertEquals(new JsonNumber(1320), ready.get("duration").orElseThrow());
        assertFalse(ready.booleanValue("watched", true));
        assertEquals(JsonNull.INSTANCE, ready.get("resume").orElseThrow());
        assertTrue(ready.string("subtitles").orElseThrow().endsWith("S01E01.vtt"));

        JsonObject matroska = entries.get(1);
        assertFalse(matroska.booleanValue("tvReady", true));
        assertEquals("MKV container", matroska.string("reason").orElseThrow());
        assertTrue(matroska.string("subtitles").isEmpty());

        JsonObject slowStart = entries.get(2);
        assertFalse(slowStart.booleanValue("tvReady", true));
        assertEquals("index at the end (not faststart)", slowStart.string("reason").orElseThrow());
    }

    @Test
    @DisplayName("hidden folders, paths out of the library and folders that do not exist are refused")
    void refusesWhatIsNotInTheLibrary() throws Exception {
        assertEquals(404, get("/api/ls?path=" + encode("_originals")).statusCode());
        assertEquals(404, get("/api/ls?path=" + encode("../state")).statusCode());
        assertEquals(404, get("/api/ls?path=" + encode("Video/Series/../../state")).statusCode());
        assertEquals(404, get("/api/ls?path=" + encode("C:\\Windows")).statusCode());
        assertEquals(404, get("/media?path=" + encode("_originals/secret.mp4")).statusCode());
        assertEquals(404, get("/media?path=" + encode("../state/watched.json")).statusCode());
        // Inside the library, but not a video: the server is not a file server.
        assertEquals(404, get("/media?path=" + encode("Video/Series/The Lamplighters/Season 01/poster.jpg")).statusCode());

        JsonObject missing = list("Video/Series/Nothing Here");
        assertTrue(missing.string("error").isPresent());
        assertTrue(missing.objectArray("entries").isEmpty());
    }

    // -- media -----------------------------------------------------------------------

    private static final String EPISODE = "/media?path=Video/Series/The+Lamplighters/Season+01/The.Lamplighters.S01E01.mp4";

    @Test
    void theWholeFileIsServedAndAdvertisesRanges() throws Exception {
        HttpResponse<byte[]> response = get(EPISODE);

        assertEquals(200, response.statusCode());
        assertEquals("bytes", response.headers().firstValue("Accept-Ranges").orElseThrow());
        assertEquals("video/mp4", response.headers().firstValue("Content-Type").orElseThrow());
        assertArrayEquals(episode, response.body());
    }

    @Test
    @DisplayName("a range is answered 206 with exactly those bytes")
    void aRangeIsServed() throws Exception {
        HttpResponse<byte[]> response = get(EPISODE, "Range", "bytes=10-49");

        assertEquals(206, response.statusCode());
        assertEquals("bytes 10-49/" + episode.length, response.headers().firstValue("Content-Range").orElseThrow());
        assertEquals("40", response.headers().firstValue("Content-Length").orElseThrow());
        assertArrayEquals(Arrays.copyOfRange(episode, 10, 50), response.body());
    }

    @Test
    @DisplayName("a television gets a video at each opening's own address, and keeps nothing of it")
    void aTelevisionKeepsNothingOfAVideo() throws Exception {
        HttpResponse<byte[]> opened = get(EPISODE + "&opening=1-2", "User-Agent", SAMSUNG, "Range", "bytes=0-");
        assertEquals(206, opened.statusCode());
        assertEquals("no-store", opened.headers().firstValue("Cache-Control").orElseThrow());
        assertArrayEquals(episode, opened.body());
        // Its player may ask under another name: known by where it asks from.
        assertEquals("no-store", get(EPISODE, "User-Agent", "player").headers().firstValue("Cache-Control").orElseThrow());
    }

    @Test
    @DisplayName("a video is sent from a moment on as a file that begins there")
    void aVideoIsSentFromAMoment() throws Exception {
        Path season = library.resolve("Series").resolve("The Lamplighters").resolve("Season 01");
        byte[] film = Mp4Film.ofSeconds(60);
        Files.write(season.resolve("Jump.mp4"), film);
        String media = EPISODE.replace("The.Lamplighters.S01E01.mp4", "Jump.mp4");

        assertEquals("30", number(get(media.replace("/media", "/api/start") + "&at=33")));
        assertEquals("35", number(get(media.replace("/media", "/api/start") + "&at=33&after=32")));
        assertEquals("null", number(get(EPISODE.replace("/media", "/api/start") + "&at=33")));

        HttpResponse<byte[]> cut = get(media + "&from=30", "User-Agent", SAMSUNG, "Range", "bytes=0-");
        assertEquals(206, cut.statusCode());
        assertTrue(cut.body().length < film.length);
        // The second half's media, to the last byte.
        assertArrayEquals(Arrays.copyOfRange(film, film.length - 30 * 12, film.length),
                Arrays.copyOfRange(cut.body(), cut.body().length - 30 * 12, cut.body().length));
        // Any part of it is the same bytes, over the seam between the new index and the media too.
        int seam = cut.body().length - 30 * 12;
        assertArrayEquals(Arrays.copyOfRange(cut.body(), seam - 10, seam + 11),
                get(media + "&from=30", "Range", "bytes=" + (seam - 10) + "-" + (seam + 10)).body());
        assertArrayEquals(Arrays.copyOfRange(cut.body(), seam + 5, seam + 9),
                get(media + "&from=30", "Range", "bytes=" + (seam + 5) + "-" + (seam + 8)).body());
        assertEquals(404, get(EPISODE + "&from=30").statusCode());
    }

    private static String number(HttpResponse<byte[]> answer) {
        return new String(answer.body(), StandardCharsets.UTF_8).replaceAll("(?s).*\"start\": *([^\\s}]+).*", "$1");
    }

    @Test
    void openAndSuffixRangesAreServed() throws Exception {
        HttpResponse<byte[]> open = get(EPISODE, "Range", "bytes=100-");
        assertEquals(206, open.statusCode());
        assertArrayEquals(Arrays.copyOfRange(episode, 100, episode.length), open.body());

        HttpResponse<byte[]> suffix = get(EPISODE, "Range", "bytes=-16");
        assertEquals(206, suffix.statusCode());
        assertArrayEquals(Arrays.copyOfRange(episode, episode.length - 16, episode.length), suffix.body());
    }

    @Test
    void aRangePastTheEndIsRefused() throws Exception {
        HttpResponse<byte[]> response = get(EPISODE, "Range", "bytes=" + episode.length + "-");

        assertEquals(416, response.statusCode());
        assertEquals("bytes */" + episode.length, response.headers().firstValue("Content-Range").orElseThrow());
    }

    @Test
    void headSaysHowLongWithoutSendingAnything() throws Exception {
        HttpResponse<byte[]> response = client.send(
                HttpRequest.newBuilder(uri(EPISODE)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, response.statusCode());
        assertEquals(Integer.toString(episode.length), response.headers().firstValue("Content-Length").orElseThrow());
        assertEquals(0, response.body().length);
    }

    @Test
    void subtitlesAreServedAsWebVtt() throws Exception {
        HttpResponse<byte[]> response =
                get("/media?path=" + encode("Video/Series/The Lamplighters/Season 01/The.Lamplighters.S01E01.vtt"));

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/vtt"));
    }

    // -- artwork ---------------------------------------------------------------------

    @Test
    @DisplayName("a folder's poster is its artwork, and its videos borrow it")
    void artworkComesFromTheFolder() throws Exception {
        HttpResponse<byte[]> folder = get("/art?path=" + encode("Video/Series/The Lamplighters/Season 01"));
        assertEquals(200, folder.statusCode());
        assertEquals("image/jpeg", folder.headers().firstValue("Content-Type").orElseThrow());
        assertArrayEquals(new byte[] {1, 2, 3, 4}, folder.body());

        HttpResponse<byte[]> video =
                get("/art?path=" + encode("Video/Series/The Lamplighters/Season 01/The.Lamplighters.S01E01.mp4"));
        assertEquals(200, video.statusCode());
        assertArrayEquals(new byte[] {1, 2, 3, 4}, video.body());

        assertEquals(404, get("/art?path=" + encode("Video/Movies")).statusCode());
        assertEquals(404, get("/art?path=" + encode("_originals")).statusCode());
    }

    @Test
    @DisplayName("a folder with no picture of its own borrows the first one inside it, two folders down")
    void aFolderBorrowsAPictureFromInside() throws Exception {
        Path heat = library.resolve("Movies").resolve("Action").resolve("Heat (1995)");
        Files.createDirectories(heat);
        Files.write(heat.resolve("poster.jpg"), new byte[] {7, 7, 7});
        Files.createDirectories(library.resolve("Movies").resolve("Action").resolve("Empty"));

        HttpResponse<byte[]> genre = artWhenRead("Video/Movies/Action");
        assertEquals(200, genre.statusCode());
        assertArrayEquals(new byte[] {7, 7, 7}, genre.body());
        HttpResponse<byte[]> movies = artWhenRead("Video/Movies");
        assertEquals(200, movies.statusCode(), "the root's genres' films are two folders down");
        assertArrayEquals(new byte[] {7, 7, 7}, movies.body());
        assertEquals(404, artWhenRead("Video/Movies/Action/Empty").statusCode());
    }

    @Test
    @DisplayName("a season with no picture, and its episodes, show the series' poster")
    void aSeasonShowsItsSeriesPoster() throws Exception {
        Path series = library.resolve("Series").resolve("The Lamplighters");
        Files.write(series.resolve("poster.jpg"), new byte[] {5, 5});
        Path seasonTwo = series.resolve("Season 02");
        Files.createDirectories(seasonTwo);
        Files.write(seasonTwo.resolve("The.Lamplighters.S02E01.mp4"), episode);

        HttpResponse<byte[]> season = artWhenRead("Video/Series/The Lamplighters/Season 02");
        assertEquals(200, season.statusCode());
        assertArrayEquals(new byte[] {5, 5}, season.body());
        HttpResponse<byte[]> video = artWhenRead("Video/Series/The Lamplighters/Season 02/The.Lamplighters.S02E01.mp4");
        assertEquals(200, video.statusCode());
        assertArrayEquals(new byte[] {5, 5}, video.body());
        assertArrayEquals(new byte[] {1, 2, 3, 4}, artWhenRead("Video/Series/The Lamplighters/Season 01").body(),
                "a season's own poster still wins");
    }

    @Test
    @DisplayName("an album of photographs shows its first photograph")
    void anAlbumShowsItsFirstPhotograph() throws Exception {
        server.close();
        Path photos = temp.resolve("photos");
        Path trip = photos.resolve("2023").resolve("Trip");
        Files.createDirectories(trip);
        Files.write(trip.resolve("a.jpg"), new byte[] {1});
        Files.write(trip.resolve("b.jpg"), new byte[] {2});
        String config = """
                {
                  "mediaRoots": [{"name": "Photos", "path": %s, "type": "photos"}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0},
                  "photos": {"describe": false, "places": false, "labelAll": false, "turnByModel": false}
                }
                """.formatted(quoted(photos), quoted(state));
        server = new TvServer(TvSettings.fromJson(Json.parseObject(config), state));
        server.start();

        HttpResponse<byte[]> album = artWhenRead("Photos/2023/Trip");
        assertEquals(302, album.statusCode());
        assertTrue(album.headers().firstValue("Location").orElseThrow()
                .startsWith("/photo?path=" + encode("Photos/2023/Trip/a.jpg")));
        assertEquals(302, artWhenRead("Photos/2023").statusCode(), "a year's folder shows its first album's");
    }

    // -- progress --------------------------------------------------------------------

    private static final String EPISODE_PATH = "Video/Series/The Lamplighters/Season 01/The.Lamplighters.S01E01.mp4";

    @Test
    @DisplayName("a reported position comes back as the resume point, and survives a restart")
    void resumeRoundTrips() throws Exception {
        JsonObject answer = progress(EPISODE_PATH, 600.5, 1320);
        assertTrue(answer.booleanValue("ok", false));
        assertFalse(answer.booleanValue("watched", true));

        JsonObject resume = resumeOf(firstEntry());
        assertEquals(new JsonNumber(600.5), resume.get("position").orElseThrow());
        assertEquals(new JsonNumber(1320), resume.get("duration").orElseThrow());
        assertFalse(firstEntry().booleanValue("watched", true));

        // What the JavaFX application would read from the same directory.
        Path file = library.resolve("Series").resolve("The Lamplighters").resolve("Season 01")
                .resolve("The.Lamplighters.S01E01.mp4");
        PlaybackHistory history = new HistoryStore(state).load();
        assertEquals(Optional.of(ResumePoint.ofSeconds(600.5, 1320)), history.resume(file));
        assertEquals("The Lamplighters S01E01", history.entries().getFirst().displayTitle());
    }

    @Test
    @DisplayName("ninety percent marks the video watched in the application's own watched.json")
    void nearlyFinishedIsWatched() throws Exception {
        progress(EPISODE_PATH, 600, 1320);
        JsonObject answer = progress(EPISODE_PATH, 1200, 1320);
        assertTrue(answer.booleanValue("watched", false));

        JsonObject entry = firstEntry();
        assertTrue(entry.booleanValue("watched", false));
        assertEquals(JsonNull.INSTANCE, entry.get("resume").orElseThrow());

        Path file = library.resolve("Series").resolve("The Lamplighters").resolve("Season 01")
                .resolve("The.Lamplighters.S01E01.mp4");
        WatchedVideos watched = new WatchedStore(state).load();
        assertTrue(watched.isWatched(file));
        assertEquals(List.of(file), watched.paths());
    }

    @Test
    @DisplayName("a mark the application made while the server was running is seen, and kept")
    void marksMadeByTheApplicationAreKept() throws Exception {
        Path season = library.resolve("Series").resolve("The Lamplighters").resolve("Season 01");
        // The application marks another episode watched behind the server's back.
        WatchedStore store = new WatchedStore(state);
        WatchedVideos byTheApplication = store.load();
        byTheApplication.mark(season.resolve("The.Lamplighters.S01E02.mkv"));
        assertTrue(store.save(byTheApplication));

        assertTrue(listWhenChecked("Video/Series/The Lamplighters/Season 01").objectArray("entries").get(1)
                .booleanValue("watched", false));

        progress(EPISODE_PATH, 1300, 1320);
        WatchedVideos after = store.load();
        assertTrue(after.isWatched(season.resolve("The.Lamplighters.S01E01.mp4")));
        assertTrue(after.isWatched(season.resolve("The.Lamplighters.S01E02.mkv")));
    }

    @Test
    void progressForSomethingThatIsNotAVideoIsRefused() throws Exception {
        assertEquals(404, post("/api/progress", "{\"path\":\"../x.mp4\",\"position\":1,\"duration\":2}").statusCode());
        assertEquals(404, post("/api/progress", "{\"path\":\"Video/Series\",\"position\":1,\"duration\":2}").statusCode());
        assertEquals(400, post("/api/progress", "{\"path\":\"" + EPISODE_PATH + "\",\"position\":-1,\"duration\":2}")
                .statusCode());
        assertEquals(400, post("/api/progress", "not json").statusCode());
        assertEquals(405, get("/api/progress").statusCode());
    }

    // -- the page --------------------------------------------------------------------

    @Test
    void thePageAndItsFilesAreServed() throws Exception {
        HttpResponse<byte[]> page = get("/");
        assertEquals(200, page.statusCode());
        assertTrue(page.headers().firstValue("Content-Type").orElseThrow().startsWith("text/html"));
        assertTrue(new String(page.body(), StandardCharsets.UTF_8).contains("app.js"));
        assertEquals(200, get("/app.js").statusCode());
        assertEquals(200, get("/style.css").statusCode());
        assertEquals(404, get("/nothing").statusCode());
    }

    // -- helpers ---------------------------------------------------------------------

    private JsonObject firstEntry() throws Exception {
        return listWhenChecked("Video/Series/The Lamplighters/Season 01").objectArray("entries").getFirst();
    }

    private static JsonObject resumeOf(JsonObject entry) {
        JsonValue resume = entry.get("resume").orElseThrow();
        assertTrue(resume instanceof JsonObject, "expected a resume point, got " + resume);
        return (JsonObject) resume;
    }

    @Test
    @DisplayName("a video is marked watched and not watched, and where it stopped can be forgotten")
    void marksAVideo() throws Exception {
        String season = "Video/Series/The Lamplighters/Season 01";
        progress(EPISODE_PATH, 600, 1320);

        assertEquals(200, mark("{\"path\": \"" + EPISODE_PATH + "\", \"forgetResume\": true}").statusCode());
        assertEquals(JsonNull.INSTANCE, entry(list(season), "The.Lamplighters.S01E01.mp4").get("resume").orElseThrow());

        progress(EPISODE_PATH, 600, 1320);
        assertEquals(200, mark("{\"path\": \"" + EPISODE_PATH + "\", \"watched\": true}").statusCode());
        JsonObject watched = entry(list(season), "The.Lamplighters.S01E01.mp4");
        assertEquals(new JsonBoolean(true), watched.get("watched").orElseThrow());
        // Marked watched as finishing it would: the next viewing starts over.
        assertEquals(JsonNull.INSTANCE, watched.get("resume").orElseThrow());

        assertEquals(200, mark("{\"path\": \"" + EPISODE_PATH + "\", \"watched\": false}").statusCode());
        assertEquals(new JsonBoolean(false),
                entry(list(season), "The.Lamplighters.S01E01.mp4").get("watched").orElseThrow());
    }

    @Test
    @DisplayName("everything inside a folder is marked at once, hidden folders left alone")
    void marksAFolder() throws Exception {
        Path season = library.resolve("Series").resolve("The Lamplighters").resolve("Season 01");
        Files.createDirectories(season.resolve("_extras"));
        Files.write(season.resolve("_extras").resolve("blooper.mp4"), new byte[8]);

        HttpResponse<byte[]> answer = mark("{\"path\": \"Video/Series/The Lamplighters\", \"watched\": true}");

        assertEquals(200, answer.statusCode());
        assertEquals(new JsonNumber(3), Json.parseObject(new String(answer.body(), StandardCharsets.UTF_8))
                .get("changed").orElseThrow());
        JsonObject folder = list("Video/Series/The Lamplighters/Season 01");
        for (String name : List.of("The.Lamplighters.S01E01.mp4", "The.Lamplighters.S01E02.mkv", "The.Lamplighters.S01E03.mp4")) {
            assertEquals(new JsonBoolean(true), entry(folder, name).get("watched").orElseThrow(), name);
        }

        assertEquals(200, mark("{\"path\": \"Video/Series\", \"watched\": false}").statusCode());
        assertEquals(new JsonBoolean(false), entry(list("Video/Series/The Lamplighters/Season 01"), "The.Lamplighters.S01E03.mp4")
                .get("watched").orElseThrow());
    }

    @Test
    @DisplayName("a series goes on where it stopped, from its own folder and the top of its root, until it is started over")
    void continuesASeries() throws Exception {
        server.close();
        String config = """
                {
                  "mediaRoots": [{"name": "Shows", "path": %s, "type": "tv"}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0}
                }
                """.formatted(quoted(library.resolve("Series")), quoted(state));
        server = new TvServer(TvSettings.fromJson(Json.parseObject(config), state));
        server.start();
        String series = "Shows/The Lamplighters";
        String first = series + "/Season 01/The.Lamplighters.S01E01.mp4";

        assertTrue(list(series).get("continue").isEmpty(), "nothing seen is nothing to continue");
        assertEquals(List.of(), continuesAtTheTop());

        progress(first, 600, 1320);
        JsonObject left = member(list(series), "continue");
        assertEquals(new JsonString(series), left.get("series").orElseThrow());
        assertEquals(new JsonString("The.Lamplighters.S01E01.mp4"), member(left, "next").get("name").orElseThrow());
        assertEquals(new JsonNumber(600), resumeOf(member(left, "next")).get("position").orElseThrow());
        assertEquals(nextOf(left), nextOf(member(list(series + "/Season 01"), "continue")));
        List<JsonObject> top = continuesAtTheTop();
        assertEquals(1, top.size());
        assertEquals(left.get("series"), top.getFirst().get("series"));
        assertEquals(nextOf(left), nextOf(top.getFirst()));

        progress(first, 1300, 1320);
        assertEquals(new JsonString("The.Lamplighters.S01E02.mkv"),
                member(member(list(series), "continue"), "next").get("name").orElseThrow());

        progress(first, 600, 1320);
        assertEquals(200, mark("{\"path\": \"" + series + "\", \"watched\": false}").statusCode());
        assertTrue(list(series).get("continue").isEmpty(), "started over, there is nothing to continue");
        assertEquals(List.of(), continuesAtTheTop());
        assertEquals(JsonNull.INSTANCE, entry(list(series + "/Season 01"), "The.Lamplighters.S01E01.mp4")
                .get("resume").orElseThrow());
    }

    @Test
    @DisplayName("Continue watching gathers series and films, the last seen first; one taken out comes back once played")
    void continueWatchingGathersSeriesAndFilms() throws Exception {
        server.close();
        Path films = library.resolve("Movies");
        Path heat = films.resolve("Heat (1995)");
        Files.createDirectories(heat);
        Files.write(heat.resolve("Heat.1995.mp4"), episode);
        Files.write(films.resolve("Coco.2017.mp4"), episode);
        Files.write(films.resolve("Up.2009.mp4"), episode);
        String config = """
                {
                  "mediaRoots": [{"name": "Shows", "path": %s, "type": "tv"},
                                 {"name": "Films", "path": %s, "type": "movies"}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0}
                }
                """.formatted(quoted(library.resolve("Series")), quoted(films), quoted(state));
        server = new TvServer(TvSettings.fromJson(Json.parseObject(config), state));
        server.start();
        String episodePath = "Shows/The Lamplighters/Season 01/The.Lamplighters.S01E01.mp4";
        listWhenChecked("Films/Heat (1995)");
        listWhenChecked("Films");
        assertEquals(List.of(), continueWatching());

        progress("Films/Heat (1995)/Heat.1995.mp4", 600, 1320);
        progress("Films/Coco.2017.mp4", 10, 1320);
        progress("Films/Up.2009.mp4", 1310, 1320);
        Thread.sleep(5);
        progress(episodePath, 300, 1320);

        List<JsonObject> rows = continueWatching();
        assertEquals(List.of(episodePath, "Films/Heat (1995)/Heat.1995.mp4"),
                rows.stream().map(TvServerTest::nextOf).map(path -> ((JsonString) path).value()).toList(),
                "a look of seconds and a film finished are not offered");
        assertEquals(new JsonString("Shows/The Lamplighters"), rows.getFirst().get("series").orElseThrow());
        assertTrue(rows.get(1).get("series").isEmpty(), "a film has no series to go on through");
        assertEquals(new JsonNumber(600), resumeOf(member(rows.get(1), "next")).get("position").orElseThrow());
        assertEquals(404, post("/api/continue", "{}").statusCode());

        // Taken out, each stays out, after a restart too, until something of it is played again.
        assertEquals(200, post("/api/continue", "{\"path\": \"Shows/The Lamplighters\"}").statusCode());
        assertEquals(200, post("/api/continue", "{\"path\": \"Films/Heat (1995)/Heat.1995.mp4\"}").statusCode());
        assertEquals(List.of(), continueWatching());
        assertEquals(List.of(), continuesAtTheTop());
        assertTrue(list("Shows/The Lamplighters").get("continue").isEmpty(), "out of its own folder too");
        assertTrue(list("Shows/The Lamplighters/Season 01").get("continue").isEmpty(), "and of its seasons'");
        server.close();
        server = new TvServer(TvSettings.fromJson(Json.parseObject(config), state));
        server.start();
        assertEquals(List.of(), continueWatching());
        assertEquals(new JsonNumber(600), resumeOf(entry(listWhenChecked("Films/Heat (1995)"), "Heat.1995.mp4"))
                .get("position").orElseThrow(), "where it stopped is kept");
        Thread.sleep(5);
        progress(episodePath, 400, 1320);
        assertEquals(List.of(new JsonString(episodePath)),
                continueWatching().stream().map(TvServerTest::nextOf).toList());
        assertEquals(new JsonString(episodePath), nextOf(member(list("Shows/The Lamplighters"), "continue")));
        Thread.sleep(5);
        progress("Films/Heat (1995)/Heat.1995.mp4", 700, 1320);
        assertEquals(List.of(new JsonString("Films/Heat (1995)/Heat.1995.mp4"), new JsonString(episodePath)),
                continueWatching().stream().map(TvServerTest::nextOf).toList(), "watched again, the film is back first");
    }

    /** Continue watching, once every folder it needs is read. */
    private List<JsonObject> continueWatching() throws Exception {
        JsonObject answer = Json.parseObject(new String(get("/api/continue").body(), StandardCharsets.UTF_8));
        for (int i = 0; i < 200 && answer.booleanValue("pending", false); i++) {
            Thread.sleep(20);
            answer = Json.parseObject(new String(get("/api/continue").body(), StandardCharsets.UTF_8));
        }
        assertFalse(answer.booleanValue("pending", false), "the folders were never read");
        return answer.objectArray("entries");
    }

    @Test
    @DisplayName("a series inside a folder of series is continued as itself, and a pack named like a season is one")
    void continuesASeriesInsideAFolderOfSeries() throws Exception {
        server.close();
        Path cartoons = library.resolve("Series").resolve("Cartoons");
        Path toons = cartoons.resolve("Toons");
        for (String season : List.of("Season 01", "Season 02")) {
            Files.createDirectories(toons.resolve(season));
        }
        Files.write(toons.resolve("Season 01").resolve("Toons.S01E01.mp4"), episode);
        Files.write(toons.resolve("Season 02").resolve("Toons.S02E01.mp4"), episode);
        Files.write(toons.resolve("Season 02").resolve("Toons.S02E02.mp4"), episode);
        Path pack = cartoons.resolve("Wolf.S01-16.Pack");
        Files.createDirectories(pack);
        Files.write(pack.resolve("Wolf.S01.mp4"), episode);
        Files.write(pack.resolve("Wolf.S02.mp4"), episode);
        String config = """
                {
                  "mediaRoots": [{"name": "Shows", "path": %s, "type": "tv"}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0}
                }
                """.formatted(quoted(library.resolve("Series")), quoted(state));
        server = new TvServer(TvSettings.fromJson(Json.parseObject(config), state));
        server.start();

        progress("Shows/Cartoons/Wolf.S01-16.Pack/Wolf.S01.mp4", 600, 1320);
        Thread.sleep(5);
        progress("Shows/Cartoons/Toons/Season 02/Toons.S02E01.mp4", 1300, 1320);

        List<JsonObject> top = continuesAtTheTop();
        assertEquals(List.of(new JsonString("Shows/Cartoons/Toons"), new JsonString("Shows/Cartoons/Wolf.S01-16.Pack")),
                top.stream().map(row -> row.get("series").orElseThrow()).toList());
        assertEquals(new JsonString("Toons"), top.getFirst().get("title").orElseThrow());
        assertEquals(new JsonString("Toons.S02E02.mp4"), member(top.getFirst(), "next").get("name").orElseThrow());
        assertEquals(nextOf(top.getFirst()), nextOf(member(list("Shows/Cartoons/Toons/Season 01"), "continue")));
        assertEquals(nextOf(top.get(1)), nextOf(member(list("Shows/Cartoons/Wolf.S01-16.Pack"), "continue")));
        assertTrue(list("Shows/Cartoons").get("continue").isEmpty(), "a folder of series is not a series");
    }

    private static JsonValue nextOf(JsonObject continuing) {
        return member(continuing, "next").get("path").orElseThrow();
    }

    private static JsonObject member(JsonObject object, String key) {
        JsonValue value = object.get(key).orElseThrow(() -> new AssertionError("no " + key + " in " + object));
        assertTrue(value instanceof JsonObject, key + " is not an object: " + value);
        return (JsonObject) value;
    }

    /** The series the top of the root offers to continue, once every folder they need is read. */
    private List<JsonObject> continuesAtTheTop() throws Exception {
        JsonObject top = list("Shows");
        for (int i = 0; i < 200 && top.booleanValue("continuesPending", false); i++) {
            Thread.sleep(20);
            top = list("Shows");
        }
        assertFalse(top.booleanValue("continuesPending", false), "the series were never read");
        return top.objectArray("continues");
    }

    @Test
    @DisplayName("the folder of ready-made topics is there only where topics are offered")
    void noMoodsWithoutTopics() throws Exception {
        assertFalse(names(list("Video")).contains(TvServer.MOODS));
        assertEquals(404, get("/api/ls?path=" + encode("Video/" + TvServer.MOODS)).statusCode());
        assertEquals(404, get("/api/ls?path=" + encode("Nowhere/" + TvServer.MOODS)).statusCode());
        assertEquals(404, get("/api/ls?path=" + encode(TvServer.MOODS)).statusCode());
    }

    @Test
    @DisplayName("the whole library, hidden folders and paths outside it cannot be marked")
    void refusesWhatCannotBeMarked() throws Exception {
        assertEquals(404, mark("{\"path\": \"\", \"watched\": true}").statusCode());
        assertEquals(404, mark("{\"path\": \"_originals\", \"watched\": true}").statusCode());
        assertEquals(404, mark("{\"path\": \"../outside\", \"watched\": true}").statusCode());
        assertEquals(404, mark("{\"path\": \"Video/Series/The Lamplighters/Season 01/poster.jpg\", \"watched\": true}")
                .statusCode());
        assertEquals(400, mark("{\"path\": \"" + EPISODE_PATH + "\"}").statusCode());
        assertEquals(405, get("/api/watched").statusCode());
    }

    private HttpResponse<byte[]> mark(String body) throws Exception {
        return post("/api/watched", body);
    }

    private static JsonObject entry(JsonObject folder, String name) {
        return folder.objectArray("entries").stream()
                .filter(entry -> entry.string("name").orElse("").equals(name))
                .findFirst().orElseThrow(() -> new AssertionError("no " + name + " in " + names(folder)));
    }

    private JsonObject list(String path) throws Exception {
        HttpResponse<byte[]> response = get("/api/ls?path=" + encode(path));
        assertEquals(200, response.statusCode());
        return Json.parseObject(new String(response.body(), StandardCharsets.UTF_8));
    }

    /** Files are inspected behind the first listing; ask until none is still "checking". */
    private JsonObject listWhenChecked(String path) throws Exception {
        JsonObject folder = list(path);
        for (int i = 0; i < 200 && stillChecking(folder); i++) {
            Thread.sleep(20);
            folder = list(path);
        }
        assertFalse(stillChecking(folder), "files were never inspected");
        return folder;
    }

    private static boolean stillChecking(JsonObject folder) {
        return folder.objectArray("entries").stream()
                .anyMatch(entry -> entry.get("tvReady").map(value -> !(value instanceof JsonBoolean)).orElse(false));
    }

    private static List<String> names(JsonObject folder) {
        return folder.objectArray("entries").stream().map(entry -> entry.string("name").orElseThrow()).toList();
    }

    /** A folder's artwork, asked again while the folders it looks in are still being read. */
    private HttpResponse<byte[]> artWhenRead(String path) throws Exception {
        HttpResponse<byte[]> response = get("/art?path=" + encode(path));
        for (int i = 0; i < 100 && (response.statusCode() == 503
                || response.headers().firstValue("Cache-Control").filter("no-store"::equals).isPresent()); i++) {
            Thread.sleep(20);
            response = get("/art?path=" + encode(path));
        }
        return response;
    }
    private JsonObject progress(String path, double position, double duration) throws Exception {
        HttpResponse<byte[]> response = post("/api/progress",
                "{\"path\":\"" + path + "\",\"position\":" + position + ",\"duration\":" + duration + "}");
        assertEquals(200, response.statusCode());
        return Json.parseObject(new String(response.body(), StandardCharsets.UTF_8));
    }

    private HttpResponse<byte[]> get(String pathAndQuery, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(pathAndQuery));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> post(String path, String body) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private URI uri(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + server.port() + pathAndQuery);
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static JsonObject row(String type, String name, Integer year) {
        java.util.Map<String, JsonValue> members = new java.util.LinkedHashMap<>();
        members.put("type", new JsonString(type));
        members.put("name", new JsonString(name));
        if (year != null) {
            members.put("year", new JsonNumber(year));
        }
        return new JsonObject(members);
    }

    private static List<String> names(List<JsonValue> rows) {
        return rows.stream().map(row -> ((JsonObject) row).nonBlankString("name").orElse("")).toList();
    }

    @Test
    void filmsGoInTheOrderTheyCameOut() {
        List<JsonValue> trilogy = List.of(row("video", "Fellowship", 2001), row("video", "Return of the King", 2003),
                row("video", "Two Towers", 2002));
        assertEquals(List.of("Fellowship", "Two Towers", "Return of the King"), names(TvServer.inReleaseOrder(trilogy)));

        // Folders and videos are ordered each among their own; a year shared keeps the order by name.
        List<JsonValue> mixed = List.of(row("dir", "B", 1999), row("dir", "A", 1977), row("video", "Z", 1980),
                row("video", "Y", 1980), row("video", "X", 1979));
        assertEquals(List.of("A", "B", "X", "Z", "Y"), names(TvServer.inReleaseOrder(mixed)));

        // One without a year leaves its kind by name.
        List<JsonValue> unknown = List.of(row("video", "Alien", 1979), row("video", "Aliens", null),
                row("video", "Alien 3", 1992), row("dir", "Extras", null));
        assertEquals(List.of("Alien", "Aliens", "Alien 3", "Extras"), names(TvServer.inReleaseOrder(unknown)));
    }

    private static String quoted(Path path) {
        return "\"" + path.toString().replace("\\", "\\\\") + "\"";
    }
}
