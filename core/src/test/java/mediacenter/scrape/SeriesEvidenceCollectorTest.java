package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SeriesEvidenceCollectorTest {

    private final SeriesEvidenceCollector collector = new SeriesEvidenceCollector();

    @Test
    @DisplayName("season folders are counted season by season")
    void readsSeasonFolders(@TempDir Path temp) throws IOException {
        Path series = Files.createDirectory(temp.resolve("Breaking Bad"));
        Path seasonOne = Files.createDirectory(series.resolve("Season 1"));
        Path seasonTwo = Files.createDirectory(series.resolve("S02"));
        Files.createFile(seasonOne.resolve("Breaking.Bad.S01E01.mkv"));
        Files.createFile(seasonOne.resolve("Breaking.Bad.S01E02.mkv"));
        Files.createFile(seasonTwo.resolve("Breaking.Bad.S02E01.mkv"));
        // Neither a video nor a folder; must not count as an episode.
        Files.createFile(seasonOne.resolve("poster.jpg"));

        SeriesEvidence evidence = collector.collect(series).orElseThrow();

        assertEquals("Breaking Bad", evidence.folderName());
        assertEquals(Map.of(1, 2, 2, 1), evidence.episodesPerSeason());
        assertEquals(3, evidence.totalEpisodes());
        assertTrue(evidence.sampleEpisodeNames().contains("Breaking.Bad.S01E01.mkv"));
    }

    @Test
    @DisplayName("the folders inside are kept by name: seasons apart from the rest, extras left out")
    void keepsTheFoldersInside(@TempDir Path temp) throws IOException {
        Path shelf = Files.createDirectory(temp.resolve("Animated"));
        Path druzya = Files.createDirectory(shelf.resolve("Lesnye.druzya.S01-16.1969-1986.RUS.BDRip"));
        Files.createFile(druzya.resolve("Lesnye.druzya.S01.avi"));
        Files.createFile(druzya.resolve("Lesnye.druzya.S02.avi"));
        Files.createDirectories(shelf.resolve("Orbit Street").resolve("Season 1"));
        Files.createDirectory(shelf.resolve("The Lamplighters"));
        Files.createDirectory(shelf.resolve("Extras"));

        SeriesEvidence evidence = collector.collect(shelf).orElseThrow();

        assertEquals(java.util.List.of("Lesnye.druzya.S01-16.1969-1986.RUS.BDRip"), evidence.seasonFolders());
        assertEquals(java.util.List.of("Orbit Street", "The Lamplighters"), evidence.otherFolders());
    }

    @Test
    @DisplayName("a flat folder's seasons come from the episode tags themselves")
    void readsFlatTaggedEpisodes(@TempDir Path temp) throws IOException {
        Path series = Files.createDirectory(temp.resolve("Chernobyl.2019.1080p"));
        Files.createFile(series.resolve("Chernobyl.S01E01.mkv"));
        Files.createFile(series.resolve("Chernobyl.S01E02.mkv"));
        Files.createFile(series.resolve("Chernobyl.S02E01.mkv"));

        SeriesEvidence evidence = collector.collect(series).orElseThrow();

        assertEquals(Map.of(1, 2, 2, 1), evidence.episodesPerSeason());
    }

    @Test
    @DisplayName("episodes whose names open with the tag itself still count")
    void readsTagFirstEpisodes(@TempDir Path temp) throws IOException {
        Path series = Files.createDirectory(temp.resolve("Game of Thrones"));
        Files.createFile(series.resolve("S01E01-Winter Is Coming.mkv"));
        Files.createFile(series.resolve("s01e02.the.kingsroad.mkv"));
        Files.createFile(series.resolve("S02E01-The North Remembers.mkv"));

        SeriesEvidence evidence = collector.collect(series).orElseThrow();

        assertEquals(Map.of(1, 2, 2, 1), evidence.episodesPerSeason());
    }

    @Test
    @DisplayName("bare ordering prefixes read as season one")
    void readsOrderingPrefixesAsSeasonOne(@TempDir Path temp) throws IOException {
        Path series = Files.createDirectory(temp.resolve("Planet Earth"));
        Files.createFile(series.resolve("01 - From Pole to Pole.mkv"));
        Files.createFile(series.resolve("02 - Mountains.mkv"));

        SeriesEvidence evidence = collector.collect(series).orElseThrow();

        assertEquals(Map.of(1, 2), evidence.episodesPerSeason());
    }

    @Test
    @DisplayName("season folders named inside longer names, and loose \"Show 201 Title\" runs, are read")
    void readsLooserNames(@TempDir Path temp) throws IOException {
        Path ordinatory = temp.resolve("Ordinatory");
        for (int season = 1; season <= 2; season++) {
            Path folder = Files.createDirectories(ordinatory.resolve(
                    "0" + season + " Ordinatory.(" + season + ".sezon.01-20.serii.iz.20).2010.XviD.DVDRip"));
            for (int episode = 1; episode <= 3; episode++) {
                Files.write(folder.resolve("Ordinatory.(0" + episode + ".serija).avi"), new byte[1]);
            }
        }
        Path aardvark = Files.createDirectories(temp.resolve("Aardvark Lane 2"));
        Files.write(aardvark.resolve("Aardvark Lane 201 The Visitor (09-17-65).avi"), new byte[1]);
        Files.write(aardvark.resolve("Aardvark Lane 202 The Storm (part 1)(09-24-65).avi"), new byte[1]);
        Files.write(aardvark.resolve("Aardvark Lane 203 The Storm (part 2)(10-01-65).avi"), new byte[1]);
        Path film = Files.createDirectories(temp.resolve("Film"));
        Files.write(film.resolve("Blade Runner 2049 (2017).mkv"), new byte[1]);

        assertEquals(Map.of(1, 3, 2, 3), collector.collect(ordinatory).orElseThrow().episodesPerSeason());
        assertEquals(Map.of(2, 3), collector.collect(aardvark).orElseThrow().episodesPerSeason());
        assertEquals(Optional.empty(), collector.collect(film), "one film is not a run of episodes");
    }

    @Test
    @DisplayName("a folder with no episode structure is not a series")
    void refusesFoldersWithoutEpisodes(@TempDir Path temp) throws IOException {
        Path films = Files.createDirectory(temp.resolve("Films"));
        Files.createFile(films.resolve("Blade.Runner.2049.mkv"));
        Files.createDirectory(films.resolve("Documentaries"));

        assertEquals(Optional.empty(), collector.collect(films));
    }

    @Test
    @DisplayName("an unreadable folder yields nothing rather than an error")
    void refusesTheUnreadable(@TempDir Path temp) {
        assertEquals(Optional.empty(), collector.collect(temp.resolve("does-not-exist")));
    }

    @Test
    @DisplayName("a folder of extras named after a season is not that season")
    void seasonFolderNamesAreAnchored() {
        assertEquals(Optional.of(1), SeriesEvidenceCollector.seasonNumberOf("Season 1"));
        assertEquals(Optional.of(2), SeriesEvidenceCollector.seasonNumberOf("S02"));
        assertEquals(Optional.of(3), SeriesEvidenceCollector.seasonNumberOf("Series 3"));
        assertEquals(Optional.of(4), SeriesEvidenceCollector.seasonNumberOf("4"));
        assertEquals(Optional.empty(), SeriesEvidenceCollector.seasonNumberOf("Season 1 Extras"));
        assertEquals(Optional.empty(), SeriesEvidenceCollector.seasonNumberOf("Breaking Bad"));
        assertEquals(Optional.empty(), SeriesEvidenceCollector.seasonNumberOf("Chernobyl.Season.1.1080p"));

        // Inside a series, a season named within a longer name counts too.
        assertEquals(Optional.of(1), SeriesEvidenceCollector.seasonWithin(
                "01 Ordinatory.(1.sezon.01-20.serii.iz.20).2010.XviD.DVDRip.Rip2008"));
        assertEquals(Optional.of(2), SeriesEvidenceCollector.seasonWithin("Chernobyl.Season.2.1080p"));
        assertEquals(Optional.of(3), SeriesEvidenceCollector.seasonWithin("Řada 3"));
        assertEquals(Optional.of(4), SeriesEvidenceCollector.seasonWithin("S04"));
        assertEquals(Optional.empty(), SeriesEvidenceCollector.seasonWithin("Season 1 Extras"));
        assertEquals(Optional.empty(), SeriesEvidenceCollector.seasonWithin("Specials"));
        assertEquals(Optional.empty(), SeriesEvidenceCollector.seasonWithin("Breaking Bad"));
    }

    @Test
    @DisplayName("a season folder named \"s7\" is the seventh; an episode tag is no season folder")
    void shortSeasonNames() {
        assertEquals(Optional.of(7), SeriesEvidenceCollector.seasonWithin("Ordinatory.s7.2012.SATRip"));
        assertEquals(Optional.of(14), SeriesEvidenceCollector.seasonWithin("14 Ordinatory.s14.SATRip"));
        assertTrue(SeriesEvidenceCollector.seasonWithin("Ordinatory.s01e02").isEmpty());
    }
}
