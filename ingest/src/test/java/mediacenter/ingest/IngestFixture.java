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
                "Series/Animakoseries/The Simpsons/Season 01",
                "Series/Animakoseries/Futurama",
                "Series/Friends/Season 1",
                "Series/Friends/Season 2",
                "Series/MASH 4077/01",
                "Series/Addams Family 2",
                "Movies/Comedy",
                "Movies/Action/Jackie Chan",
                "Movies/Animaky",
                "camera/2024",
                "_originals",
                "_inbox")) {
            Files.createDirectories(library.resolve(folder));
        }
        // A flat series: its episodes lie directly in its folder.
        touch(library.resolve("Series/Addams Family 2/Addams Family 201.avi"));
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

    /**
     * ffprobe and ffmpeg, pretended. A source's streams are told from its
     * extension; "ffmpeg" writes a small file and reports whatever the test
     * arranged.
     */
    static final class FakeTools implements Converter.Tools {

        /** Every ffmpeg command line that was run. */
        final List<List<String>> commands = new ArrayList<>();
        Duration sourceDuration = Duration.ofMinutes(20);
        /** What the first, ordinary attempt exits with. */
        int firstExit;
        /** How long the tolerant attempt's output runs; the ordinary one's runs as long as the source. */
        Duration tolerantDuration = Duration.ofMinutes(20);

        private boolean lastWasTolerant;

        @Override
        public MediaProbe probe(Path file) throws IOException {
            String name = file.getFileName().toString();
            if (!Files.isRegularFile(file)) {
                throw new IOException("no such file " + file);
            }
            if (name.equals("output.mp4")) {
                return new MediaProbe(Optional.of("h264"), Optional.of("aac"), "mov,mp4,m4a,3gp,3g2,mj2",
                        Optional.of(lastWasTolerant ? tolerantDuration : sourceDuration));
            }
            if (name.endsWith(".avi")) {
                return new MediaProbe(Optional.of("mpeg4"), Optional.of("mp3"), "avi", Optional.of(sourceDuration));
            }
            if (name.endsWith(".mkv")) {
                return new MediaProbe(Optional.of("h264"), Optional.of("ac3"), "matroska,webm",
                        Optional.of(sourceDuration));
            }
            if (name.endsWith(".mp4")) {
                return new MediaProbe(Optional.of("h264"), Optional.of("aac"), "mov,mp4,m4a,3gp,3g2,mj2",
                        Optional.of(sourceDuration));
            }
            return new MediaProbe(Optional.empty(), Optional.empty(), "", Optional.empty());
        }

        @Override
        public Optional<Integer> run(List<String> command, Duration timeout, Path log) throws IOException {
            commands.add(List.copyOf(command));
            lastWasTolerant = command.contains("ignore_err");
            Files.writeString(log, "pretend ffmpeg\n", StandardCharsets.UTF_8);
            int exit = lastWasTolerant ? 0 : firstExit;
            if (exit == 0) {
                Files.writeString(Path.of(command.getLast()), "converted", StandardCharsets.UTF_8);
            }
            return Optional.of(exit);
        }
    }
}
