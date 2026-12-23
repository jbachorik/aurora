package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.config.TvSettings;
import mediacenter.convert.ConversionPlan.SubtitleOutput;
import mediacenter.convert.FakeFfmpeg;
import mediacenter.convert.MediaProbe;
import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.media.TvReadiness.Verdict;
import mediacenter.server.Conversions.State;
import mediacenter.server.Conversions.Status;

/** Converting on demand and putting the result in place, with ffmpeg pretended. */
class ConversionsTest {

    @TempDir
    Path temp;

    private Path library;
    private Path work;
    private Path journal;
    private final FakeFfmpeg ffmpeg = new FakeFfmpeg();
    /** Files the television test refuses, by name. */
    private final Set<String> unready = new HashSet<>();
    private long freeSpace = Long.MAX_VALUE;
    private final List<List<Path>> replacedCalls = new ArrayList<>();
    private Conversions conversions;

    @BeforeEach
    void setUp() throws IOException {
        library = Files.createDirectories(temp.resolve("library").resolve("Movies"));
        work = temp.resolve("work");
        journal = temp.resolve("state").resolve("tv-conversions.json");
    }

    @AfterEach
    void tearDown() {
        if (conversions != null) {
            conversions.close();
        }
    }

    private Conversions start(String extra) throws JsonException {
        TvSettings settings = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": %s}],
                 "conversion": {"enabled": true, "workDirectory": %s, "ffmpegPath": "ffmpeg.exe",
                                "excludedFolders": ["camera"], "streamOnlyFolders": ["home"],
                                "minimumFreeSpaceGb": 1 %s}}
                """.formatted(quoted(library.getParent()), quoted(work), extra)), temp.resolve("state"));
        conversions = new Conversions(settings.conversion(), journal, ffmpeg, settings.conversion()::ffmpeg,
                file -> new Verdict(!unready.contains(file.getFileName().toString()), "not ready", Optional.empty()),
                folder -> freeSpace,
                (from, to) -> replacedCalls.add(List.of(from, to)),
                System::currentTimeMillis);
        return conversions;
    }

    private Conversions start() throws JsonException {
        return start("");
    }

    private Path file(String name) throws IOException {
        Path file = library.resolve(name);
        Files.writeString(file, "original " + name, StandardCharsets.UTF_8);
        return file;
    }

    private Status finished(Path source) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            Status status = conversions.status(source).orElseThrow();
            if (status.state() == State.DONE || status.state() == State.FAILED) {
                return status;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("the conversion did not finish");
    }

    @Test
    @DisplayName("an AVI streams while it converts, then the MP4 takes its place and the AVI goes")
    void anAviIsReplacedByAnMp4() throws Exception {
        Path avi = file("Film.avi");
        ffmpeg.holdLive = new CountDownLatch(1);
        start();

        conversions.request(avi, true);
        Status midway = waitFor(avi, status -> status.streaming());
        assertEquals(State.CONVERTING, midway.state());
        assertEquals(0.5, midway.progress(), 0.01);
        assertEquals(Optional.of(Duration.ofMinutes(20)), midway.duration());
        assertTrue(conversions.liveFile(midway.id(), "index.m3u8").isPresent());
        assertTrue(conversions.liveFile(midway.id(), "seg00000.m4s").isPresent());
        assertTrue(Files.exists(avi), "nothing is touched while it converts");

        ffmpeg.holdLive.countDown();
        Status done = finished(avi);

        assertEquals(State.DONE, done.state(), done.reason().orElse(""));
        Path mp4 = library.resolve("Film.mp4");
        assertEquals("converted", Files.readString(mp4));
        assertFalse(Files.exists(avi));
        assertEquals(List.of(List.of(avi, mp4)), replacedCalls);
        assertEquals(Optional.of(mp4), conversions.replacement(avi));
        assertEquals(Optional.of("Film.mp4"), done.resultName());
        assertTrue(conversions.liveFile(done.id(), "index.m3u8").isPresent(), "the stream stays for the viewer");
        assertFalse(Files.exists(work.resolve(done.id()).resolve("output.mp4")));
        assertEquals(List.of(), leftovers());
        assertFalse(Files.readString(journal).contains("Film"));
        // The decoding pass ran on the result.
        assertTrue(ffmpeg.commands.getLast().contains("-xerror"));
    }

    @Test
    @DisplayName("an MP4 the television cannot play is replaced under its own name")
    void anUnreadyMp4IsReplacedInPlace() throws Exception {
        Path mp4 = file("Film.mp4");
        start();

        Status done = convert(mp4);

        assertEquals(State.DONE, done.state(), done.reason().orElse(""));
        assertEquals("converted", Files.readString(mp4));
        assertEquals(List.of(), leftovers());
        assertEquals(Optional.empty(), conversions.replacement(mp4));
        assertEquals(List.of(List.of(mp4, mp4)), replacedCalls);
    }

    @Test
    @DisplayName("every audio track is kept and text subtitles go beside the film as WebVTT")
    void keepsEveryLanguage() throws Exception {
        Path mkv = file("Film.mkv");
        ffmpeg.mkvAudioTracks = 2;
        ffmpeg.mkvSubtitles = List.of("subrip", "subrip");
        start();

        Status done = convert(mkv);

        assertEquals(State.DONE, done.state(), done.reason().orElse(""));
        String command = String.join(" ", ffmpeg.commands.getFirst());
        assertTrue(command.contains("-map 0:a?"), command);
        assertTrue(command.contains("-map 0:s:0 -c:s webvtt sub-0.vtt -map 0:s:1 -c:s webvtt sub-1.vtt"), command);
        assertTrue(Files.exists(library.resolve("Film.ces.vtt")));
        assertTrue(Files.exists(library.resolve("Film.eng.vtt")));
        assertEquals(List.of("sub-0.vtt", "sub-1.vtt"), done.subtitles());
    }

    @Test
    @DisplayName("a result that lost an audio track does not replace anything")
    void aLostAudioTrackKeepsTheOriginal() throws Exception {
        Path mkv = file("Film.mkv");
        ffmpeg.mkvAudioTracks = 2;
        ffmpeg.outputAudioTracks = 1;
        start();

        Status failed = convert(mkv);

        assertEquals(State.FAILED, failed.state());
        assertEquals(Optional.of("the result has 1 audio tracks, the original 2"), failed.reason());
        assertTrue(Files.exists(mkv));
        assertFalse(Files.exists(library.resolve("Film.mp4")));
        assertEquals(List.of(), replacedCalls);
    }

    @Test
    @DisplayName("a result that does not decode cleanly does not replace anything")
    void aDecodingErrorKeepsTheOriginal() throws Exception {
        Path avi = file("Film.avi");
        ffmpeg.decodeExit = 1;
        start();

        Status failed = convert(avi);

        assertEquals(State.FAILED, failed.state());
        assertTrue(failed.reason().orElseThrow().startsWith("the result does not decode cleanly"), failed.reason().get());
        assertTrue(Files.exists(avi));
        assertFalse(Files.exists(library.resolve("Film.mp4")));
    }

    @Test
    @DisplayName("the decoding pass can be switched off")
    void theDecodingPassIsOptional() throws Exception {
        Path avi = file("Film.avi");
        ffmpeg.decodeExit = 1;
        start(", \"verifyDecode\": false");

        assertEquals(State.DONE, convert(avi).state());
        assertFalse(ffmpeg.commands.stream().anyMatch(command -> command.contains("-xerror")));
    }

    @Test
    @DisplayName("ffmpeg failing, or a result the television test refuses, leaves the original alone")
    void failuresLeaveTheOriginal() throws Exception {
        Path avi = file("Film.avi");
        Path other = file("Other.avi");
        start();

        ffmpeg.firstExit = 1;
        Status ffmpegFailed = convert(avi);
        ffmpeg.firstExit = 0;
        unready.add("output.mp4");
        Status refused = convert(other);

        assertEquals(State.FAILED, ffmpegFailed.state());
        assertTrue(ffmpegFailed.reason().orElseThrow().startsWith("ffmpeg failed"));
        assertEquals(State.FAILED, refused.state());
        assertEquals(Optional.of("the result would not play on the television: not ready"), refused.reason());
        assertTrue(Files.exists(avi));
        assertTrue(Files.exists(other));
        assertEquals(List.of("Film.avi", "Other.avi"), names());
    }

    @Test
    @DisplayName("a failed conversion is tried again when asked again")
    void aFailureIsRetriedOnRequest() throws Exception {
        Path avi = file("Film.avi");
        ffmpeg.firstExit = 1;
        start();
        assertEquals(State.FAILED, convert(avi).state());

        ffmpeg.firstExit = 0;

        assertEquals(State.DONE, convert(avi).state());
    }

    @Test
    @DisplayName("a copy on the share that does not read back is taken away again")
    void aBadCopyOnTheShareIsUndone() throws Exception {
        Path mp4 = file("Film.mp4");
        start();
        // The original is unready under this name, and so is what lands there.
        unready.add("Film.mp4");

        Status failed = convert(mp4);

        assertEquals(State.FAILED, failed.state());
        assertEquals(Optional.of("the copy on the share did not read back as it should"), failed.reason());
        assertEquals("original Film.mp4", Files.readString(mp4));
        assertEquals(List.of(), leftovers());
    }

    @Test
    @DisplayName("picture subtitles are streamed but the original is kept, because an MP4 cannot carry them")
    void pictureSubtitlesKeepTheOriginal() throws Exception {
        Path mkv = file("Film.mkv");
        ffmpeg.mkvSubtitles = List.of("hdmv_pgs_subtitle");
        start();

        Status kept = convert(mkv);

        assertEquals(State.FAILED, kept.state());
        assertTrue(kept.reason().orElseThrow().contains("picture subtitles"));
        assertTrue(Files.exists(mkv));
        assertTrue(kept.streaming());
    }

    @Test
    @DisplayName("nothing starts without room for the result and the margin")
    void refusesWithoutFreeSpace() throws Exception {
        Path avi = file("Film.avi");
        freeSpace = 512L * 1024 * 1024;
        start();

        Status refused = convert(avi);

        assertEquals(State.FAILED, refused.state());
        assertTrue(refused.reason().orElseThrow().startsWith("not enough free space"), refused.reason().get());
        assertEquals(List.of(), ffmpeg.commands);
    }

    @Test
    @DisplayName("an MP4 already beside the original is never overwritten")
    void neverOverwritesAnotherFile() throws Exception {
        Path avi = file("Film.avi");
        Path existing = file("Film.mp4");
        start();

        Status refused = convert(avi);

        assertEquals(State.FAILED, refused.state());
        assertEquals("original Film.mp4", Files.readString(existing));
        assertTrue(Files.exists(avi));
    }

    @Test
    @DisplayName("SubRip files beside the original get a WebVTT twin; the SubRip files stay")
    void subRipBesideIsConverted() throws Exception {
        Path avi = file("Film.avi");
        Files.writeString(library.resolve("Film.cs.srt"), "1\n00:00:01,000 --> 00:00:02,000\nAhoj\n");
        start();

        assertEquals(State.DONE, convert(avi).state());

        assertTrue(Files.readString(library.resolve("Film.cs.vtt")).startsWith("WEBVTT"));
        assertTrue(Files.exists(library.resolve("Film.cs.srt")));
    }

    @Test
    @DisplayName("switched off, outside the library's convertible folders or not a video: never")
    void whatMayBeConverted() throws Exception {
        start();

        assertTrue(conversions.allows("Movies/Film.avi", "Film.avi"));
        assertFalse(conversions.allows("camera/2019/clip.mts", "clip.mts"));
        assertTrue(conversions.allows("home/2019/clip.mts", "clip.mts"));
        assertFalse(conversions.replaces("home/2019/clip.mts"));
        assertTrue(conversions.replaces("Movies/Film.avi"));
        assertFalse(conversions.allows("Movies/notes.txt", "notes.txt"));
        conversions.close();

        TvSettings off = TvSettings.fromJson(Json.parseObject("""
                {"mediaRoots": [{"path": "a"}], "ingest": {"ffmpegPath": "ffmpeg.exe"}}
                """), temp);
        conversions = new Conversions(off.conversion(), journal, ffmpeg, (from, to) -> { });
        assertFalse(conversions.allows("Movies/Film.avi", "Film.avi"));
    }

    @Test
    @DisplayName("a live stream hands out only its own files")
    void liveFilesStayInTheirFolder() throws Exception {
        Path avi = file("Film.avi");
        start();
        Status done = convert(avi);

        assertTrue(conversions.liveFile(done.id(), "index.m3u8").isPresent());
        assertFalse(conversions.liveFile(done.id(), "..").isPresent());
        assertFalse(conversions.liveFile(done.id(), "../tv-conversions.json").isPresent());
        assertFalse(conversions.liveFile("0000000000000000", "index.m3u8").isPresent());
    }

    @Test
    @DisplayName("subtitle files are named by language and never take a name already used")
    void subtitleNames() {
        MediaProbe probe = new MediaProbe(Optional.of("h264"), List.of("aac"), List.of(
                new MediaProbe.Subtitle(0, "subrip", Optional.of("cze")),
                new MediaProbe.Subtitle(1, "subrip", Optional.of("cze")),
                new MediaProbe.Subtitle(2, "hdmv_pgs_subtitle", Optional.of("eng")),
                new MediaProbe.Subtitle(3, "ass", Optional.empty()),
                new MediaProbe.Subtitle(4, "subrip", Optional.of("chi_sim"))),
                "matroska,webm", Optional.empty());

        List<SubtitleOutput> outputs = Conversions.subtitleOutputs(probe, "Film", Set.of("film.vtt"));

        assertEquals(List.of(
                new SubtitleOutput(0, "Film.cze.vtt"),
                new SubtitleOutput(1, "Film.cze-s2.vtt"),
                new SubtitleOutput(3, "Film.und-s2.vtt"),
                new SubtitleOutput(4, "Film.und-s3.vtt")), outputs);
    }

    @Test
    @DisplayName("a live playlist is offered once it lists enough to start playing")
    void aPlaylistIsOfferedOnceItHasSegments() throws IOException {
        Path playlist = temp.resolve("index.m3u8");
        assertFalse(Conversions.playable(playlist));
        Files.writeString(playlist, "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-MAP:URI=\"init.mp4\"\n");
        assertFalse(Conversions.playable(playlist));
        Files.writeString(playlist, "#EXTINF:6.0,\nseg00000.m4s\n", StandardOpenOption.APPEND);
        assertFalse(Conversions.playable(playlist));
        Files.writeString(playlist, "#EXTINF:6.0,\nseg00001.m4s\n", StandardOpenOption.APPEND);
        assertTrue(Conversions.playable(playlist));
    }

    @Test
    @DisplayName("a stream-only video is converted to watch and the original is left exactly as it was")
    void streamOnlyLeavesTheOriginal() throws Exception {
        Path mkv = file("Clip.mkv");
        ffmpeg.mkvSubtitles = List.of("subrip", "hdmv_pgs_subtitle");
        ffmpeg.decodeExit = 1;
        start();

        Status done = convert(mkv, false);

        assertEquals(State.DONE, done.state(), done.reason().orElse(""));
        assertEquals(List.of("Clip.mkv"), names(), "nothing is written beside it");
        assertEquals("original Clip.mkv", Files.readString(mkv));
        assertEquals(List.of(), replacedCalls);
        assertEquals(Optional.empty(), done.resultName());
        assertEquals(Optional.of("output.mp4"), done.watchFile());
        assertTrue(conversions.liveFile(done.id(), "output.mp4").isPresent(), "the finished file is played from here");
        assertTrue(conversions.liveFile(done.id(), "sub-0.vtt").isPresent());
        assertFalse(ffmpeg.commands.stream().anyMatch(command -> command.contains("-xerror")), "no checks");
        assertFalse(Files.exists(journal) && Files.readString(journal).contains("Clip"));
    }

    @Test
    @DisplayName("a stream-only result that has been cleared away is converted again when asked")
    void aClearedStreamOnlyResultIsMadeAgain() throws Exception {
        Path mov = file("Clip.avi");
        start();
        Status first = convert(mov, false);
        Files.delete(work.resolve(first.id()).resolve("output.mp4"));

        Status asked = conversions.request(mov, false);

        assertTrue(asked.state() != State.DONE || asked.watchFile().isPresent());
        assertEquals(State.DONE, finished(mov).state());
        assertEquals(2, ffmpeg.commands.stream().filter(command -> command.contains("tee")).count());
    }

    @Test
    @DisplayName("a stream-only conversion needs room only in the work folder")
    void streamOnlyNeedsRoomOnlyLocally() throws Exception {
        Path avi = file("Clip.avi");
        freeSpace = 4;
        start();

        Status refused = convert(avi, false);

        assertEquals(State.FAILED, refused.state());
        assertTrue(refused.reason().orElseThrow().startsWith("not enough free space in the work folder"));
    }

    // -- a server stopped half-way -------------------------------------------------------

    @Test
    @DisplayName("a swap left with the new file in place is finished: the original goes")
    void recoveryFinishesACompleteSwap() throws Exception {
        Path avi = file("Film.avi");
        Path mp4 = file("Film.mp4");
        writeJournal(avi, mp4, null);

        start();

        assertFalse(Files.exists(avi));
        assertTrue(Files.exists(mp4));
        assertEquals(List.of(List.of(avi, mp4)), replacedCalls);
        assertFalse(Files.readString(journal).contains("Film"));
    }

    @Test
    @DisplayName("a swap left with the original aside and a broken new file is undone")
    void recoveryUndoesAnIncompleteSwap() throws Exception {
        Path mp4 = file("Film.mp4");
        Path aside = file("Film.mp4" + Conversions.ASIDE_SUFFIX);
        Files.writeString(mp4, "half a copy");
        Path part = file("Film.mp4" + Conversions.PART_SUFFIX);
        unready.add("Film.mp4");
        writeJournal(mp4, mp4, aside);

        start();

        assertEquals("original Film.mp4.aurora-old", Files.readString(mp4));
        assertFalse(Files.exists(aside));
        assertFalse(Files.exists(part));
        assertEquals(List.of(), replacedCalls);
    }

    @Test
    @DisplayName("a new file that will not read back is never deleted once it is the only copy")
    void recoveryKeepsTheOnlyCopy() throws Exception {
        Path avi = library.resolve("Film.avi");
        Path mp4 = file("Film.mp4");
        unready.add("Film.mp4");
        writeJournal(avi, mp4, null);

        start();

        assertTrue(Files.exists(mp4));
    }

    @Test
    @DisplayName("half-finished work from before a restart is cleared away")
    void startingClearsTheWorkFolder() throws Exception {
        Path stale = Files.createDirectories(work.resolve("0123456789abcdef"));
        Files.writeString(stale.resolve("seg00000.m4s"), "old");
        Path unrelated = Files.createDirectories(work.resolve("keep-me"));

        start();

        assertFalse(Files.exists(stale));
        assertTrue(Files.exists(unrelated));
    }

    // -- helpers -------------------------------------------------------------------------

    @Test
    @DisplayName("a film in parts is read as one and becomes one file; every part goes once it is in place")
    void aFilmInPartsBecomesOneFile() throws Exception {
        Path first = file("Film.2011.cd1.avi");
        Path second = file("Film.2011.cd2.avi");
        start();

        conversions.request(List.of(first, second), true);
        Status done = finished(first);

        assertEquals(State.DONE, done.state(), done.reason().orElse(""));
        assertEquals(Optional.of(Duration.ofMinutes(40)), done.duration(), "as long as the parts together");
        Path joined = library.resolve("Film.2011.mp4");
        assertEquals("converted", Files.readString(joined));
        assertEquals(List.of("Film.2011.mp4"), names());
        assertEquals(List.of(List.of(first, joined)), replacedCalls, "the first part's place and marks move");
        assertEquals(Optional.of(joined), conversions.replacement(second));
        List<String> command = ffmpeg.commands.getFirst();
        assertEquals("concat", command.get(command.indexOf("-i") - 3));
        String list = Files.readString(work.resolve(done.id()).resolve("parts.txt"));
        assertTrue(list.indexOf("cd1.avi") > 0 && list.indexOf("cd2.avi") > list.indexOf("cd1.avi"), list);
        assertFalse(Files.readString(journal).contains("Film"));
    }

    @Test
    @DisplayName("a film whose part cannot be read keeps every part")
    void aMissingPartKeepsTheParts() throws Exception {
        Path first = file("Film.cd1.avi");
        Path second = library.resolve("Film.cd2.avi");
        start();

        conversions.request(List.of(first, second), true);
        Status failed = finished(first);

        assertEquals(State.FAILED, failed.state());
        assertEquals(List.of("Film.cd1.avi"), names());
        assertEquals(List.of(), replacedCalls);
    }

    @Test
    @DisplayName("a joined film swapped half-way is finished on the next start, its other parts deleted too")
    void recoveryFinishesAJoinedFilm() throws Exception {
        Path first = file("Film.cd1.avi");
        Path second = file("Film.cd2.avi");
        Path joined = file("Film.mp4");
        Files.createDirectories(journal.getParent());
        Files.writeString(journal, """
                {"swaps": [{"source": %s, "target": %s, "aside": null, "others": [%s]}]}
                """.formatted(quoted(first), quoted(joined), quoted(second)));

        start();

        assertEquals(List.of("Film.mp4"), names());
        assertEquals(List.of(List.of(first, joined)), replacedCalls);
        assertFalse(Files.readString(journal).contains("Film"));
    }

    @Test
    @DisplayName("the joined file is named for the film, or for its folder where the parts are only parts")
    void joinedNames() {
        assertEquals("Going.Postal.HDTV.mp4", Conversions.joinedName(List.of(
                library.resolve("Going.Postal.Part1.HDTV.avi"), library.resolve("Going.Postal.Part2.HDTV.avi"))));
        assertEquals("Movies.mp4", Conversions.joinedName(List.of(library.resolve("Part 1.avi"),
                library.resolve("Part 2.avi"))));
    }

    private Status convert(Path source) throws InterruptedException {
        return convert(source, true);
    }

    private Status convert(Path source, boolean replace) throws InterruptedException {
        conversions.request(source, replace);
        return finished(source);
    }

    private Status waitFor(Path source, Predicate<Status> condition) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            Optional<Status> status = conversions.status(source);
            if (status.isPresent() && condition.test(status.get())) {
                return status.get();
            }
            Thread.sleep(10);
        }
        throw new AssertionError("never happened");
    }

    private void writeJournal(Path source, Path target, Path aside) throws IOException {
        Files.createDirectories(journal.getParent());
        Files.writeString(journal, """
                {"swaps": [{"source": %s, "target": %s, "aside": %s}]}
                """.formatted(quoted(source), quoted(target), aside == null ? "null" : quoted(aside)));
    }

    /** Files of the swap's own making left on the share. */
    private List<String> leftovers() throws IOException {
        return names().stream()
                .filter(name -> name.endsWith(Conversions.PART_SUFFIX) || name.endsWith(Conversions.ASIDE_SUFFIX))
                .toList();
    }

    private List<String> names() throws IOException {
        try (Stream<Path> files = Files.list(library)) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private static String quoted(Path path) {
        return "\"" + path.toString().replace("\\", "\\\\") + "\"";
    }
}
