package mediacenter.convert;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import mediacenter.convert.Converter.ConversionException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What ffprobe's answer means, which command follows from it, and when its output is accepted. */
class ConversionTest {

    private static Path touch(Path file) throws IOException {
        Files.writeString(file, "original", StandardCharsets.UTF_8);
        return file;
    }

    private static final Path FFMPEG = Path.of("ffmpeg");
    private static final Path IN = Path.of("in.avi");
    private static final Path OUT = Path.of("out.mp4");

    private static MediaProbe probe(String video, String audio) {
        return MediaProbe.of(Optional.ofNullable(video), Optional.ofNullable(audio), "avi",
                Optional.of(Duration.ofMinutes(20)));
    }

    private static String line(List<String> command) {
        return String.join(" ", command);
    }

    @Test
    void readsCodecsContainerAndDurationFromFfprobe() throws Exception {
        MediaProbe probe = MediaProbe.parse("""
                {"streams": [
                   {"codec_type": "video", "codec_name": "mjpeg", "disposition": {"attached_pic": 1}},
                   {"codec_type": "video", "codec_name": "H264", "disposition": {"attached_pic": 0}},
                   {"codec_type": "audio", "codec_name": "ac3"},
                   {"codec_type": "audio", "codec_name": "aac"},
                   {"codec_type": "subtitle", "codec_name": "subrip"}],
                 "format": {"format_name": "matroska,webm", "duration": "1391.014000"}}
                """);

        assertEquals(Optional.of("h264"), probe.videoCodec());
        assertEquals(Optional.of("ac3"), probe.audioCodec());
        assertEquals(Optional.of(Duration.ofMillis(1_391_014)), probe.duration());
        assertTrue(probe.videoIsTvCodec());
        assertFalse(probe.audioIsTvCodec());
        assertFalse(probe.isMp4());
        assertEquals(List.of("ac3", "aac"), probe.audioCodecs());
        assertEquals(1, probe.textSubtitles().size());
    }

    @Test
    void subtitleTracksKeepTheirLanguageAndKind() throws Exception {
        MediaProbe probe = MediaProbe.parse("""
                {"streams": [
                   {"codec_type": "video", "codec_name": "h264"},
                   {"codec_type": "subtitle", "codec_name": "subrip", "tags": {"language": "CZE"}},
                   {"codec_type": "subtitle", "codec_name": "hdmv_pgs_subtitle", "tags": {"language": "eng"}},
                   {"codec_type": "subtitle", "codec_name": "ass", "tags": {"language": "und"}}],
                 "format": {"format_name": "matroska,webm", "duration": "60"}}
                """);

        assertEquals(List.of(
                        new MediaProbe.Subtitle(0, "subrip", Optional.of("cze")),
                        new MediaProbe.Subtitle(1, "hdmv_pgs_subtitle", Optional.of("eng")),
                        new MediaProbe.Subtitle(2, "ass", Optional.empty())),
                probe.subtitles());
        assertEquals(List.of(0, 2), probe.textSubtitles().stream().map(MediaProbe.Subtitle::index).toList());
        assertTrue(probe.hasPictureSubtitles());
    }

    @Test
    void audioIsCopiedOnlyWhenEveryTrackIsAac() throws Exception {
        MediaProbe mixed = new MediaProbe(Optional.of("h264"), List.of("aac", "ac3"), List.of(), "matroska,webm",
                Optional.empty());

        assertFalse(ConversionPlan.forSource(mixed).copyAudio());
        assertEquals("remux: video h264 copied, 2 audio tracks (aac, ac3) -> aac",
                ConversionPlan.forSource(mixed).describe(mixed));
    }

    @Test
    void aFileWithoutVideoHasNone() throws Exception {
        MediaProbe probe = MediaProbe.parse("""
                {"streams": [{"codec_type": "audio", "codec_name": "mp3"}], "format": {"format_name": "mp3"}}
                """);

        assertFalse(probe.hasVideo());
    }

