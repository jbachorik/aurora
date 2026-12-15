package mediacenter.scrape;

/**
 * How the names in this library number episodes and cut films, told to the
 * models in the same words the code reads them by: what {@code EpisodeOrder},
 * {@code SeriesEvidenceCollector} and {@code MovieEvidenceCollector} take a
 * name to mean, a model asked about the same name should take it to mean too.
 * When a reading is added there, it belongs here as well.
 */
public final class NamingConventions {

    /** For a question about a series and its episode files. */
    public static final String SERIES = """
            How file names in this library number episodes:
            - S01E02, 1x02, "Episode 2", "díl 2", "2. serija", "Folge 2": season 1 (or the season named), episode 2.
            - "Show 201 Title" is season 2, episode 1; "Show - 001 - Title (1940)" counts the episodes straight through.
            - Russian rips often write a bare S07 with no episode after it: that is episode ("serija") 7, \
            not season 7, and a folder named "Show.S01-16" holds episodes 1 to 16.
            - "Tom 3" (том, volume) and "vypusk 3" (выпуск, issue) are episode numbers too.
            - Names may be transliterated Russian or Czech ("Nu.pogodi", "Gora.Samocvetov"): \
            answer with the title the series is officially known by.
            """;

    /** For a question about a film. */
    public static final String FILMS = """
            How file names in this library name films:
            - A film may be cut into numbered files ("CD1", "1.of.2", "1-ja.serija.iz.4", a bare "Part 1"): \
            a folder of such parts is one film, named by the folder.
            - "Part 2" can also belong to a sequel's own title ("Harry Potter and the Deathly Hallows: Part 2").
            - A folder may gather an anthology of separate films, each file its own film with its own year.
            - Names may be transliterated Russian or Czech ("Charodei", "Mesto.vstrechi"): \
            answer with the film's original title as released, in its own language and script \
            ("Алиса в Стране чудес", not "Alisa v Strane Chudes"), which is how film databases list it.
            """;

    /** The series conventions in a sentence, for a short description of a folder. */
    public static final String SERIES_BRIEFLY = "In this library a bare S07 in a Russian rip's name means episode 7, "
            + "not season 7, \"Tom 3\" means volume 3, and transliterated titles stand for their official ones.";

    private NamingConventions() {
    }
}
