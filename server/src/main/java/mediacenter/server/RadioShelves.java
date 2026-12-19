package mediacenter.server;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The ready-made radio lists to offer: one for each genre the music in the
 * library is most of, and one for each language it is sung in, from what its
 * albums were labelled with, so stations like it are there without being
 * looked for or kept.
 */
final class RadioShelves {

    /** At most this many genres get a list. */
    static final int MOST_GENRES = 12;

    /** At most this many languages get a list. */
    static final int MOST_LANGUAGES = 6;

    /** A genre or a language of fewer albums than this is too little of the music for a list. */
    static final int FEWEST_ALBUMS = 3;

    /**
     * Not languages a list is made for: English, because nearly every station
     * the directory knows is in it, so its list would be any stations at all;
     * music without words has no language to find.
     */
    private static final Set<String> NO_LIST = Set.of("english", "instrumental");

    /** A list of the stations of one genre or language. */
    record Shelf(String kind, String value, int albums) {

        /** What the list is called: the genre, or the language. */
        String title() {
            return kind.equals(LANGUAGE) ? "In " + named(value) : named(value);
        }
    }

    /** A genre or a language as a name: its first letter capital. */
    static String named(String words) {
        String plain = words.strip();
        return plain.isEmpty() ? plain : plain.substring(0, 1).toUpperCase(Locale.ROOT) + plain.substring(1);
    }

    static final String GENRE = "genre";
    static final String LANGUAGE = "language";

    private RadioShelves() {
    }

    /** The lists for the labels, each kind the most albums first; genres before languages. */
    static List<Shelf> of(Collection<SmartSoundtrack.Mood> labels) {
        Map<String, Integer> genres = new LinkedHashMap<>();
        Map<String, Integer> languages = new LinkedHashMap<>();
        for (SmartSoundtrack.Mood label : labels) {
            label.genres().stream().map(RadioShelves::plain).filter(genre -> !genre.isEmpty()).distinct()
                    .forEach(genre -> genres.merge(genre, 1, Integer::sum));
            String language = plain(label.language());
            if (!language.isEmpty() && !NO_LIST.contains(language)) {
                languages.merge(language, 1, Integer::sum);
            }
        }
        List<Shelf> shelves = new ArrayList<>();
        shelves.addAll(most(GENRE, genres, MOST_GENRES));
        shelves.addAll(most(LANGUAGE, languages, MOST_LANGUAGES));
        return shelves;
    }

    private static List<Shelf> most(String kind, Map<String, Integer> counted, int most) {
        return counted.entrySet().stream().filter(entry -> entry.getValue() >= FEWEST_ALBUMS)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(most).map(entry -> new Shelf(kind, entry.getKey(), entry.getValue())).toList();
    }

    private static String plain(String words) {
        return words == null ? "" : words.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").replace("/", " ");
    }
}
