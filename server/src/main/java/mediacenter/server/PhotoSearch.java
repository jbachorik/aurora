package mediacenter.server;

import java.nio.file.Path;
import java.text.Normalizer;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * Photographs found by what they show, from words in any language: the text
 * model turns them into a filter of the labels' English words, places and
 * years; without it, every word must be found as it was typed.
 */
final class PhotoSearch {

    /** Most photographs a search gives. */
    static final int MOST = 3000;

    /** Searches remembered, so a slideshow's pages need not ask the model again. */
    private static final int KEPT = 16;

    /** Asks the text model; the answer as JSON. */
    @FunctionalInterface
    interface Model {
        Optional<JsonObject> answer(String prompt, String subject);
    }

    /**
     * What a search looks for.
     *
     * @param all    groups of words, one of each group to be found
     * @param none   words none of which may be found
     * @param places places one of which it was taken in, if any
     * @param people "none", "some" or "any"
     * @param from   the first year, or 0
     * @param to     the last year, or 0
     * @param months the months, 1 to 12, or none for any
     */
    record Filter(List<List<String>> all, List<String> none, List<String> places, String people, int from, int to,
            List<Integer> months) {
    }

    private final Optional<Model> model;
    private final Supplier<Map<Path, PhotoNotes.Labelled>> labels;
    private final ZoneId zone;
    private final Map<String, List<Path>> found = new LinkedHashMap<>(KEPT, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, List<Path>> eldest) {
            return size() > KEPT;
        }
    };

    PhotoSearch(Optional<Model> model, Supplier<Map<Path, PhotoNotes.Labelled>> labels, ZoneId zone) {
        this.model = model;
        this.labels = labels;
        this.zone = zone;
    }

    /** The photographs the words ask for, in the order they were taken. */
    List<Path> find(String words) {
        String asked = words.strip();
        synchronized (found) {
            List<Path> kept = found.get(asked);
            if (kept != null) {
                return kept;
            }
        }
        return find(asked, filterFor(asked).orElseGet(() -> plain(asked)));
    }

    /** The model's filter for the words; empty without the model, or when it did not answer. */
    Optional<Filter> filterFor(String words) {
        String asked = words.strip();
        return model.flatMap(ask -> ask.answer(prompt(asked), asked)).map(PhotoSearch::filter);
    }

    /** The photographs a filter made before lets through, in the order they were taken; kept under the key. */
    List<Path> find(String key, Filter filter) {
        return find(key, filter, MOST);
    }

    /**
     * As {@link #find(String, Filter)}, but at most {@code most} of them: a
     * slideshow shuffled is drawn from all, not only the earliest taken.
     */
    List<Path> find(String key, Filter filter, int most) {
        synchronized (found) {
            List<Path> kept = found.get(key);
            if (kept != null) {
                return kept;
            }
        }
        List<Map.Entry<Path, PhotoNotes.Labelled>> matching = new ArrayList<>();
        labels.get().forEach((path, label) -> {
            if (matches(filter, path, label, zone)) {
                matching.add(Map.entry(path, label));
            }
        });
        matching.sort(Comparator.comparingLong((Map.Entry<Path, PhotoNotes.Labelled> entry) -> entry.getValue().taken())
                .thenComparing(entry -> entry.getKey().toString()));
        List<Path> result = matching.stream().limit(most).map(Map.Entry::getKey).toList();
        synchronized (found) {
            found.put(key, result);
        }
        return result;
    }

    /** How many photographs the filter lets through, without keeping them. */
    int count(Filter filter) {
        int[] count = {0};
        labels.get().forEach((path, label) -> {
            if (matches(filter, path, label, zone)) {
                count[0]++;
            }
        });
        return count[0];
    }

    /** The filter as the model answers it, so that {@link #filter} reads it back the same. */
    static JsonObject json(Filter filter) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("all", new JsonArray(filter.all().stream().<JsonValue>map(PhotoSearch::strings).toList()));
        members.put("none", strings(filter.none()));
        members.put("places", strings(filter.places()));
        members.put("people", new JsonString(filter.people()));
        members.put("from", new JsonNumber(filter.from()));
        members.put("to", new JsonNumber(filter.to()));
        members.put("months", new JsonArray(filter.months().stream().<JsonValue>map(JsonNumber::new).toList()));
        return new JsonObject(members);
    }

    private static JsonArray strings(List<String> words) {
        return new JsonArray(words.stream().<JsonValue>map(JsonString::new).toList());
    }

    static String prompt(String words) {
        return "Someone wants a slideshow of their family photographs and asked, perhaps not in English: \""
                + words + "\".\n"
                + "Each photograph has English tags and a one-line English description of what can be seen, "
                + "how many people are in it, the town and country it was taken in, and the date.\n"
                + "Turn the request into a filter. Reply only with JSON {\"all\": [[...], ...], \"none\": [...], "
                + "\"places\": [...], \"people\": \"any\", \"from\": 0, \"to\": 0, \"months\": []} where:\n"
                + "- all: one group per thing that must be seen; each group is lower-case English words, any one "
                + "of which will do: the word, its plural, close synonyms and the things that show it "
                + "(for sea: sea, ocean, beach, coast, waves);\n"
                + "- none: lower-case English words for what must not be seen;\n"
                + "- places: towns, regions or countries it must be taken in, by their English names and "
                + "the names used there (for Dominicana: Dominican Republic, República Dominicana); [] for anywhere;\n"
                + "- people: \"none\" for no people, \"some\" for people, else \"any\";\n"
                + "- from and to: years, 0 if not asked; months: numbers 1 to 12 for months or seasons asked "
                + "(summer: 6, 7, 8), [] if not asked.\n"
                + "A place belongs in places only, not in all.";
    }

    /** The model's filter, tidied. */
    static Filter filter(JsonObject answer) {
        List<List<String>> all = new ArrayList<>();
        answer.get("all").ifPresent(value -> {
            if (value instanceof JsonArray groups) {
                for (JsonValue group : groups.elements()) {
                    List<String> words = group instanceof JsonArray list ? strings(list) : group instanceof JsonString
                            ? strings(new JsonArray(List.of(group))) : List.of();
                    if (!words.isEmpty()) {
                        all.add(words);
                    }
                }
            }
        });
        return new Filter(all, list(answer, "none"), list(answer, "places"),
                answer.nonBlankString("people").map(text -> text.toLowerCase(Locale.ROOT)).orElse("any"),
                year(answer, "from"), year(answer, "to"),
                answer.get("months").map(value -> value instanceof JsonArray months ? months.elements().stream()
                        .filter(JsonNumber.class::isInstance).map(month -> (int) ((JsonNumber) month).value())
                        .filter(month -> month >= 1 && month <= 12).toList() : List.<Integer>of()).orElse(List.of()));
    }

    /** Without the model: every word typed must be found. */
    static Filter plain(String words) {
        List<List<String>> all = new ArrayList<>();
        for (String word : words.split("[,;\\s]+")) {
            if (!word.isBlank()) {
                all.add(List.of(folded(word)));
            }
        }
        return new Filter(all, List.of(), List.of(), "any", 0, 0, List.of());
    }

    static boolean matches(Filter filter, Path path, PhotoNotes.Labelled label, ZoneId zone) {
        String place = folded(label.place().orElse(""));
        String folders = folded(path.toString().replace('\\', ' ').replace('/', ' '));
        String seen = folded(String.join(" ", label.tags()) + " " + label.description());
        String everything = seen + " " + place + " " + folders;
        for (List<String> group : filter.all()) {
            if (group.stream().noneMatch(word -> contains(everything, word))) {
                return false;
            }
        }
        if (filter.none().stream().anyMatch(word -> contains(seen, word))) {
            return false;
        }
        if (!filter.places().isEmpty()
                && filter.places().stream().noneMatch(name -> contains(place, name) || contains(folders, name))) {
            return false;
        }
        if (filter.people().equals("none") && label.people() > 0
                || filter.people().equals("some") && label.people() == 0) {
            return false;
        }
        if (filter.from() > 0 || filter.to() > 0 || !filter.months().isEmpty()) {
            if (label.taken() <= 0) {
                return false;
            }
            ZonedDateTime taken = Instant.ofEpochMilli(label.taken()).atZone(zone);
            if (filter.from() > 0 && taken.getYear() < filter.from()
                    || filter.to() > 0 && taken.getYear() > filter.to()
                    || !filter.months().isEmpty() && !filter.months().contains(taken.getMonthValue())) {
                return false;
            }
        }
        return true;
    }

    /** Whether the word is in the text as a word or the start of one: "sea" in "sea shore", not in "season". */
    private static boolean contains(String text, String word) {
        String wanted = folded(word);
        if (wanted.isEmpty()) {
            return true;
        }
        int at = text.indexOf(wanted);
        while (at >= 0) {
            boolean starts = at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1));
            int end = at + wanted.length();
            // The word, or its plural: "beach" in "beaches", "sea" in "seas" but not in "season".
            boolean ends = wordEnds(text, end) || text.startsWith("s", end) && wordEnds(text, end + 1)
                    || text.startsWith("es", end) && wordEnds(text, end + 2);
            if (starts && ends) {
                return true;
            }
            at = text.indexOf(wanted, at + 1);
        }
        return false;
    }

    private static boolean wordEnds(String text, int at) {
        return at >= text.length() || !Character.isLetter(text.charAt(at));
    }

    /** Lower case without accents, for matching "República" with "republica". */
    static String folded(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).strip();
    }

    private static List<String> list(JsonObject answer, String name) {
        return answer.get(name).map(value -> value instanceof JsonArray array ? strings(array) : List.<String>of())
                .orElse(List.of());
    }

    private static List<String> strings(JsonArray array) {
        return array.elements().stream().filter(JsonString.class::isInstance)
                .map(value -> folded(((JsonString) value).value())).filter(text -> !text.isEmpty()).toList();
    }

    private static int year(JsonObject answer, String name) {
        return answer.get(name).map(value -> value instanceof JsonNumber(double number) ? (int) number : 0)
                .filter(year -> year > 1800 && year < 3000).orElse(0);
    }
}
