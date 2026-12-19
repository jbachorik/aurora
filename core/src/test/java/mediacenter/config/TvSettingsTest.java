package mediacenter.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.json.Json;
import mediacenter.media.MediaRootType;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue.JsonObject;

class TvSettingsTest {

    private static final Path STATE = Path.of("state");

    @Test
    @DisplayName("a file naming only a media root gets every default")
    void defaultsFillInWhatIsLeftOut() throws JsonException {
        TvSettings settings = TvSettings.fromJson(
                Json.parseObject("{\"mediaRoots\":[{\"path\":\"library\"}]}"), STATE);

        assertEquals(List.of(Path.of("library")), settings.mediaRoots().stream().map(root -> root.path()).toList());
        assertEquals("library", settings.mediaRoots().getFirst().displayName());
        assertEquals(STATE, settings.stateDirectory());
        assertEquals("0.0.0.0", settings.server().bindAddress());
        assertEquals(8642, settings.server().port());
        assertEquals(Duration.ofSeconds(60), settings.server().backgroundQuiet());
        assertEquals(25, settings.server().backgroundPercent());
        assertEquals(Path.of("library"), settings.ingest().libraryRoot());
        assertEquals(STATE.resolve("ingest-ledger.json"), settings.ingest().ledgerFile());
        assertEquals("_inbox", settings.ingest().inboxFolder());
        assertEquals(Duration.ofMinutes(15), settings.ingest().ffmpegTimeout());
        assertEquals(ScraperSettings.DEFAULT_OLLAMA_ENDPOINT, settings.ingest().scraper().ollamaEndpoint());
        assertEquals(ScraperSettings.DEFAULT_OLLAMA_MODEL, settings.ingest().scraper().ollamaModel());
        assertTrue(settings.ingest().ffmpeg().isEmpty());
        assertFalse(settings.conversion().enabled());
        assertFalse(settings.conversion().possible());
        assertTrue(settings.conversion().verifyDecode());
        assertEquals(20L * 1024 * 1024 * 1024, settings.conversion().minimumFreeSpace());
        assertTrue(settings.conversion().downloadFfmpeg());
        assertEquals(TvSettings.Conversion.DEFAULT_FFMPEG_DOWNLOAD, settings.conversion().ffmpegDownloadUrl());
    }

