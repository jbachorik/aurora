package mediacenter.ingest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import mediacenter.convert.Converter;
import mediacenter.convert.MediaProbe;
import mediacenter.config.TvSettings;
import mediacenter.json.Json;
import mediacenter.json.JsonException;

/**
 * A made-up library and download folder under a temporary directory, and
 * stand-ins for ffprobe and ffmpeg, so that no test touches a real path or
 * needs a real tool.
 */
final class IngestFixture {

    /** Long before {@link #NOW}, so that files made by a test count as finished downloads. */
    static final Instant OLD = Instant.parse("2026-01-01T00:00:00Z");
    static final Instant NOW = Instant.parse("2026-01-02T00:00:00Z");

    final Path root;
    final Path library;
    final Path downloads;
    final Path work;
    final Path state;
    final TvSettings settings;

    IngestFixture(Path root) throws IOException {
        this.root = root;
        this.library = Files.createDirectories(root.resolve("video"));
        this.downloads = Files.createDirectories(root.resolve("downloads"));
        this.work = root.resolve("work");
        this.state = root.resolve("state");
        for (String folder : List.of(
                "Series/Animation/The Lamplighters/Season 01",
                "Series/Animation/Orbit Street",
                "Series/Flatmates/Season 1",
                "Series/Flatmates/Season 2",
                "Series/Medics 4077/01",
                "Series/Aardvark Lane 2",
                "Movies/Comedy",
                "Movies/Action/Stunt Films",
                "Movies/Animated",
                "camera/2024",
                "_originals",
                "_inbox")) {
            Files.createDirectories(library.resolve(folder));
        }
        // A flat series: its episodes lie directly in its folder.
        touch(library.resolve("Series/Aardvark Lane 2/Aardvark Lane 201.avi"));
        this.settings = settingsFrom("""
                {
                  "mediaRoots": [{"name": "Video", "path": "%s"}],
                  "hiddenFolderNames": ["@eaDir", "#recycle"],
                  "ingest": {
                    "watchedFolders": ["%s"],
                    "ingestedFolder": "_ingested",
                    "libraryRoot": "%s",
                    "seriesFolder": "Series",
                    "moviesFolder": "Movies",
                    "excludedFolders": ["camera"],
                    "inboxFolder": "_inbox",
                    "originalsFolder": "_originals",
                    "workDirectory": "%s",
                    "ffmpegPath": "%s",
                    "ledgerFile": "%s",
                    "stableMinutes": 5,
                    "confidenceThreshold": 0.7,
                    "ollamaEndpoint": ""
                  }
                }
                """.formatted(json(library), json(downloads), json(library), json(work),
                json(root.resolve("tools/ffmpeg")), json(state.resolve("ledger.json"))), state);
    }

    private static TvSettings settingsFrom(String json, Path state) {
        try {
            return TvSettings.fromJson(Json.parseObject(json), state);
        } catch (JsonException e) {
            throw new IllegalStateException(e);
        }
    }

    Path ledgerFile() {
        return settings.ingest().ledgerFile();
    }

    /** A file with some content, last written long ago. */
    static Path touch(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "original " + file.getFileName(), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.from(OLD));
        return file;
    }

    private static String json(Path path) {
        return path.toString().replace('\\', '/');
    }
}