    @Test
    void otherVideoIsTranscodedOnTheGraphicsChip() {
        ConversionPlan plan = ConversionPlan.forSource(probe("mpeg4", "mp3"));

        assertEquals(ConversionPlan.Kind.TRANSCODE, plan.kind());
        assertEquals("ffmpeg -hide_banner -nostdin -y -fflags +genpts -i in.avi -map 0:v:0 -map 0:a? "
                + "-vf format=nv12 -c:v h264_qsv -preset medium -global_quality 22 "
                + "-c:a aac -b:a 160k -ac 2 -movflags +faststart -f mp4 out.mp4",
                line(plan.command(FFMPEG, IN, OUT)));
    }

    @Test
    void h264IsCarriedOverAndOnlyForeignAudioReencoded() {
        ConversionPlan plan = ConversionPlan.forSource(probe("h264", "ac3"));

        assertEquals(ConversionPlan.Kind.REMUX, plan.kind());
        String command = line(plan.command(FFMPEG, IN, OUT));
        assertTrue(command.contains("-c:v copy -tag:v avc1 -c:a aac -b:a 160k -ac 2 -movflags +faststart"), command);
        assertFalse(command.contains("h264_qsv"), command);
    }

    @Test
    void h264WithAacIsOnlyRepackaged() {
        String command = line(ConversionPlan.forSource(probe("h264", "aac")).command(FFMPEG, IN, OUT));

        assertTrue(command.contains("-c:v copy -tag:v avc1 -c:a copy -movflags +faststart"), command);
    }

    @Test
    void hevcIsCarriedOverUnderTheNameTelevisionsExpect() {
        String command = line(ConversionPlan.forSource(probe("hevc", "aac")).command(FFMPEG, IN, OUT));

        assertTrue(command.contains("-c:v copy -tag:v hvc1 -c:a copy"), command);
    }

    @Test
    void theTolerantCommandSkipsErrorsAndEncodesInSoftware() {
        String command = line(ConversionPlan.forSource(probe("mpeg4", "aac")).tolerant().command(FFMPEG, IN, OUT));

        assertEquals("ffmpeg -hide_banner -nostdin -y -err_detect ignore_err -fflags +genpts+discardcorrupt "
                + "-i in.avi -map 0:v:0 -map 0:a? -c:v libx264 -preset veryfast -crf 21 -pix_fmt yuv420p "
                + "-c:a aac -b:a 160k -ac 2 -movflags +faststart -f mp4 out.mp4", command);
    }

    @Test
    void theLiveCommandStreamsWhileItWritesTheFinishedFile() {
        ConversionPlan plan = ConversionPlan.forSource(probe("mpeg4", "mp3"));

        List<String> command = plan.liveCommand(FFMPEG, IN, List.of(new ConversionPlan.SubtitleOutput(1, "Film.cze.vtt")));

        String line = line(command);
        assertTrue(line.startsWith("ffmpeg -hide_banner -nostdin -y -fflags +genpts -i in.avi -progress progress.txt "
                + "-map 0:v:0 -map 0:a? -vf format=nv12 -c:v h264_qsv"), line);
        // The tee muxer cannot ask the encoders for headers; the command must.
        assertTrue(line.contains("-force_key_frames expr:gte(t,n_forced*6) -forced_idr 1 -flags:v +global_header"),
                line);
        assertTrue(line.contains("-c:a aac -b:a 160k -ac 2 -flags:a +global_header -f tee"), line);
        String outputs = command.get(command.indexOf("tee") + 1);
        assertEquals("[f=hls:select=\\'v:0,a:0\\':hls_time=6:hls_playlist_type=event:hls_segment_type=fmp4"
                + ":hls_fmp4_init_filename=init.mp4:hls_segment_filename=seg%05d.m4s]index.m3u8"
                + "|[f=mp4:movflags=+faststart]output.mp4", outputs);
        assertTrue(line.endsWith("-map 0:s:1 -c:s webvtt Film.cze.vtt"), line);
    }

    @Test
    void aRemuxStreamsWithoutTouchingTheVideo() {
        String line = line(ConversionPlan.forSource(probe("h264", "aac")).liveCommand(FFMPEG, IN, List.of()));

        assertTrue(line.contains("-c:v copy -tag:v avc1 -c:a copy -f tee"), line);
        assertFalse(line.contains("global_header"), line);
    }

