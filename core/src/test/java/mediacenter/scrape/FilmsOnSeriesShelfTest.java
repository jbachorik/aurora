package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FilmsOnSeriesShelfTest {

    private static Path folder(Path temp, String name, String... files) throws IOException {
        Path folder = Files.createDirectory(temp.resolve(name));
        for (String file : files) {
            Files.createFile(folder.resolve(file));
        }
        return folder;
    }

    @Test
    @DisplayName("one video, or videos that each carry a year, are films")
    void films(@TempDir Path temp) throws IOException {
        assertTrue(ScrapeService.holdsFilmNames(folder(temp, "zoya",
                "Zoya.V.Gorode.Zoya.V.Lesu.1981-1982.Xvid.DVDRip.avi",
                "Zoya.V.Gorode.Zoya.V.Lesu.1981-1982.Xvid.DVDRip.avi.vsmeta")));
        assertTrue(ScrapeService.holdsFilmNames(folder(temp, "Snezhok",
                "Snezhok.i.zimnyaya.skazka2017.D.WEB-DLRip.1400MB.avi")));
        assertTrue(ScrapeService.holdsFilmNames(folder(temp, "Сказки. Антология",
                "Первая сказка (2004) BDRip 1080p [HEVC].mkv",
                "Вторая сказка (2006) BDRip 1080p [HEVC].mkv")));
    }

    @Test
    @DisplayName("several videos without years, or none at all, are not")
    void notFilms(@TempDir Path temp) throws IOException {
        assertFalse(ScrapeService.holdsFilmNames(folder(temp, "Clips", "Beach.mp4", "Party.mp4")));
        assertFalse(ScrapeService.holdsFilmNames(folder(temp, "Empty", "poster.jpg")));
        assertFalse(ScrapeService.holdsFilmNames(temp.resolve("missing")));
    }

    @Test
    @DisplayName("numbered shorts that each carry their own year are films; a dated series is not")
    void datedShorts(@TempDir Path temp) throws IOException {
        assertTrue(ScrapeService.holdsDatedShorts(folder(temp, "Tom & Rex",
                "Tom And Rex - 001 - First Chase (1940).avi",
                "Tom And Rex - 002 - Second Chase (1941).avi",
                "Tom And Rex - 045 - Rex_s Diary (1949).avi")));
        assertFalse(ScrapeService.holdsDatedShorts(folder(temp, "One Season",
                "Show.S01E01.2019.mkv", "Show.S01E02.2019.mkv")), "one year for all is a season");
        assertFalse(ScrapeService.holdsDatedShorts(folder(temp, "Undated",
                "Show - 001 - Pilot (1940).avi", "Show - 002 - Second.avi")), "every one must be dated");
        assertFalse(ScrapeService.holdsDatedShorts(folder(temp, "Lone",
                "Show - 001 - Pilot (1940).avi")));
    }
}
