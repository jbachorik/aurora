package mediacenter.server;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Finds ffmpeg and ffprobe on this machine, and fetches them when they are not
 * here.
 *
 * <p>The download is a release archive of a static ffmpeg build for this
 * platform, checked against the SHA-256 the same release publishes before
 * anything in it is unpacked. Only the two executables are kept, and only
 * once they have been seen to run.
 */
final class FfmpegInstaller {

    private static final Logger LOG = Logger.getLogger(FfmpegInstaller.class.getName());

    /** The list of checksums published beside the archives. */
    static final String CHECKSUMS = "checksums.sha256";

    /**
     * What to fetch for one platform.
     *
     * @param archive the archive's file name in the release
     * @param ffmpeg  the executable's file name, in the archive and once kept
     * @param ffprobe likewise for ffprobe
     */
    record Asset(String archive, String ffmpeg, String ffprobe) {

        boolean zip() {
            return archive.endsWith(".zip");
        }
    }

    /** Where the two tools are. */
    record Location(Path ffmpeg, Path ffprobe) {
    }

    /** The archive for an operating system and processor, as Java names them. */
    static Optional<Asset> assetFor(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT);
        String arch = osArch.toLowerCase(Locale.ROOT);
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        boolean arm64 = arch.equals("aarch64") || arch.equals("arm64");
        if (os.startsWith("windows") && x64) {
            return Optional.of(new Asset("ffmpeg-master-latest-win64-gpl.zip", "ffmpeg.exe", "ffprobe.exe"));
        }
        if (os.startsWith("linux") && x64) {
            return Optional.of(new Asset("ffmpeg-master-latest-linux64-gpl.tar.xz", "ffmpeg", "ffprobe"));
        }
        if (os.startsWith("linux") && arm64) {
            return Optional.of(new Asset("ffmpeg-master-latest-linuxarm64-gpl.tar.xz", "ffmpeg", "ffprobe"));
        }
        return Optional.empty();
    }

    static Optional<Asset> assetForThisMachine() {
        return assetFor(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }

    /**
     * Looks for the tools: where the configuration says, then in each folder
     * given, then on the {@code PATH}.
     *
     * @param folders  folders to look in, in order — the copy fetched before,
     *                 the server's own folder
     * @param pathList the {@code PATH}, folders separated as the platform does
     */
    static Optional<Location> find(Optional<Path> configuredFfmpeg, Optional<Path> configuredFfprobe,
            List<Path> folders, String pathList, boolean windows) {
        if (configuredFfmpeg.isPresent() && configuredFfprobe.isPresent()) {
            if (Files.isRegularFile(configuredFfmpeg.get()) && Files.isRegularFile(configuredFfprobe.get())) {
                return Optional.of(new Location(configuredFfmpeg.get(), configuredFfprobe.get()));
            }
            LOG.log(Level.WARNING, () -> "ffmpeg is not where the configuration says (" + configuredFfmpeg.get()
                    + "); looking elsewhere");
        }
        String ffmpeg = windows ? "ffmpeg.exe" : "ffmpeg";
        String ffprobe = windows ? "ffprobe.exe" : "ffprobe";
        List<Path> candidates = new ArrayList<>(folders);
        if (pathList != null) {
            for (String entry : pathList.split(File.pathSeparator)) {
                if (!entry.isBlank()) {
                    try {
                        candidates.add(Path.of(entry.trim().replace("\"", "")));
                    } catch (RuntimeException e) {
                        // A PATH entry that is not a path; there are such.
                    }
                }
            }
        }
        for (Path folder : candidates) {
            Path tool = folder.resolve(ffmpeg);
            Path probe = folder.resolve(ffprobe);
            if (Files.isRegularFile(tool) && Files.isRegularFile(probe)) {
                return Optional.of(new Location(tool, probe));
            }
        }
        return Optional.empty();
    }

    private final HttpClient client;
    private final URI source;
    private final Path installDirectory;
    private final Asset asset;
    private final Predicate<Path> runs;

    /**
     * @param source           the release folder the archive and its
     *                         checksums are fetched from
     * @param installDirectory where the two tools are kept
     */
    FfmpegInstaller(URI source, Path installDirectory, Asset asset) {
        this(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(30)).build(),
                source, installDirectory, asset, FfmpegInstaller::answersVersion);
    }

    FfmpegInstaller(HttpClient client, URI source, Path installDirectory, Asset asset, Predicate<Path> runs) {
        this.client = client;
        this.source = source.toString().endsWith("/") ? source : URI.create(source + "/");
        this.installDirectory = installDirectory;
        this.asset = asset;
        this.runs = runs;
    }

    /** Where the tools are once installed — the first folder {@link #find} looks in. */
    Location installedLocation() {
        return new Location(installDirectory.resolve(asset.ffmpeg()), installDirectory.resolve(asset.ffprobe()));
    }

    /** Fetches, checks, unpacks and tries the tools; nothing is kept unless all of that worked. */
    Location install() throws IOException {
        Files.createDirectories(installDirectory);
        Path archive = installDirectory.resolve(asset.archive() + ".part");
        Path unpacked = installDirectory.resolve("unpacked");
        try {
            String expected = expectedChecksum();
            URI address = source.resolve(asset.archive());
            LOG.log(Level.INFO, () -> "Fetching ffmpeg from " + address);
            String actual = download(address, archive);
            if (!actual.equalsIgnoreCase(expected)) {
                throw new IOException("The ffmpeg download does not match its published checksum");
            }
            deleteTree(unpacked);
            Files.createDirectories(unpacked);
            if (asset.zip()) {
                unzip(archive, unpacked);
            } else {
                untar(archive, unpacked);
            }
            Location found = pick(unpacked);
            Location installed = installedLocation();
            Files.move(found.ffmpeg(), installed.ffmpeg(), StandardCopyOption.REPLACE_EXISTING);
            Files.move(found.ffprobe(), installed.ffprobe(), StandardCopyOption.REPLACE_EXISTING);
            makeExecutable(installed.ffmpeg());
            makeExecutable(installed.ffprobe());
            if (!runs.test(installed.ffmpeg()) || !runs.test(installed.ffprobe())) {
                Files.deleteIfExists(installed.ffmpeg());
                Files.deleteIfExists(installed.ffprobe());
                throw new IOException("The downloaded ffmpeg does not run on this machine");
            }
            LOG.log(Level.INFO, () -> "ffmpeg is installed in " + installDirectory);
            return installed;
        } finally {
            Files.deleteIfExists(archive);
            deleteTree(unpacked);
        }
    }

    private String expectedChecksum() throws IOException {
        URI address = source.resolve(CHECKSUMS);
        String list = new String(fetch(address, HttpResponse.BodyHandlers.ofByteArray()), StandardCharsets.UTF_8);
        for (String line : list.split("\\R")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length == 2 && fields[1].replace("*", "").equals(asset.archive())
                    && fields[0].matches("[0-9a-fA-F]{64}")) {
                return fields[0];
            }
        }
        throw new IOException("No checksum is published for " + asset.archive() + " at " + address);
    }

    /** Streams the archive to disk, working out its SHA-256 on the way. */
    private String download(URI address, Path target) throws IOException {
        MessageDigest digest = sha256();
        try (InputStream body = fetch(address, HttpResponse.BodyHandlers.ofInputStream());
                DigestInputStream in = new DigestInputStream(body, digest);
                OutputStream out = Files.newOutputStream(target)) {
            in.transferTo(out);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private <T> T fetch(URI address, HttpResponse.BodyHandler<T> handler) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(address).timeout(Duration.ofMinutes(30)).GET().build();
        try {
            HttpResponse<T> response = client.send(request, handler);
            if (response.statusCode() != 200) {
                if (response.body() instanceof InputStream stream) {
                    stream.close();
                }
                throw new IOException(address + " answered " + response.statusCode());
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while fetching " + address, e);
        }
    }

    /** Only the two executables are taken out of a zip; nothing else in it is written. */
    private void unzip(Path archive, Path target) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String name = entry.getName().replace('\\', '/');
                String last = name.substring(name.lastIndexOf('/') + 1);
                if (!entry.isDirectory() && (last.equals(asset.ffmpeg()) || last.equals(asset.ffprobe()))
                        && (name.equals(last) || name.endsWith("/bin/" + last))) {
                    Files.copy(zip, target.resolve(last), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** {@code .tar.xz}, which the JDK cannot read: the system's {@code tar} unpacks it. */
    private static void untar(Path archive, Path target) throws IOException {
        Process process = new ProcessBuilder("tar", "-xJf", archive.toString(), "-C", target.toString())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            if (!process.waitFor(10, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("tar did not finish unpacking " + archive);
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while unpacking " + archive, e);
        }
        if (process.exitValue() != 0) {
            throw new IOException("tar could not unpack " + archive);
        }
    }

    /** The two executables, wherever in the unpacked tree they are. */
    private Location pick(Path unpacked) throws IOException {
        Path ffmpeg = null;
        Path ffprobe = null;
        try (Stream<Path> files = Files.walk(unpacked)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (name.equals(asset.ffmpeg()) && ffmpeg == null) {
                    ffmpeg = file;
                } else if (name.equals(asset.ffprobe()) && ffprobe == null) {
                    ffprobe = file;
                }
            }
        }
        if (ffmpeg == null || ffprobe == null) {
            throw new IOException("The ffmpeg download does not contain " + asset.ffmpeg() + " and "
                    + asset.ffprobe());
        }
        return new Location(ffmpeg, ffprobe);
    }

    private static void makeExecutable(Path file) throws IOException {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /** Whether a tool runs here and says what it is. */
    static boolean answersVersion(Path tool) {
        try {
            Process process = new ProcessBuilder(tool.toString(), "-version")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteTree(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
