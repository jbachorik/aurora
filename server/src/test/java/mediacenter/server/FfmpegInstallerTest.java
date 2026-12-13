package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import mediacenter.server.FfmpegInstaller.Asset;
import mediacenter.server.FfmpegInstaller.Location;

/** Finding ffmpeg, and fetching it from a release folder served here. */
class FfmpegInstallerTest {

    private static final Asset WINDOWS = new Asset("ffmpeg-master-latest-win64-gpl.zip", "ffmpeg.exe", "ffprobe.exe");

    @TempDir
    Path temp;

    private HttpServer release;
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private final List<String> requested = new CopyOnWriteArrayList<>();

    @BeforeEach
    void serve() throws IOException {
        release = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        release.createContext("/latest/", exchange -> {
            String name = exchange.getRequestURI().getPath().substring("/latest/".length());
            requested.add(name);
            byte[] body = files.get(name);
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        release.start();
    }

    @AfterEach
    void stop() {
        release.stop(0);
    }

    private URI source() {
        return URI.create("http://127.0.0.1:" + release.getAddress().getPort() + "/latest");
    }

    private FfmpegInstaller installer(Path directory) {
        return new FfmpegInstaller(HttpClient.newHttpClient(), source(), directory, WINDOWS, tool -> true);
    }

    /** A release archive the way the real one is laid out: a folder with bin, doc and the rest. */
    private static byte[] archive() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String name : List.of("ffmpeg-master-latest-win64-gpl/bin/ffmpeg.exe",
                    "ffmpeg-master-latest-win64-gpl/bin/ffprobe.exe",
                    "ffmpeg-master-latest-win64-gpl/bin/ffplay.exe",
                    "ffmpeg-master-latest-win64-gpl/doc/ffmpeg.html",
                    "ffmpeg-master-latest-win64-gpl/LICENSE.txt")) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(("contents of " + name).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private void publish(byte[] archive, String checksum) {
        files.put(WINDOWS.archive(), archive);
        // As the real list is: one line per archive, other platforms' too.
        String list = "0".repeat(64) + "  ffmpeg-master-latest-linux64-gpl.tar.xz\n"
                + checksum + "  " + WINDOWS.archive() + "\n";
        files.put("checksums.sha256", list.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("the archive is fetched, checked, and only ffmpeg and ffprobe are kept")
    void installsTheTwoTools() throws Exception {
        byte[] archive = archive();
        publish(archive, sha256(archive));
        Path directory = temp.resolve("tools").resolve("ffmpeg");

        Location installed = installer(directory).install();

        assertEquals(directory.resolve("ffmpeg.exe"), installed.ffmpeg());
        assertEquals("contents of ffmpeg-master-latest-win64-gpl/bin/ffmpeg.exe", Files.readString(installed.ffmpeg()));
        assertEquals("contents of ffmpeg-master-latest-win64-gpl/bin/ffprobe.exe",
                Files.readString(installed.ffprobe()));
        assertEquals(List.of("ffmpeg.exe", "ffprobe.exe"), names(directory));
        assertEquals(List.of("checksums.sha256", WINDOWS.archive()), requested);
    }

    @Test
    @DisplayName("an archive that does not match its checksum is thrown away")
    void refusesAWrongChecksum() throws Exception {
        publish(archive(), "ab".repeat(32));
        Path directory = temp.resolve("ffmpeg");

        IOException refused = assertThrows(IOException.class, () -> installer(directory).install());

        assertTrue(refused.getMessage().contains("checksum"), refused.getMessage());
        assertEquals(List.of(), names(directory));
    }

    @Test
    @DisplayName("no published checksum, no download")
    void refusesWithoutAChecksum() throws Exception {
        files.put(WINDOWS.archive(), archive());
        files.put("checksums.sha256", "".getBytes(StandardCharsets.UTF_8));

        assertThrows(IOException.class, () -> installer(temp.resolve("ffmpeg")).install());
        assertEquals(List.of("checksums.sha256"), requested);
    }

    @Test
    @DisplayName("tools that do not run here are not kept")
    void refusesToolsThatDoNotRun() throws Exception {
        byte[] archive = archive();
        publish(archive, sha256(archive));
        Path directory = temp.resolve("ffmpeg");
        FfmpegInstaller installer =
                new FfmpegInstaller(HttpClient.newHttpClient(), source(), directory, WINDOWS, tool -> false);

        assertThrows(IOException.class, installer::install);
        assertEquals(List.of(), names(directory));
    }

    @Test
    @DisplayName("each platform with a build gets its archive; the rest get none")
    void picksTheArchiveForThePlatform() {
        assertEquals(Optional.of(WINDOWS), FfmpegInstaller.assetFor("Windows 11", "amd64"));
        assertEquals("ffmpeg-master-latest-linux64-gpl.tar.xz",
                FfmpegInstaller.assetFor("Linux", "amd64").orElseThrow().archive());
        assertEquals("ffmpeg-master-latest-linuxarm64-gpl.tar.xz",
                FfmpegInstaller.assetFor("Linux", "aarch64").orElseThrow().archive());
        assertEquals("ffprobe", FfmpegInstaller.assetFor("Linux", "aarch64").orElseThrow().ffprobe());
        assertEquals(Optional.empty(), FfmpegInstaller.assetFor("Mac OS X", "aarch64"));
        assertEquals(Optional.empty(), FfmpegInstaller.assetFor("Linux", "arm"));
    }

    @Test
    @DisplayName("the configured tools come first, then each folder in turn, then the PATH")
    void findsTheToolsInOrder() throws IOException {
        Path configured = tools(temp.resolve("configured"));
        Path fetched = tools(temp.resolve("fetched"));
        Path onPath = tools(temp.resolve("on path"));
        Path empty = Files.createDirectories(temp.resolve("empty"));
        String path = empty + File.pathSeparator + onPath;

        assertEquals(configured.resolve("ffmpeg.exe"), FfmpegInstaller.find(
                Optional.of(configured.resolve("ffmpeg.exe")), Optional.of(configured.resolve("ffprobe.exe")),
                List.of(fetched), path, true).orElseThrow().ffmpeg());
        assertEquals(fetched.resolve("ffprobe.exe"), FfmpegInstaller.find(
                Optional.of(temp.resolve("gone/ffmpeg.exe")), Optional.of(temp.resolve("gone/ffprobe.exe")),
                List.of(empty, fetched), path, true).orElseThrow().ffprobe());
        assertEquals(onPath.resolve("ffmpeg.exe"), FfmpegInstaller.find(
                Optional.empty(), Optional.empty(), List.of(empty), path, true).orElseThrow().ffmpeg());
        assertEquals(Optional.empty(), FfmpegInstaller.find(
                Optional.empty(), Optional.empty(), List.of(empty), path, false));
        assertEquals(Optional.empty(), FfmpegInstaller.find(
                Optional.empty(), Optional.empty(), List.of(), null, true));
    }

    @Test
    @DisplayName("while ffmpeg is being fetched there is none; once it is, there is")
    void toolsAreReadyOnceFetched() throws Exception {
        CountDownLatch hold = new CountDownLatch(1);
        Location fetched = new Location(temp.resolve("ffmpeg.exe"), temp.resolve("ffprobe.exe"));
        Callable<Location> install = () -> {
            hold.await(10, TimeUnit.SECONDS);
            return fetched;
        };
        try (ConversionTools tools = new ConversionTools(Optional.empty(), Optional.of(install))) {
            assertEquals(Optional.empty(), tools.ffmpeg());
            assertEquals("ffmpeg is being downloaded", tools.problem());
            IOException notYet = assertThrows(IOException.class, () -> tools.probe(temp.resolve("film.avi")));
            assertEquals("ffmpeg is being downloaded", notYet.getMessage());

            hold.countDown();
            for (int i = 0; i < 200 && tools.ffmpeg().isEmpty(); i++) {
                Thread.sleep(10);
            }

            assertEquals(Optional.of(fetched.ffmpeg()), tools.ffmpeg());
            assertEquals("", tools.problem());
        }
    }

    @Test
    @DisplayName("a failed download leaves no ffmpeg, and says why")
    void aFailedFetchSaysWhy() throws Exception {
        try (ConversionTools tools = new ConversionTools(Optional.empty(),
                Optional.of(() -> { throw new IOException("no network"); }))) {
            for (int i = 0; i < 200 && tools.problem().equals("ffmpeg is being downloaded"); i++) {
                Thread.sleep(10);
            }

            assertEquals(Optional.empty(), tools.ffmpeg());
            assertEquals("ffmpeg could not be downloaded: no network", tools.problem());
        }
    }

    private static Path tools(Path folder) throws IOException {
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("ffmpeg.exe"), "x");
        Files.writeString(folder.resolve("ffprobe.exe"), "x");
        return folder;
    }

    private static List<String> names(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }
}
