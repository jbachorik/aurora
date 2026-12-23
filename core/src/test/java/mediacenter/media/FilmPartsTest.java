package mediacenter.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import mediacenter.media.FilmParts.Film;

/** Films that came in parts, told from their files' names. */
class FilmPartsTest {

    private static Film only(String... names) {
        List<Film> films = FilmParts.among(List.of(names));
        assertEquals(1, films.size(), films::toString);
        return films.getFirst();
    }

    @Test
    @DisplayName("the ways the library names parts are each one film, under the name without the part")
    void namesFromTheLibrary() {
        assertEquals("the.best.exotic.marigold.hotel.2011.bdrip.xvid-amiable", only(
                "the.best.exotic.marigold.hotel.2011.bdrip.xvid-amiable.cd2.avi",
                "the.best.exotic.marigold.hotel.2011.bdrip.xvid-amiable.cd1.avi").joinedBase());
        assertEquals("Around the World in 80 Days",
                only("Around the World in 80 Days CD1.mp4", "Around the World in 80 Days CD2.mp4").joinedBase());
        assertEquals("1996 - First Strike", only("1996 - First Strike - cd1.mp4", "1996 - First Strike - cd2.mp4")
                .joinedBase());
        assertEquals("MOLODOY MASTER.Title1.DVDRip", only("MOLODOY MASTER.Title1.DVDRip.CD1.mp4",
                "MOLODOY MASTER.Title1.DVDRip.CD2.mp4").joinedBase());
        assertEquals("Razborka_v_Gonkonge_[torrents.ru]", only("Razborka_v_Gonkonge_CD1_[torrents.ru].mp4",
                "Razborka_v_Gonkonge_CD2_[torrents.ru].mp4").joinedBase());
        assertEquals("Going.Postal.HDTV.XviD-BiA", only("Going.Postal.Part1.HDTV.XviD-BiA.avi",
                "Going.Postal.Part2.HDTV.XviD-BiA.avi").joinedBase());
        assertEquals("Terry.Pratchetts.HogFather.HDTV.XviD-SFM", only("Terry.Pratchetts.HogFather.Part.1.HDTV.XviD-SFM.mp4",
                "Terry.Pratchetts.HogFather.Part.2.HDTV.XviD-SFM.mp4").joinedBase());
        assertEquals("Urga", only("Urga (CD1).avi", "Urga (CD2).avi").joinedBase());
        assertEquals("Пьяный мастер", only("Пьяный мастер CD1.mp4", "Пьяный мастер CD2.mp4").joinedBase());
    }

    @Test
    @DisplayName("parts come in their order, and a name of nothing but the part takes the folder's")
    void orderAndFolderName() {
        Film film = only("Part 3.avi", "Part 1.avi", "Part 1.avi.vsmeta", "Part 2.avi", "Part 5.avi", "Part 4.avi");
        assertEquals(List.of("Part 1.avi", "Part 2.avi", "Part 3.avi", "Part 4.avi", "Part 5.avi"), film.parts());
        assertEquals("Mesto.vstrechi.mp4", film.joinedName("Mesto.vstrechi", "mp4"));
        assertEquals("Film.mp4", only("Film.cd1.avi", "Film.cd2.avi").joinedName("Folder", "mp4"));
    }

    @Test
    @DisplayName("different films stay apart: another year, a gap, one part alone, another extension")
    void staysApart() {
        assertTrue(FilmParts.among(List.of("Deathly Hallows Part 1 (2010).mkv", "Deathly Hallows Part 2 (2011).mkv"))
                .isEmpty());
        assertTrue(FilmParts.among(List.of("The Godfather Part 2.mkv", "The Godfather Part 3.mkv")).isEmpty());
        assertTrue(FilmParts.among(List.of("Film.cd1.avi", "Film.cd3.avi")).isEmpty());
        assertTrue(FilmParts.among(List.of("Film.cd1.avi")).isEmpty());
        assertTrue(FilmParts.among(List.of("Film.cd1.avi", "Film.cd2.mkv")).isEmpty());
        assertTrue(FilmParts.among(List.of("Film.cd1.avi", "Film.cd2.avi.srt")).isEmpty());
        assertTrue(FilmParts.among(List.of("Rambo.First.Blood.DVDRip.avi", "Apartment 1.avi", "Apartment 2.avi"))
                .isEmpty());
    }

    @Test
    @DisplayName("two films in parts in one folder are two, and a file finds its own")
    void twoInOneFolder() {
        List<String> names = List.of("A.cd1.avi", "A.cd2.avi", "B part1.mp4", "B part2.mp4", "C.mp4");
        assertEquals(2, FilmParts.among(names).size());
        assertEquals(Optional.of(List.of("B part1.mp4", "B part2.mp4")),
                FilmParts.of("B part2.mp4", names).map(Film::parts));
        assertEquals(Optional.empty(), FilmParts.of("C.mp4", names));
    }
}
