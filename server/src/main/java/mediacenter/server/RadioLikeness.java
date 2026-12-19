package mediacenter.server;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * What radio to play for music like some artists or albums: the genres
 * their albums in the library were labelled with, and for those not there,
 * the genres the text model says radio stations playing them are tagged with.
 */
final class RadioLikeness {

    /** At most this many genres are played for one likeness. */
    static final int MOST_GENRES = 4;

    /** Names are told apart by commas, "and", "&" or "+". */
    private static final Pattern BETWEEN = Pattern.compile("\\s*(?:,|;|&|\\+|\\band\\b)\\s*", Pattern.CASE_INSENSITIVE);

    /** What to play, and where it came from. */
    record Likeness(List<String> genres, List<String> known, List<String> asked) {
    }

    private final Supplier<Map<String, SmartSoundtrack.Mood>> labels;
    private final Optional<SmartSoundtrack.Model> model;
    private final Map<String, List<String>> answered = new ConcurrentHashMap<>();

    /**
     * @param labels the albums' labels by the album's folder, relative to the music's
     * @param model  the text model, where one is set up
     */
    RadioLikeness(Supplier<Map<String, SmartSoundtrack.Mood>> labels, Optional<SmartSoundtrack.Model> model) {
        this.labels = labels;
        this.model = model;
    }

    boolean asks() {
        return model.isPresent();
    }

    /** The names in the words: "like Pink Martini, Koop and Moby" is three. */
    static List<String> names(String words) {
        String plain = words.strip().replaceFirst("(?i)^like\\s+", "");
        List<String> names = new ArrayList<>();
        for (String name : BETWEEN.split(plain)) {
            String stripped = name.strip().replaceAll("\\s+", " ");
            if (!stripped.isEmpty() && names.stream().noneMatch(stripped::equalsIgnoreCase)) {
                names.add(stripped);
            }
        }
        return names;
    }

    /**
     * The genres for music like the names: an artist's or an album's folder
     * of that name in the library gives its albums' genres, the first of each
     * counting most; the names not there are asked of the model.
     *
     * @return empty where no genre could be told
     */
    Optional<Likeness> of(String words) {
        List<String> names = names(words);
        Map<String, SmartSoundtrack.Mood> known = labels.get();
        Map<String, Integer> weights = new LinkedHashMap<>();
        List<String> found = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String name : names) {
            List<SmartSoundtrack.Mood> albums = known.entrySet().stream()
                    .filter(entry -> named(entry.getKey(), name)).map(Map.Entry::getValue)
                    .filter(mood -> !mood.genres().isEmpty()).toList();
            if (albums.isEmpty()) {
                unknown.add(name);
                continue;
            }
            found.add(name);
            Map<String, Integer> own = new LinkedHashMap<>();
            for (SmartSoundtrack.Mood album : albums) {
                weigh(own, album.genres());
            }
            // Each name counts as much as another, however many of its albums there are.
            int total = own.values().stream().mapToInt(Integer::intValue).sum();
            own.forEach((genre, weight) -> weights.merge(genre, weight * 100 / total, Integer::sum));
        }
        List<String> asked = new ArrayList<>();
        if (!unknown.isEmpty() && model.isPresent()) {
            List<String> genres = ask(unknown);
            if (!genres.isEmpty()) {
                asked.addAll(unknown);
                Map<String, Integer> own = new LinkedHashMap<>();
                weigh(own, genres);
                int total = own.values().stream().mapToInt(Integer::intValue).sum();
                own.forEach((genre, weight) -> weights.merge(genre, weight * 100 * unknown.size() / total, Integer::sum));
            }
        }
        if (weights.isEmpty()) {
            return Optional.empty();
        }
        // A genre on one album of many is a side of the music, not what to play.
        int most = weights.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        List<String> genres = weights.entrySet().stream().filter(entry -> entry.getValue() * 5 >= most)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(MOST_GENRES).map(Map.Entry::getKey).toList();
        return Optional.of(new Likeness(genres, found, asked));
    }

    /** A year an album's folder starts with: "(2002) - ", "2002 - ", "[2002] ". */
    private static final Pattern YEAR = Pattern.compile("^[(\\[]?\\d{4}[)\\]]?\\s*[-–.]?\\s*");

    /** Whether the album's folder, or a folder it is in, has the name, a year before it or not. */
    private static boolean named(String album, String name) {
        for (String folder : album.split("/")) {
            String plain = folder.strip();
            if (plain.equalsIgnoreCase(name) || YEAR.matcher(plain).replaceFirst("").equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /** The first genre of a list counts most. */
    private static void weigh(Map<String, Integer> weights, List<String> genres) {
        for (int i = 0; i < genres.size(); i++) {
            String genre = genres.get(i).strip().toLowerCase(Locale.ROOT);
            if (!genre.isEmpty()) {
                weights.merge(genre, Math.max(1, 3 - i), Integer::sum);
            }
        }
    }

    private List<String> ask(List<String> names) {
        String key = String.join("\n", names).toLowerCase(Locale.ROOT);
        List<String> known = answered.get(key);
        if (known != null) {
            return known;
        }
        List<String> genres = model.orElseThrow().answer(prompt(names), "radio like " + String.join(", ", names))
                .map(RadioLikeness::genres).orElse(List.of());
        // A failure is asked again next time; an answer is kept while the server runs.
        if (!genres.isEmpty()) {
            answered.put(key, genres);
        }
        return genres;
    }

    static String prompt(List<String> names) {
        return "Internet radio directories tag each station with the genres it plays. For music like "
                + String.join(", ", names) + ", which genres would stations playing it be tagged with? "
                + "Answer only with JSON: {\"genres\": [two to four lower-case genres, the most fitting first, "
                + "as radio directories name them, e.g. \"lounge\", \"downtempo\", \"chillout\", \"jazz\", "
                + "\"swing\", \"trip-hop\"]}. If you do not know the music, answer {\"genres\": []}.";
    }

    static List<String> genres(JsonObject answer) {
        if (!(answer.get("genres").orElse(null) instanceof JsonArray array)) {
            return List.of();
        }
        List<String> genres = new ArrayList<>();
        for (JsonValue value : array.elements()) {
            if (value instanceof JsonString text && !text.value().isBlank() && genres.size() < MOST_GENRES) {
                genres.add(text.value().strip().toLowerCase(Locale.ROOT));
            }
        }
        return genres;
    }
}