    @Test
    void durationsAgreeWithinThreeSecondsOrAThousandth() {
        Optional<Duration> twentyMinutes = Optional.of(Duration.ofMinutes(20));
        Optional<Duration> twoHours = Optional.of(Duration.ofHours(2));
        Optional<Duration> tenHours = Optional.of(Duration.ofHours(10));

        assertTrue(Converter.sameDuration(twentyMinutes, Optional.of(Duration.ofMinutes(20).minusSeconds(3))));
        // An episode that lost its closing credits is refused; one percent let it through.
        assertFalse(Converter.sameDuration(twentyMinutes, Optional.of(Duration.ofMinutes(20).minusSeconds(10))));
        assertTrue(Converter.sameDuration(twoHours, Optional.of(Duration.ofHours(2).minusSeconds(7))));
        assertFalse(Converter.sameDuration(twoHours, Optional.of(Duration.ofHours(2).minusSeconds(10))));
        assertTrue(Converter.sameDuration(tenHours, Optional.of(Duration.ofHours(10).minusSeconds(36))));
        assertFalse(Converter.sameDuration(tenHours, Optional.of(Duration.ofHours(10).minusMinutes(5))));
        assertFalse(Converter.sameDuration(twentyMinutes, Optional.empty()));
    }

    @Test
    void aCleanConversionIsAcceptedOnTheFirstAttempt(@TempDir Path dir) throws Exception {
        FakeFfmpeg tools = new FakeFfmpeg();
        Path source = touch(dir.resolve("source.avi"));

        Converter.Result result = new Converter(tools, FFMPEG, Duration.ofMinutes(15))
                .convert(source, tools.probe(source), dir.resolve("output.mp4"));

        assertFalse(result.partial());
        assertEquals(ConversionPlan.Kind.TRANSCODE, result.plan().kind());
        assertEquals(1, tools.commands.size());
        assertTrue(Files.isRegularFile(result.output()));
    }

    @Test
    void aDamagedSourceIsRetriedTolerantlyAndFlaggedPartial(@TempDir Path dir) throws Exception {
        FakeFfmpeg tools = new FakeFfmpeg();
        tools.firstExit = 1;
        tools.tolerantDuration = Duration.ofMinutes(18);
        Path source = touch(dir.resolve("source.avi"));

        Converter.Result result = new Converter(tools, FFMPEG, Duration.ofMinutes(15))
                .convert(source, tools.probe(source), dir.resolve("output.mp4"));

        assertTrue(result.partial());
        assertEquals(ConversionPlan.Kind.TOLERANT, result.plan().kind());
        assertEquals(2, tools.commands.size());
    }

    @Test
    void lessThan85PercentIsNotAccepted(@TempDir Path dir) throws Exception {
        FakeFfmpeg tools = new FakeFfmpeg();
        tools.firstExit = 1;
        tools.tolerantDuration = Duration.ofMinutes(16);
        Path source = touch(dir.resolve("source.avi"));

        Converter converter = new Converter(tools, FFMPEG, Duration.ofMinutes(15));
        assertThrows(ConversionException.class,
                () -> converter.convert(source, tools.probe(source), dir.resolve("output.mp4")));
    }

    @Test
    void subRipBecomesWebVtt() {
        String vtt = SrtToVtt.convert("﻿1\r\n00:00:01,500 --> 00:00:04,000\r\nHello, there\r\n\r\n"
                + "2\r\n00:01:02,345 --> 00:01:05,000\r\nSecond line\r\n");

        assertEquals("WEBVTT\n\n1\n00:00:01.500 --> 00:00:04.000\nHello, there\n\n"
                + "2\n00:01:02.345 --> 00:01:05.000\nSecond line\n", vtt);
    }

    @Test
    void subtitlesThatAreNotUtf8AreReadInTheFallbackCodePage() {
        Charset windows1250 = Charset.forName("windows-1250");
        byte[] czech = "1\n00:00:01,000 --> 00:00:02,000\nPříliš žluťoučký kůň\n".getBytes(windows1250);

        assertTrue(SrtToVtt.convert(czech, windows1250).contains("Příliš žluťoučký kůň"));
        assertTrue(SrtToVtt.convert("1\n00:00:01,000 --> 00:00:02,000\nkůň\n".getBytes(
                StandardCharsets.UTF_8), windows1250).contains("kůň"));
    }
}