    @Test
    void conversionUsesTheIngestToolsFfmpegUnlessToldOtherwise() throws JsonException {
        TvSettings borrowed = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "a"}],
                 "ingest": {"ffmpegPath": "tools/ffmpeg.exe", "subtitleCharset": "windows-1251"},
                 "conversion": {"enabled": true, "excludedFolders": ["camera", "Movies/Kids/"],
                                "minimumFreeSpaceGb": 1, "verifyDecode": false, "downloadFfmpeg": false,
                                "ffmpegDownloadUrl": "http://mirror/ffmpeg/"}}
                """), STATE);
        TvSettings own = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "a"}],
                 "ingest": {"ffmpegPath": "tools/ffmpeg.exe"},
                 "conversion": {"ffmpegPath": "other/ffmpeg"}}
                """), STATE);

        TvSettings.Conversion conversion = borrowed.conversion();
        assertTrue(conversion.enabled());
        assertEquals(Optional.of(Path.of("tools/ffprobe.exe")), conversion.ffprobe());
        assertEquals(1024L * 1024 * 1024, conversion.minimumFreeSpace());
        assertFalse(conversion.verifyDecode());
        assertFalse(conversion.downloadFfmpeg());
        assertEquals("http://mirror/ffmpeg/", conversion.ffmpegDownloadUrl());
        assertEquals("windows-1251", conversion.subtitleCharset());
        assertEquals(Optional.of(Path.of("other/ffprobe")), own.conversion().ffprobe());
        assertFalse(own.conversion().enabled());
    }

    @Test
    void excludedFoldersAreWholeFoldersAndIgnoreCase() throws JsonException {
        TvSettings.Conversion conversion = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "a"}],
                 "conversion": {"excludedFolders": ["camera", "Movies/Kids/"]}}
                """), STATE).conversion();

        assertFalse(conversion.allows("camera/2019/clip.mts"));
        assertFalse(conversion.allows("Camera/clip.mov"));
        assertFalse(conversion.allows("movies/kids/Film.avi"));
        assertTrue(conversion.allows("cameraman/Film.avi"));
        assertTrue(conversion.allows("Movies/Action/Film.avi"));
    }

    @Test
    @DisplayName("written out and read back, every setting is what it was")
    void writingOutAndReadingBackChangesNothing() throws Exception {
        TvSettings settings = TvSettings.fromJson(Json.parseObject("""
                {
                  "mediaRoots": [{"name": "Films", "path": "a", "type": "movies"}, {"name": "Shows", "path": "b"}],
                  "hiddenFolderNames": ["@eaDir", "#recycle"],
                  "server": {"bindAddress": "127.0.0.1", "port": 9000, "listingTimeoutSeconds": 1.5},
                  "ingest": {"watchedFolders": ["downloads"], "excludedFolders": ["camera"],
                             "ffmpegPath": "tools/ffmpeg.exe", "stableMinutes": 0.5, "confidenceThreshold": 0.5,
                             "ollamaModel": "llama3.2", "tmdbApiKey": "secret"},
                  "conversion": {"enabled": true, "streamOnlyFolders": ["camera"], "minimumFreeSpaceGb": 1.5,
                                 "verifyDecode": false, "downloadFfmpeg": false}
                }
                """), STATE);
        TvSettings own = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "a"}], "ingest": {"ffmpegPath": "x/ffmpeg"},
                 "conversion": {"ffmpegPath": "y/ffmpeg"}}
                """), STATE);

        assertEquals(settings, TvSettings.fromJson(Json.parseObject(Json.write(settings.toJson())), STATE));
        assertEquals(own, TvSettings.fromJson(Json.parseObject(Json.write(own.toJson())), STATE));
        // The conversion borrows the ingest tool's ffmpeg rather than copying it.
        assertEquals(Optional.of(""), settings.toJson().get("conversion")
                .map(value -> ((JsonObject) value).string("ffmpegPath").orElseThrow()));
    }

    @Test
    void streamOnlyFoldersAreConvertedButNotReplaced() throws JsonException {
        TvSettings.Conversion conversion = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "a"}],
                 "conversion": {"streamOnlyFolders": ["camera"]}}
                """), STATE).conversion();

        assertTrue(conversion.allows("camera/2019/clip.mts"));
        assertFalse(conversion.replaces("camera/2019/clip.mts"));
        assertTrue(conversion.replaces("Movies/Film.avi"));
    }

    @Test
    void everythingCanBeSet() throws JsonException {
        TvSettings settings = TvSettings.fromJson(Json.parseObject("""
                {
                  "mediaRoots": [{"name": "Films", "path": "a"}, {"name": "Shows", "path": "b", "type": "tv"}],
                  "hiddenFolderNames": ["@eaDir", "#recycle"],
                  "stateDirectory": "elsewhere",
                  "server": {"bindAddress": "127.0.0.1", "port": 9000, "listingTimeoutSeconds": 1.5,
                             "backgroundQuietSeconds": 120, "backgroundPercent": 10},
                  "ingest": {
                    "watchedFolders": ["downloads", "more"],
                    "libraryRoot": "b",
                    "excludedFolders": ["camera"],
                    "ffmpegPath": "tools/ffmpeg.exe",
                    "stableMinutes": 0,
                    "confidenceThreshold": 0.5,
                    "ollamaEndpoint": "http://localhost:11434",
                    "ollamaModel": "llama3.2",
                    "tmdbApiKey": " key "
                  }
                }
                """), STATE);

        assertEquals(2, settings.mediaRoots().size());
        assertEquals(Path.of("elsewhere"), settings.stateDirectory());
        assertEquals("127.0.0.1", settings.server().bindAddress());
        assertEquals(9000, settings.server().port());
        assertEquals(Duration.ofMillis(1500), settings.server().listingTimeout());
        assertEquals(Duration.ofSeconds(120), settings.server().backgroundQuiet());
        assertEquals(10, settings.server().backgroundPercent());
        assertEquals(List.of(Path.of("downloads"), Path.of("more")), settings.ingest().watchedFolders());
        assertEquals(Path.of("b"), settings.ingest().libraryRoot());
        assertEquals(List.of("camera"), settings.ingest().excludedFolders());
        assertEquals(Optional.of(Path.of("tools/ffmpeg.exe")), settings.ingest().ffmpeg());
        assertEquals(Optional.of(Path.of("tools/ffprobe.exe")), settings.ingest().ffprobe());
        assertEquals(Duration.ZERO, settings.ingest().stableFor());
        assertEquals(0.5, settings.ingest().confidenceThreshold());
        assertEquals("llama3.2", settings.ingest().scraper().ollamaModel());
        assertEquals(Optional.of("key"), settings.ingest().scraper().tmdbApiKey());
        assertEquals(Path.of("elsewhere", "ingest-ledger.json"), settings.ingest().ledgerFile());
    }

    @Test
    @DisplayName("underscore folders are hidden unasked; configured names are hidden whatever their case")
    void hiddenFolders() throws JsonException {
        TvSettings settings = TvSettings.fromJson(Json.parseObject(
                "{\"mediaRoots\":[{\"path\":\"x\"}],\"hiddenFolderNames\":[\"@eaDir\",\"#recycle\"]}"), STATE);

        assertTrue(settings.isHidden("_originals"));
        assertTrue(settings.isHidden("_anything"));
        assertTrue(settings.isHidden("@EADIR"));
        assertTrue(settings.isHidden("#recycle"));
        assertFalse(settings.isHidden("Movies"));
        assertFalse(settings.isHidden("camera"));
    }

    @Test
    void aMissingFileIsMadeAndAnExistingOneKept(@TempDir Path temp) throws IOException, JsonException {
        Path file = temp.resolve("new").resolve("tv.json");
        TvSettings.Created made = TvSettings.readOrCreate(file);
        assertTrue(made.isNew());
        assertTrue(made.settings().mediaRoots().isEmpty());
        assertTrue(Files.isRegularFile(file));

        TvSettings.Created again = TvSettings.readOrCreate(file);
        assertFalse(again.isNew());
        assertEquals(made.settings(), again.settings());

        Path broken = temp.resolve("broken.json");
        Files.writeString(broken, "{ not json");
        assertThrows(JsonException.class, () -> TvSettings.readOrCreate(broken));
        assertEquals("{ not json", Files.readString(broken));
    }

    @Test
    void aFileWithoutAMediaRootIsReadAndABrokenOneRefused(@TempDir Path temp) throws IOException, JsonException {
        // A server just installed has no roots yet; they are added on the settings page.
        TvSettings empty = TvSettings.fromJson(Json.parseObject("{\"mediaRoots\":[]}"), STATE);
        assertTrue(empty.mediaRoots().isEmpty());
        assertNull(empty.ingest().libraryRoot());
        assertEquals(empty, TvSettings.fromJson(empty.toJson(), STATE));
        assertThrows(IOException.class, () -> TvSettings.read(temp.resolve("missing.json")));

        Path broken = temp.resolve("tv.json");
        Files.writeString(broken, "{ not json");
        assertThrows(JsonException.class, () -> TvSettings.read(broken));
        // A hand-written file is never moved aside behind its author's back.
        assertTrue(Files.exists(broken));
    }

    @Test
    @DisplayName("scraping has its own section; keys still kept under ingest are read from there")
    void scrapingHasItsOwnSection() throws JsonException {
        TvSettings own = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "V"}],
                 "scraper": {"tmdbApiKey": "tmdb", "ollamaApiKey": "ollama", "jevApiKey": "jev"},
                 "ingest": {"tmdbApiKey": "old"}}
                """), STATE);
        assertTrue(own.scraping().enabled());
        assertTrue(own.scraping().ready());
        assertEquals(Optional.of("tmdb"), own.scraping().services().tmdbApiKey());
        assertEquals(Optional.of("ollama"), own.ingest().scraper().ollamaApiKey());
        assertEquals(Optional.of("jev"), own.scraping().jevApiKey());
        assertEquals(TvSettings.Scraping.DEFAULT_JEV_MODEL, own.scraping().jevModel());
        assertEquals(TvSettings.Scraping.DEFAULT_OLLAMA_VISION_MODEL, own.scraping().ollamaVisionModel());
        assertEquals(0.0, own.scraping().ollamaPricePerMillionTokens(), "a subscription");
        assertEquals(TvSettings.Scraping.DEFAULT_JEV_PRICE_PER_MILLION_TOKENS, own.scraping().jevPricePerMillionTokens());
        assertEquals(0.0, own.scraping().ollamaPriceOnDefapiPerMillionTokens());
        assertEquals("", own.scraping().pickFilmSearchUrl(), "no Look it up unless an address is given");
        assertEquals("", own.scraping().pickSeriesSearchUrl());

        TvSettings priced = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "V"}],
                 "scraper": {"ollamaPricePerMillionTokens": 0.5, "jevPricePerMillionTokens": 0.1,
                             "ollamaPriceOnDefapiPerMillionTokens": 0.2, "ollamaVisionModel": "eyes",
                             "pickFilmSearchUrl": " https://find.example/films/{title} ",
                             "pickSeriesSearchUrl": "https://find.example/series/{title}"}}
                """), STATE);
        assertEquals("https://find.example/films/{title}", priced.scraping().pickFilmSearchUrl());
        assertEquals("https://find.example/series/{title}", priced.scraping().pickSeriesSearchUrl());
        assertEquals(priced, TvSettings.fromJson(Json.parseObject(Json.write(priced.toJson())), STATE));
        assertEquals(0.2, priced.scraping().ollamaPriceOnDefapiPerMillionTokens());
        assertEquals("eyes", priced.scraping().ollamaVisionModel());

        TvSettings old = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "V"}], "ingest": {"tvdbApiKey": "tvdb"}}
                """), STATE);
        assertEquals(Optional.of("tvdb"), old.scraping().services().tvdbApiKey());
        JsonObject written = old.toJson();
        assertEquals(Optional.of("tvdb"), ((JsonObject) written.get("scraper").orElseThrow()).string("tvdbApiKey"));
        assertTrue(((JsonObject) written.get("ingest").orElseThrow()).get("tvdbApiKey").isEmpty());

        TvSettings off = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "V"}], "scraper": {"enabled": false, "tmdbApiKey": "tmdb"}}
                """), STATE);
        assertFalse(off.scraping().ready());
        assertFalse(TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "V"}]}
                """), STATE).scraping().ready(), "no database to ask");
    }

    @Test
    @DisplayName("the example shipped in the repository is a valid configuration")
    void theShippedExampleParses() throws IOException, JsonException {
        Path example = Path.of("..", "config.example.json");
        TvSettings settings = TvSettings.fromJson(Json.parseObject(Files.readString(example)), STATE);

        assertEquals(1, settings.mediaRoots().size());
        assertEquals(8642, settings.server().port());
        assertEquals(1, settings.ingest().watchedFolders().size());
        assertEquals(List.of("camera"), settings.ingest().excludedFolders());
        assertTrue(settings.isHidden("@eaDir"));
        assertEquals(STATE, settings.stateDirectory());
    }

    @Test
    void theDataDirectoryFollowsThePlatform() {
        assertEquals(Path.of("R", "SimpleMediaCenter"),
                DataDirectories.resolve("Windows 11", name -> name.equals("APPDATA") ? "R" : null, "home"));
        assertEquals(Path.of("home", "AppData", "Roaming", "SimpleMediaCenter"),
                DataDirectories.resolve("Windows 11", name -> null, "home"));
        assertEquals(Path.of("home", "Library", "Application Support", "SimpleMediaCenter"),
                DataDirectories.resolve("Mac OS X", name -> "ignored", "home"));
        assertEquals(Path.of("xdg", "SimpleMediaCenter"),
                DataDirectories.resolve("Linux", name -> name.equals("XDG_CONFIG_HOME") ? "xdg" : null, "home"));
        assertEquals(Path.of("home", ".config", "SimpleMediaCenter"),
                DataDirectories.resolve("Linux", name -> null, "home"));
    }

    @Test
    @DisplayName("photographs: a photos root, the small copies' room in the state folder by default, and a round trip")
    void photos() throws JsonException {
        TvSettings settings = TvSettings.fromJson(Json.parseObject(
                "{\"mediaRoots\":[{\"path\":\"pictures\",\"type\":\"photos\"}]}"), STATE);
        assertEquals(MediaRootType.PHOTOS, settings.mediaRoots().getFirst().type());
        assertEquals(STATE.resolve("photo-cache"), settings.photos().cacheDirectory());
        assertEquals(TvSettings.Photos.DEFAULT_CACHE_MEGABYTES, settings.photos().cacheMegabytes());
        assertEquals(TvSettings.Photos.DEFAULT_SLIDESHOW_SECONDS, settings.photos().slideshowSeconds());

        TvSettings changed = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots":[{"path":"pictures","type":"photos"}],
                 "photos":{"slideshowSeconds":5,"cacheMegabytes":512,"cacheDirectory":"copies"}}
                """), STATE);
        assertEquals(new TvSettings.Photos(Path.of("copies"), 512, 5), changed.photos());
        assertEquals(changed.photos(), TvSettings.fromJson(changed.toJson(), STATE).photos());
    }

    @Test
    @DisplayName("slideshow music is kept soft and skips loud genres unless the file says otherwise")
    void slideshowMusicSettings() throws JsonException {
        TvSettings plain = TvSettings.fromJson(Json.parseObject("{\"mediaRoots\":[{\"path\":\"library\"}]}"), STATE);
        assertEquals(2, plain.music().slideshowEnergy());
        assertEquals(List.of("metal", "punk", "hardcore", "industrial"), plain.music().slideshowSkip());

        TvSettings own = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots":[{"path":"library"}],
                 "music":{"slideshowEnergy":9,"slideshowSkip":["The Loud Ones"," ska ",""]}}"""), STATE);
        assertEquals(5, own.music().slideshowEnergy());
        assertEquals(List.of("The Loud Ones", "ska"), own.music().slideshowSkip());

        TvSettings none = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots":[{"path":"library"}],"music":{"slideshowSkip":[]}}"""), STATE);
        assertEquals(List.of(), none.music().slideshowSkip());

        TvSettings again = TvSettings.fromJson(own.toJson(), STATE);
        assertEquals(own.music(), again.music());
    }
}
