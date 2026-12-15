package mediacenter.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import mediacenter.convert.FakeFfmpeg;
import mediacenter.ingest.CategoryAdvisor.Advice;
import mediacenter.ingest.Ingestor.Summary;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Whole runs against a made-up library and download folder, with ffmpeg pretended. */
class IngestorTest {

    @TempDir
    Path temp;

    private IngestFixture fixture;
    private final FakeFfmpeg tools = new FakeFfmpeg();
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();

    @BeforeEach
    void setUp() throws IOException {
        fixture = new IngestFixture(temp);
    }

    private Ingestor ingestor(boolean dryRun) throws IOException {
        CategoryAdvisor advisor = (identification, fileName, categories) ->
                Optional.of(new Advice("Movies/Comedy", fileName.startsWith("Unclear") ? 0.3 : 0.9));
        return new Ingestor(
                fixture.settings,
                Ledger.open(fixture.ledgerFile()),
                tools,
                new Identifier(Optional.empty(), Optional.empty()),
                Optional.of(advisor),
                Clock.fixed(IngestFixture.NOW, ZoneOffset.UTC),
                new PrintStream(printed, true, StandardCharsets.UTF_8),
                dryRun);
    }

    private String output() {
        return printed.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** Every file under the fixture, relative and sorted — the whole observable state. */
    private List<String> everything() throws IOException {
        try (Stream<Path> files = Files.walk(temp)) {
            return files.filter(Files::isRegularFile)
                    .map(file -> temp.relativize(file).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
    }

    @Test
    void aDryRunPrintsThePlanAndTouchesNothing() throws IOException {
        Path episode = IngestFixture.touch(fixture.downloads.resolve("The.Lamplighters.S01E04.DVDRip.avi"));
        Path film = IngestFixture.touch(fixture.downloads.resolve("Ace.Ventura.1994/Ace.Ventura.1994.mkv"));
        IngestFixture.touch(fixture.downloads.resolve("Ace.Ventura.1994/Ace.Ventura.1994.srt"));
        List<String> before = everything();

        Summary summary = ingestor(true).ingestWatchedFolders();

        assertEquals(new Summary(0, 0, 0, 0, 2), summary);
        assertEquals(before, everything(), "a dry run creates, moves and removes nothing");
        assertTrue(tools.commands.isEmpty(), "a dry run never starts ffmpeg");
        Path library = fixture.library;
        assertEquals(String.join("\n",
                film.toString(),
                "  identified:  film \"Ace Ventura\" (1994)  [file name, not confirmed]",
                "  destination: " + library.resolve("Movies/Comedy/Ace.Ventura.1994.mp4")
                        + "  (category \"Movies/Comedy\" (confidence 0.90))",
                "  conversion:  remux: video h264 copied, audio ac3 -> aac, 0:20:00",
                "  subtitles:   Ace.Ventura.1994.srt -> Ace.Ventura.1994.vtt",
                "  original:    -> " + fixture.downloads.resolve("_ingested/Ace.Ventura.1994/Ace.Ventura.1994.mkv"),
                episode.toString(),
                "  identified:  series \"The Lamplighters\" S01E04  [file name, not confirmed]",
                "  destination: "
                        + library.resolve("Series/Animation/The Lamplighters/Season 01/The.Lamplighters.S01E04.DVDRip.mp4")
                        + "  (existing series folder \"The Lamplighters\")",
                "  conversion:  transcode: video mpeg4 -> h264 (QuickSync), audio mp3 -> aac, 0:20:00",
                "  original:    -> " + fixture.downloads.resolve("_ingested/The.Lamplighters.S01E04.DVDRip.avi"),
                ""), output());
    }

    @Test
    void aRunFilesTheConvertedFileAndPutsTheOriginalAside() throws IOException {
        IngestFixture.touch(fixture.downloads.resolve("The.Lamplighters.S01E04.DVDRip.avi"));
        IngestFixture.touch(fixture.downloads.resolve("Ace.Ventura.1994/Ace.Ventura.1994.mkv"));
        IngestFixture.touch(fixture.downloads.resolve("Ace.Ventura.1994/Ace.Ventura.1994.en.srt"));
        IngestFixture.touch(fixture.downloads.resolve("Unclear.Thing.mkv"));

        Summary summary = ingestor(false).ingestWatchedFolders();

        assertEquals(new Summary(3, 0, 0, 0, 0), summary);
        assertEquals(List.of(
                "downloads/_ingested/Ace.Ventura.1994/Ace.Ventura.1994.en.srt",
                "downloads/_ingested/Ace.Ventura.1994/Ace.Ventura.1994.mkv",
                "downloads/_ingested/The.Lamplighters.S01E04.DVDRip.avi",
                "downloads/_ingested/Unclear.Thing.mkv",
                "state/ledger.json",
                "video/Movies/Comedy/Ace.Ventura.1994.en.vtt",
                "video/Movies/Comedy/Ace.Ventura.1994.mp4",
                "video/Series/Aardvark Lane 2/Aardvark Lane 201.avi",
                "video/Series/Animation/The Lamplighters/Season 01/The.Lamplighters.S01E04.DVDRip.mp4",
                "video/_inbox/Unclear.Thing.mp4"), everything());
        assertEquals("converted", Files.readString(fixture.library.resolve("Movies/Comedy/Ace.Ventura.1994.mp4")));
        assertEquals("original Ace.Ventura.1994.mkv", Files.readString(
                fixture.downloads.resolve("_ingested/Ace.Ventura.1994/Ace.Ventura.1994.mkv")),
                "the original is moved, never rewritten");
        assertTrue(tools.commands.getFirst().get(tools.commands.getFirst().indexOf("-i") + 1)
                .startsWith(fixture.work.toString()), "ffmpeg reads the local copy, not the share");
    }

    @Test
    void nothingIsIngestedTwice() throws IOException {
        IngestFixture.touch(fixture.downloads.resolve("The.Lamplighters.S01E04.DVDRip.avi"));
        ingestor(false).ingestWatchedFolders();
        List<String> after = everything();
        int commands = tools.commands.size();

        // The same download turns up again under its old name: the ledger knows it.
        Files.move(fixture.downloads.resolve("_ingested/The.Lamplighters.S01E04.DVDRip.avi"),
                fixture.downloads.resolve("The.Lamplighters.S01E04.DVDRip.avi"));
        Summary again = ingestor(false).ingestWatchedFolders();

        assertEquals(new Summary(0, 0, 0, 1, 0), again);
        assertEquals(commands, tools.commands.size());
        assertEquals(after.size(), everything().size());
        assertEquals(1, Ledger.open(fixture.ledgerFile()).entries().size());
    }

    @Test
    void theLedgerSurvivesBeingWrittenAndRead() throws IOException {
        IngestFixture.touch(fixture.downloads.resolve("The.Lamplighters.S01E04.DVDRip.avi"));
        ingestor(false).ingestWatchedFolders();

        Ledger.Entry entry = Ledger.open(fixture.ledgerFile()).entries().getFirst();

        assertEquals(fixture.downloads.resolve("The.Lamplighters.S01E04.DVDRip.avi"), entry.source());
        assertEquals(Ledger.Status.DONE, entry.status());
        assertEquals(Optional.of(fixture.library.resolve(
                "Series/Animation/The Lamplighters/Season 01/The.Lamplighters.S01E04.DVDRip.mp4")), entry.destination());
        assertFalse(entry.originalPending());
        assertEquals(IngestFixture.NOW, entry.at());
    }

    @Test
    void aLedgerThatCannotBeReadStopsTheRunInsteadOfStartingOver() throws IOException {
        Files.createDirectories(fixture.ledgerFile().getParent());
        Files.writeString(fixture.ledgerFile(), "{ not json");

        assertThrows(IOException.class, () -> Ledger.open(fixture.ledgerFile()));
        assertEquals("{ not json", Files.readString(fixture.ledgerFile()), "and it is left as it is");
    }

    @Test
    void unfinishedDownloadsAndThingsThatAreNotFilmsAreLeftAlone() throws IOException {
        IngestFixture.touch(fixture.downloads.resolve("Film.2020.mkv.part"));
        IngestFixture.touch(fixture.downloads.resolve("Film.2021.mkv.!qB"));
        IngestFixture.touch(fixture.downloads.resolve("Film.2022.mkv.crdownload"));
        IngestFixture.touch(fixture.downloads.resolve("Some.Game/setup.exe"));
        IngestFixture.touch(fixture.downloads.resolve("Film.2023/sample.mkv"));
        IngestFixture.touch(fixture.downloads.resolve("_ingested/Old.Film.avi"));
        Path fresh = IngestFixture.touch(fixture.downloads.resolve("Still.Coming.2024.mkv"));
        Files.setLastModifiedTime(fresh, FileTime.from(IngestFixture.NOW.minusSeconds(60)));
        List<String> before = everything();

        Summary first = ingestor(false).ingestWatchedFolders();
        Summary second = ingestor(false).ingestWatchedFolders();

        assertEquals(new Summary(0, 0, 0, 1, 0), first);
        assertEquals(new Summary(0, 0, 0, 1, 0), second);
        assertTrue(tools.commands.isEmpty());
        assertEquals(Stream.concat(before.stream(), Stream.of("state/ledger.json")).sorted().toList(), everything());
        assertEquals(1, count(output(), "No video in " + fixture.downloads.resolve("Some.Game")),
                "a folder without video is mentioned once, not on every run");
        assertTrue(output().contains("not finished yet"));
    }

    @Test
    void anOriginalThatCannotBeMovedIsOwedAndMovedLater() throws IOException {
        IngestFixture.touch(fixture.downloads.resolve("The.Lamplighters.S01E04.DVDRip.avi"));
        // Something is in the way of the move, as a lock would be.
        Path blocker = IngestFixture.touch(fixture.downloads.resolve("_ingested/The.Lamplighters.S01E04.DVDRip.avi"));

        ingestor(false).ingestWatchedFolders();

        Ledger.Entry owed = Ledger.open(fixture.ledgerFile()).entries().getFirst();
        assertTrue(owed.originalPending());
        assertTrue(Files.exists(fixture.downloads.resolve("The.Lamplighters.S01E04.DVDRip.avi")));
        assertEquals("original The.Lamplighters.S01E04.DVDRip.avi", Files.readString(blocker), "nothing is overwritten");

        Files.move(blocker, temp.resolve("out-of-the-way.avi"));
        ingestor(false).ingestWatchedFolders();

        assertFalse(Ledger.open(fixture.ledgerFile()).entries().getFirst().originalPending());
        assertTrue(Files.exists(blocker));
        assertFalse(Files.exists(fixture.downloads.resolve("The.Lamplighters.S01E04.DVDRip.avi")));
        assertEquals(1, tools.commands.size(), "the film is not converted again for it");
    }

    @Test
    void anExistingDestinationIsLeftAlone() throws IOException {
        IngestFixture.touch(fixture.downloads.resolve("The.Lamplighters.S01E04.avi"));
        Path existing = IngestFixture.touch(
                fixture.library.resolve("Series/Animation/The Lamplighters/Season 01/The.Lamplighters.S01E04.mp4"));

        Summary summary = ingestor(false).ingestWatchedFolders();

        assertEquals(new Summary(0, 0, 0, 1, 0), summary);
        assertEquals("original The.Lamplighters.S01E04.mp4", Files.readString(existing));
        assertTrue(Files.exists(fixture.downloads.resolve("The.Lamplighters.S01E04.avi")));
    }

    @Test
    void aDamagedSourceIsFiledAndMarkedPartial() throws IOException {
        IngestFixture.touch(fixture.downloads.resolve("The.Lamplighters.S01E04.avi"));
        tools.firstExit = 1;
        tools.tolerantDuration = tools.sourceDuration.multipliedBy(9).dividedBy(10);

        Summary summary = ingestor(false).ingestWatchedFolders();

        assertEquals(new Summary(0, 1, 0, 0, 0), summary);
        assertEquals(Ledger.Status.PARTIAL, Ledger.open(fixture.ledgerFile()).entries().getFirst().status());
    }

    @Test
    void aSourceThatWillNotConvertStaysWhereItIsAndIsTriedOnlySoOften() throws IOException {
        Path source = IngestFixture.touch(fixture.downloads.resolve("The.Lamplighters.S01E04.avi"));
        tools.firstExit = 1;
        tools.tolerantDuration = tools.sourceDuration.dividedBy(2);

        for (int run = 0; run < Ledger.MAX_ATTEMPTS + 2; run++) {
            ingestor(false).ingestWatchedFolders();
        }

        assertTrue(Files.exists(source));
        assertEquals(Ledger.MAX_ATTEMPTS * 2, tools.commands.size());
        assertEquals(List.of("downloads/The.Lamplighters.S01E04.avi", "state/ledger.json",
                "video/Series/Aardvark Lane 2/Aardvark Lane 201.avi"), everything(), "no work files are left behind");
    }

    @Test
    void inPlaceConvertsBesideTheOriginalAndKeepsTheOriginalUnderOriginals() throws IOException {
        Path film = IngestFixture.touch(fixture.library.resolve("Movies/Comedy/BlowDry.avi"));
        IngestFixture.touch(fixture.library.resolve("Movies/Comedy/BlowDry.srt"));
        IngestFixture.touch(fixture.library.resolve("Movies/Action/Other.avi"));

        Summary planned = ingestor(true).convertInPlace(fixture.library.resolve("Movies/Comedy"));
        assertEquals(new Summary(0, 0, 0, 0, 1), planned);
        assertTrue(Files.exists(film), "the dry run leaves it");
        assertTrue(output().contains("  original:    -> " + fixture.library.resolve("_originals/Movies/Comedy/BlowDry.avi")));

        Summary summary = ingestor(false).convertInPlace(fixture.library.resolve("Movies/Comedy"));

        assertEquals(new Summary(1, 0, 0, 0, 0), summary);
        assertEquals(List.of(
                "state/ledger.json",
                "video/Movies/Action/Other.avi",
                "video/Movies/Comedy/BlowDry.mp4",
                "video/Movies/Comedy/BlowDry.srt",
                "video/Movies/Comedy/BlowDry.vtt",
                "video/Series/Aardvark Lane 2/Aardvark Lane 201.avi",
                "video/_originals/Movies/Comedy/BlowDry.avi"), everything());
        assertEquals("original BlowDry.avi",
                Files.readString(fixture.library.resolve("_originals/Movies/Comedy/BlowDry.avi")));
    }

    @Test
    void inPlaceGivesAnUnreadyMp4ItsOwnNameBack() throws IOException {
        IngestFixture.touch(fixture.library.resolve("Movies/Comedy/Old.mp4"));

        Summary summary = ingestor(false).convertInPlace(fixture.library.resolve("Movies/Comedy"));

        assertEquals(new Summary(1, 0, 0, 0, 0), summary);
        assertEquals("converted", Files.readString(fixture.library.resolve("Movies/Comedy/Old.mp4")));
        assertEquals("original Old.mp4",
                Files.readString(fixture.library.resolve("_originals/Movies/Comedy/Old.mp4")));
    }

    @Test
    void inPlaceRefusesFoldersOutsideTheLibraryAndIngestRefusesLibraryFiles() throws IOException {
        Path download = IngestFixture.touch(fixture.downloads.resolve("Film.2020.avi"));
        Path libraryFile = IngestFixture.touch(fixture.library.resolve("Movies/Comedy/BlowDry.avi"));

        assertEquals(new Summary(0, 0, 0, 0, 0), ingestor(false).convertInPlace(fixture.downloads));
        assertEquals(new Summary(0, 0, 0, 0, 0), ingestor(false).ingestPaths(List.of(libraryFile)));

        assertTrue(Files.exists(download));
        assertTrue(Files.exists(libraryFile));
        assertTrue(tools.commands.isEmpty());
        // A dry run may look at library files: it is how a plan for them is shown.
        assertEquals(new Summary(0, 0, 0, 0, 1), ingestor(true).ingestPaths(List.of(libraryFile)));
    }

    @Test
    void theCommandLineIsRead() {
        IngestMain.Arguments arguments = IngestMain.Arguments.parse(
                new String[] {"--config", "tv.json", "--dry-run", "a.avi", "b"});

        assertEquals(Optional.of(Path.of("tv.json")), arguments.config());
        assertTrue(arguments.dryRun());
        assertEquals(List.of(Path.of("a.avi"), Path.of("b")), arguments.paths());
        assertThrows(IllegalArgumentException.class,
                () -> IngestMain.Arguments.parse(new String[] {"--in-place", "x", "--watch"}));
        assertThrows(IllegalArgumentException.class, () -> IngestMain.Arguments.parse(new String[] {"--nonsense"}));
    }

    private static int count(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) {
            count++;
        }
        return count;
    }
}
