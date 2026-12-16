package mediacenter.server;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;

import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;

/**
 * A playlist made from words in any language: the text model is shown
 * every album, by its folders' names and the moods it was labelled with,
 * and chooses those that suit; their tracks are shuffled together. Without
 * the model, the albums whose names hold every word typed.
 */
final class MusicPlaylist {

    /** Most albums the model is shown; past this, an even spread of them. */
    static final int ALBUMS_SHOWN = 1500;

    /** Most albums the model may choose. */
    static final int MOST_ALBUMS = 20;

    /** Most tracks a playlist has. */
    static final int MOST_TRACKS = 100;

    /** Asks the text model; the answer as JSON. */
    @FunctionalInterface
    interface Model {
        Optional<JsonObject> answer(String prompt, String subject);
    }

    /**
     * The playlist: its tracks, relative to the music's folder, a few words
     * naming it, and whether the model chose it (else the words were only
     * looked for in the albums' names).
     */
    record Playlist(List<String> tracks, String title, boolean chosenByModel) {
    }

    /** The albums chosen, by their folders, the best first; the playlist's name; whether the model chose them. */
    record Choice(List<String> albums, String title, boolean chosenByModel) {
        Choice {
            albums = List.copyOf(albums);
        }
    }

    private final Optional<Model> model;
    private final Random random;

    MusicPlaylist(Optional<Model> model, Random random) {
        this.model = model;
        this.random = random;
    }

    /**
     * @param tracks every track, relative to the music's folder
     * @param moods  what an album, by its folder, was labelled with, if it was
     */
    Playlist make(String words, List<String> tracks, Function<String, Optional<SmartSoundtrack.Mood>> moods) {
        return make(words, tracks, moods, album -> List.of());
    }

    /**
     * @param tracks every track, relative to the music's folder
     * @param moods  what an album, by its folder, was labelled with, if it was
     * @param given  the labels given an album, its folders or its tracks by hand
     */
    Playlist make(String words, List<String> tracks, Function<String, Optional<SmartSoundtrack.Mood>> moods,
            Function<String, List<String>> given) {
        return play(choose(words, tracks, moods, given), tracks);
    }

    /**
     * The albums chosen for the words, the best first, by their folders: what
     * a playlist plays, and what a ready-made topic keeps.
     *
     * @param tracks every track, relative to the music's folder
     * @param moods  what an album, by its folder, was labelled with, if it was
     * @param given  the labels given an album, its folders or its tracks by hand
     */
    Choice choose(String words, List<String> tracks, Function<String, Optional<SmartSoundtrack.Mood>> moods,
            Function<String, List<String>> given) {
        List<String> names = shown(new ArrayList<>(SmartSoundtrack.albums(tracks).keySet()));
        Set<String> chosen = new LinkedHashSet<>();
        String title = words.strip();
        Optional<JsonObject> answer = model.flatMap(ask -> ask.answer(prompt(words, names, moods, given), words));
        if (answer.isPresent()) {
            for (int number : numbers(answer.get())) {
                if (number >= 1 && number <= names.size() && chosen.size() < MOST_ALBUMS) {
                    chosen.add(names.get(number - 1));
                }
            }
            title = answer.get().nonBlankString("title").orElse(title);
        } else {
            List<String> wanted = List.of(PhotoSearch.folded(words).split("[,;\\s]+"));
            for (String name : names) {
                String folded = PhotoSearch.folded(name);
                if (wanted.stream().allMatch(folded::contains) && chosen.size() < MOST_ALBUMS) {
                    chosen.add(name);
                }
            }
        }
        return new Choice(List.copyOf(chosen), title, answer.isPresent());
    }

    /** The chosen albums' tracks, shuffled together; albums no longer there are passed over. */
    Playlist play(Choice choice, List<String> tracks) {
        Map<String, List<String>> albums = SmartSoundtrack.albums(tracks);
        List<String> playlist = new ArrayList<>();
        for (String album : choice.albums()) {
            playlist.addAll(albums.getOrDefault(album, List.of()));
        }
        Collections.shuffle(playlist, random);
        return new Playlist(List.copyOf(playlist.subList(0, Math.min(MOST_TRACKS, playlist.size()))),
                choice.title(), choice.chosenByModel());
    }

    /** The albums shown to the model: all, or an even spread of them when there are too many. */
    static List<String> shown(List<String> albums) {
        if (albums.size() <= ALBUMS_SHOWN) {
            return albums;
        }
        List<String> spread = new ArrayList<>();
        for (int i = 0; i < ALBUMS_SHOWN; i++) {
            spread.add(albums.get((int) ((long) i * albums.size() / ALBUMS_SHOWN)));
        }
        return spread;
    }

    static String prompt(String words, List<String> albums, Function<String, Optional<SmartSoundtrack.Mood>> moods) {
        return prompt(words, albums, moods, album -> List.of());
    }

    static String prompt(String words, List<String> albums, Function<String, Optional<SmartSoundtrack.Mood>> moods,
            Function<String, List<String>> given) {
        StringBuilder prompt = new StringBuilder("Someone wants a playlist from their music collection and asked, "
                + "perhaps not in English: \"" + words + "\".\n"
                + "Below is every album, numbered, by its folders (usually artist, then album), with what it was "
                + "labelled with where known: genres, decade, language sung in, moods, energy from 1 (quiet) to 5 "
                + "(loud) and occasions it suits, and in braces the owner's own labels, which weigh most. "
                + "Use what you know of the "
                + "artists too: their genre, era, country and language.\n"
                + "Choose up to " + MOST_ALBUMS + " albums that clearly suit the request, the best first: fewer is "
                + "better than one that does not fit, for a request about a time of year, a language or a genre "
                + "above all. Name the "
                + "playlist in two to five words in the language of the request. Reply only with JSON "
                + "{\"albums\": [numbers], \"title\": \"...\"}; choose none if nothing suits.\n\n");
        for (int i = 0; i < albums.size(); i++) {
            String album = albums.get(i);
            prompt.append(i + 1).append(": ").append(album.isEmpty() ? "(loose tracks)" : album.replace("/", " / "));
            moods.apply(album).ifPresent(mood -> prompt.append(" [").append(mood.described()).append(']'));
            List<String> labels = given.apply(album);
            if (!labels.isEmpty()) {
                prompt.append(" {").append(String.join(", ", labels)).append('}');
            }
            prompt.append('\n');
        }
        return prompt.toString();
    }

    private static List<Integer> numbers(JsonObject answer) {
        Set<Integer> numbers = new LinkedHashSet<>();
        answer.get("albums").ifPresent(value -> {
            if (value instanceof JsonArray list) {
                for (JsonValue item : list.elements()) {
                    if (item instanceof JsonNumber(double number)) {
                        numbers.add((int) number);
                    }
                }
            }
        });
        return List.copyOf(numbers);
    }
}
