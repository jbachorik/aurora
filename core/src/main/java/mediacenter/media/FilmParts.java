package mediacenter.media;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Films that came in parts: {@code Film.cd1.avi} and {@code Film.cd2.avi},
 * {@code Going.Postal.Part1.HDTV.avi} and {@code Part2}, {@code Urga (CD1)},
 * {@code part1.avi}. Files of one folder whose names are the same but for the
 * number after cd, disc, disk, dvd or part, numbered from 1 without a gap, are
 * one film. A different year or anything else beside the number keeps them
 * apart: "Deathly Hallows Part 1 (2010)" and "Part 2 (2011)" are two films.
 */
public final class FilmParts {

    /** The part's number, alone between separators; the last such in the name counts. */
    private static final Pattern PART = Pattern.compile(
            "(?<![\\p{L}\\p{N}])[\\[(]?(?:cd|disc|disk|dvd|part)[ ._-]?(\\d{1,2})[)\\]]?(?![\\p{L}\\p{N}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private static final String SEPARATORS = " ._-";

    /**
     * One film in parts.
     *
     * @param parts    the files' names, part 1 first
     * @param joinedBase the name the film has without the part, and without an
     *                 extension; empty where nothing is left ({@code part1.avi}),
     *                 for the folder's name to stand in
     */
    public record Film(List<String> parts, String joinedBase) {

        public Film {
            parts = List.copyOf(parts);
        }

        public String first() {
            return parts.getFirst();
        }

        /** The name for the film as one file with this extension, the folder's name standing in where needed. */
        public String joinedName(String folderName, String extension) {
            return (joinedBase.isEmpty() ? folderName : joinedBase) + "." + extension;
        }
    }

    private FilmParts() {
    }

    /** The films in parts among a folder's file names, in the order their first parts come. */
    public static List<Film> among(List<String> fileNames) {
        Map<String, Map<Integer, String>> byFilm = new LinkedHashMap<>();
        Map<String, String> bases = new LinkedHashMap<>();
        for (String name : fileNames) {
            if (!VideoFiles.isVideoFileName(name)) {
                continue;
            }
            Optional<Split> split = split(name);
            if (split.isEmpty()) {
                continue;
            }
            String key = split.get().joinedBase().toLowerCase(Locale.ROOT) + "." + VideoFiles.extensionOf(name);
            byFilm.computeIfAbsent(key, ignored -> new TreeMap<>()).merge(split.get().number(), name,
                    // Two files claiming one number: neither is sure, so the film is not joined.
                    (kept, again) -> "");
            bases.putIfAbsent(key, split.get().joinedBase());
        }
        List<Film> films = new ArrayList<>();
        for (Map.Entry<String, Map<Integer, String>> film : byFilm.entrySet()) {
            Map<Integer, String> parts = film.getValue();
            if (parts.size() < 2 || parts.containsValue("") || !consecutiveFromOne(parts)) {
                continue;
            }
            films.add(new Film(new ArrayList<>(parts.values()), bases.get(film.getKey())));
        }
        films.sort((a, b) -> Integer.compare(fileNames.indexOf(a.first()), fileNames.indexOf(b.first())));
        return films;
    }

    /** The film a file is a part of, among its folder's file names. */
    public static Optional<Film> of(String fileName, List<String> fileNames) {
        return among(fileNames).stream().filter(film -> film.parts().contains(fileName)).findFirst();
    }

    private static boolean consecutiveFromOne(Map<Integer, String> parts) {
        int expected = 1;
        for (int number : parts.keySet()) {
            if (number != expected++) {
                return false;
            }
        }
        return true;
    }

    private record Split(int number, String joinedBase) {
    }

    private static Optional<Split> split(String fileName) {
        String base = VideoFiles.withoutExtension(fileName);
        Matcher matcher = PART.matcher(base);
        int start = -1;
        int end = -1;
        int number = 0;
        while (matcher.find()) {
            start = matcher.start();
            end = matcher.end();
            number = Integer.parseInt(matcher.group(1));
        }
        if (start < 0) {
            return Optional.empty();
        }
        String before = trimEnd(base.substring(0, start));
        String after = base.substring(end);
        String joined = before.isEmpty() ? trimStart(after) : before + trimEnd(after);
        return Optional.of(new Split(number, trimEnd(trimStart(joined))));
    }

    private static String trimStart(String text) {
        int from = 0;
        while (from < text.length() && SEPARATORS.indexOf(text.charAt(from)) >= 0) {
            from++;
        }
        return text.substring(from);
    }

    private static String trimEnd(String text) {
        int to = text.length();
        while (to > 0 && SEPARATORS.indexOf(text.charAt(to - 1)) >= 0) {
            to--;
        }
        return text.substring(0, to);
    }
}
