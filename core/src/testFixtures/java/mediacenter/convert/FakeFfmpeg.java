package mediacenter.convert;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * ffprobe and ffmpeg, pretended. A source's streams are told from its
 * extension; "ffmpeg" writes small files where the real one would and exits
 * with whatever the test arranged.
 *
 * <p>The live command (ffmpeg's tee muxer) is imitated too: a playlist, one
 * segment, the progress file, each subtitle track asked for, and the finished
 * file.
 */
public final class FakeFfmpeg implements Converter.Tools {

    /** Every ffmpeg command line that was run. */
    public final List<List<String>> commands = new ArrayList<>();
    public Duration sourceDuration = Duration.ofMinutes(20);
    /** What the first, ordinary attempt exits with. */
    public int firstExit;
    /** How long the tolerant attempt's output runs; the ordinary one's runs as long as the source. */
    public Duration tolerantDuration = Duration.ofMinutes(20);
    /** How many audio tracks the finished file is given; -1 keeps the source's count. */
    public int outputAudioTracks = -1;
    /** Audio tracks of an MKV source. */
    public int mkvAudioTracks = 1;
    /** Subtitle tracks of an MKV source, as codec names. */
    public List<String> mkvSubtitles = List.of();
    /** What a decoding pass (output "-") exits with. */
    public int decodeExit;
    /** What the live run writes as the finished file. */
    public byte[] outputBytes = "converted".getBytes(StandardCharsets.UTF_8);
    /** When set, a live run waits for it before finishing, so a test can look at it mid-way. */
    public CountDownLatch holdLive;

    /** The longest a live conversion is held, whatever the conversion's timeout. */
    private static final Duration HOLD_AT_MOST = Duration.ofSeconds(30);

    private boolean lastWasTolerant;
    private int lastSourceAudioTracks = 1;
    /** How many files the last run read one after another: a film in parts' concat list names several. */
    private int lastSourceParts = 1;

    @Override
    public synchronized MediaProbe probe(Path file) throws IOException {
        String name = file.getFileName().toString();
        if (!Files.isRegularFile(file)) {
            throw new IOException("no such file " + file);
        }
        if (name.equals("output.mp4") || name.equals(ConversionPlan.LIVE_OUTPUT)) {
            int tracks = outputAudioTracks >= 0 ? outputAudioTracks : lastSourceAudioTracks;
            return new MediaProbe(Optional.of("h264"), aac(tracks), List.of(), "mov,mp4,m4a,3gp,3g2,mj2",
                    Optional.of(lastWasTolerant ? tolerantDuration : sourceDuration.multipliedBy(lastSourceParts)));
        }
        if (name.endsWith(".avi")) {
            return MediaProbe.of(Optional.of("mpeg4"), Optional.of("mp3"), "avi", Optional.of(sourceDuration));
        }
        if (name.endsWith(".mkv")) {
            List<String> audio = new ArrayList<>();
            for (int i = 0; i < mkvAudioTracks; i++) {
                audio.add("ac3");
            }
            List<MediaProbe.Subtitle> subtitles = new ArrayList<>();
            for (String codec : mkvSubtitles) {
                subtitles.add(new MediaProbe.Subtitle(subtitles.size(), codec,
                        Optional.of(subtitles.isEmpty() ? "ces" : "eng")));
            }
            return new MediaProbe(Optional.of("h264"), audio, subtitles, "matroska,webm",
                    Optional.of(sourceDuration));
        }
        if (name.endsWith(".mp4")) {
            return MediaProbe.of(Optional.of("h264"), Optional.of("aac"), "mov,mp4,m4a,3gp,3g2,mj2",
                    Optional.of(sourceDuration));
        }
        return MediaProbe.of(Optional.empty(), Optional.empty(), "", Optional.empty());
    }

    private static List<String> aac(int tracks) {
        List<String> codecs = new ArrayList<>();
        for (int i = 0; i < tracks; i++) {
            codecs.add("aac");
        }
        return codecs;
    }

    @Override
    public Optional<Integer> run(List<String> command, Path directory, Duration timeout, Path log)
            throws IOException {
        int exit;
        boolean live;
        synchronized (this) {
            commands.add(List.copyOf(command));
            if (command.getLast().equals("-")) {
                // A decoding pass, which writes nothing and changes nothing.
                Files.writeString(log, "pretend ffmpeg\n", StandardCharsets.UTF_8);
                return Optional.of(decodeExit);
            }
            lastWasTolerant = command.contains("ignore_err");
            String source = command.get(command.indexOf("-i") + 1);
            lastSourceAudioTracks = source.endsWith(".mkv") ? mkvAudioTracks : 1;
            lastSourceParts = command.contains("concat")
                    ? (int) Files.readAllLines(Path.of(source), StandardCharsets.UTF_8).stream()
                            .filter(line -> line.startsWith("file ")).count()
                    : 1;
            exit = lastWasTolerant ? 0 : firstExit;
            live = command.contains("tee");
        }
        Files.writeString(log, "pretend ffmpeg\n", StandardCharsets.UTF_8);
        if (!live) {
            if (exit == 0) {
                Files.writeString(Path.of(command.getLast()), "converted", StandardCharsets.UTF_8);
            }
            return Optional.of(exit);
        }
        // Progress first: a reader that sees the playlist sees how far it got.
        long halfway = sourceDuration.toMillis() * 500;
        Files.writeString(directory.resolve(ConversionPlan.LIVE_PROGRESS),
                "out_time_us=" + halfway + "\nprogress=continue\n", StandardCharsets.UTF_8);
        // Segments before the playlist that names them, as ffmpeg writes them:
        // a reader that sees the playlist finds every segment it lists.
        Files.writeString(directory.resolve("init.mp4"), "init", StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("seg00000.m4s"), "segment", StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("seg00001.m4s"), "segment", StandardCharsets.UTF_8);
        Files.writeString(directory.resolve(ConversionPlan.LIVE_PLAYLIST),
                "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:6.0,\nseg00000.m4s\n"
                        + "#EXTINF:6.0,\nseg00001.m4s\n",
                StandardCharsets.UTF_8);
        for (int i = 0; i < command.size() - 1; i++) {
            if (command.get(i).equals("webvtt")) {
                Files.writeString(directory.resolve(command.get(i + 1)), "WEBVTT\n\n", StandardCharsets.UTF_8);
            }
        }
        if (holdLive != null) {
            try {
                // Never the conversion's own hours: a test that fails before
                // letting go would otherwise hang the build until CI gives up.
                if (!holdLive.await(Math.min(timeout.toMillis(), HOLD_AT_MOST.toMillis()), TimeUnit.MILLISECONDS)) {
                    return Optional.empty();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
        if (exit == 0) {
            Files.writeString(directory.resolve(ConversionPlan.LIVE_PLAYLIST), "#EXT-X-ENDLIST\n",
                    StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            Files.write(directory.resolve(ConversionPlan.LIVE_OUTPUT), outputBytes);
        }
        return Optional.of(exit);
    }
}
