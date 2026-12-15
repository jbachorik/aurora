package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Optional;

import mediacenter.media.EpisodeOrder.Position;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EpisodeReadingTest {

    private static Position first(String name, Integer folderSeason) {
        return EpisodeReading.positions(name, Optional.ofNullable(folderSeason)).getFirst();
    }

    @Test
    @DisplayName("compact codes are read against the season folder's number")
    void compactCodes() {
        assertEquals(new Position(14, 13), first("lamplighters.1413.divx-lol.mp4", 14));
        assertEquals(new Position(15, 1), first("the.lamplighters.15 01.mp4", 15));
        assertEquals(new Position(13, 1), first("The.Lamplighters.S13 01.mp4", 13));
        assertEquals(new Position(9, 1), first("tpz-lamplighters901.mp4", 9));
        assertEquals(new Position(7, 1), first("701who_shot_mr_burns_part2.mp4", 7));
        assertEquals(new Position(20, 1), first("The Lamplighters - 2001 - A Quiet Night.mp4", 20));
        assertEquals(new Position(10, 2), first("the.big.bang.theory.1002.hdtv-lol[ettv].mkv", 10));
    }

    @Test
    @DisplayName("a full tag wins, and a resolution is never an episode")
    void tagsFirst() {
        assertEquals(new Position(12, 1), first("Orbit.Street.S12E01.720p.x265.mkv", 12));
        assertEquals(new Position(9, 23), first("flatmates.s09e23e24.720p.bluray.mkv", 9));
        assertEquals(List.of(), EpisodeReading.withinSeason("Movie.720p.mkv", 7).stream().toList());
    }

    @Test
    @DisplayName("an episode number without a season is in the folder's season, never the first")
    void folderSeasonOnly() {
        assertEquals(List.of(new Position(10, 1)),
                EpisodeReading.positions("Ordinatory.01.serija.2014.WEB-DLRip.mkv", Optional.of(10)));
    }

    @Test
    @DisplayName("numbers that may count from the series' first episode")
    void runningNumbers() {
        assertEquals(List.of(121), EpisodeReading.runningNumbers("Ordinatory.121.avi"));
        assertEquals(List.of(81), EpisodeReading.runningNumbers("Ordinatory.(5.sezon.81.serija).2011.XviD.avi"));
        assertEquals(List.of(), EpisodeReading.runningNumbers("Show.1080p.2011.mkv"));
        assertEquals(List.of(), EpisodeReading.runningNumbers("Orbit.Street.S12E01.1080p.x265.mkv"), "a tag says where");
    }

    @Test
    @DisplayName("the name a file gives its episode survives; release noise does not")
    void meaningful() {
        assertEquals(Optional.of("Love Octagon"), EpisodeReading.meaningful("Love Octagon"));
        assertEquals(Optional.empty(), EpisodeReading.meaningful("720p bluray x264-sujaidr"));
        assertEquals(Optional.empty(), EpisodeReading.meaningful("SATRip"));
        assertEquals(Optional.of("Unaired Pilot"), EpisodeReading.meaningful("Unaired Pilot"));
        assertEquals(Optional.of("Lesnye druzya S01 1969-1986"),
                EpisodeReading.meaningful("Lesnye druzya S01 1969-1986 RUS BDRip XviD AC3 -GROUP"));
    }
}
