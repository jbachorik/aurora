package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.json.JsonValue;
import mediacenter.media.AudioTags;

/**
 * Slideshow music chosen to suit the photographs. A text model labels each
 * album in the soundtrack folder once, with moods from a short list and how
 * lively it is, kept in the state folder; for a slideshow it is told what the
 * photographs are (the folder's name, when and where they were taken, the
 * lines written about them) and says which moods suit them; the albums that
 * match best are played.
 */
final class SmartSoundtrack {

    private static final Logger LOG = Logger.getLogger(SmartSoundtrack.class.getName());

    /** The moods both albums and slideshows are told in. */
    static final List<String> MOODS = List.of("calm", "cheerful", "romantic", "nostalgic", "melancholic", "epic",
            "energetic", "dark", "festive", "dreamy", "playful", "solemn");

    /** Moods that do not go together: an album with one of them does not suit a slideshow wanting the other. */
    static final Map<String, Set<String>> CLASHES = Map.of(
            "calm", Set.of("energetic", "epic"),
            "energetic", Set.of("calm", "dreamy", "solemn"),
            "cheerful", Set.of("dark", "melancholic", "solemn"),
            "playful", Set.of("dark", "solemn", "epic"),
            "festive", Set.of("dark", "melancholic"),
            "romantic", Set.of("dark"),
            "dreamy", Set.of("energetic", "dark"),
            "dark", Set.of("cheerful", "playful", "festive", "romantic"),
            "melancholic", Set.of("cheerful", "festive"),
            "solemn", Set.of("playful", "cheerful", "energetic"));

    static final String FILE = "music-labels.json";

    /** How long a slideshow's music may take to be chosen before the page plays any. */
    static final Duration CHOOSING_AT_MOST = Duration.ofSeconds(25);

    /** How often the folder's albums are looked over for ones not labelled yet. */
    static final Duration LABELLING_EVERY = Duration.ofMinutes(30);

    /** Fewer tracks than this chosen, and the next best albums are added. */
    static final int FEWEST_TRACKS = 25;

    static final int TITLES_TOLD = 15;
    static final int LINES_TOLD = 25;
    static final int PLACES_TOLD = 8;

    /** What music suits, for playlists asked for. */
    static final List<String> OCCASIONS = List.of("party", "dancing", "dinner", "relaxing", "workout", "driving",
            "focus", "sleep", "romance", "celebration", "children", "christmas");

    /**
     * What an album is like: moods, and how lively from 1 (very quiet) to 5
     * (loud and fast); and, labelled since, its genres, decade, the language
     * it is sung in ("instrumental" if none) and what it suits.
     */
    record Mood(List<String> moods, int energy, List<String> genres, String decade, String language,
            List<String> occasions) {

        Mood {
            moods = List.copyOf(moods);
            genres = List.copyOf(genres);
            decade = decade == null ? "" : decade;
            language = language == null ? "" : language;
            occasions = List.copyOf(occasions);
        }

        Mood(List<String> moods, int energy) {
            this(moods, energy, List.of(), "", "", List.of());
        }

        String text() {
            return String.join(", ", moods);
        }

        /** Whether it has more than moods and energy, as albums labelled now have. */
        boolean rich() {
            return !genres.isEmpty();
        }

        /** All of it in a few words, for the model choosing a playlist. */
        String described() {
            List<String> parts = new ArrayList<>();
            if (!genres.isEmpty()) {
                parts.add(String.join("/", genres));
            }
            if (!decade.isEmpty()) {
                parts.add(decade);
            }
            if (!language.isEmpty()) {
                parts.add(language);
            }
            parts.add(String.join(", ", moods) + "; energy " + energy);
            if (!occasions.isEmpty()) {
                parts.add("for " + String.join(", ", occasions));
            }
            return String.join(" | ", parts);
        }
    }

    /** Asks the model a question whose answer is a JSON object. */
    interface Model {
        Optional<JsonObject> answer(String prompt, String subject);
    }

    /** What is told about a slideshow's photographs. */
    record Photographs(String name, int count, List<Long> taken, List<String> places, List<String> lines) {
    }

    /**
     * A slideshow's music.
     *
     * @param tracks   the tracks chosen, relative to the soundtrack folder; all of them when nothing could be chosen
     * @param mood     what was chosen for, when it was
     * @param choosing whether the choice is still being made: ask again shortly
     */
    record Choice(List<String> tracks, Optional<Mood> mood, boolean choosing) {
    }

    private record Asked(CompletableFuture<Optional<Mood>> mood, Instant at) {
    }

    private final Path file;
    private final Model model;
    private final Clock clock;
    private final Map<String, Mood> labels = new TreeMap<>();
    private final Map<String, Asked> slideshows = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Asked> eldest) {
            return size() > 64;
        }
    };
    private boolean labelling;
    private final Activity activity = new Activity();
    private Instant labelledAt;

    SmartSoundtrack(Path stateDirectory, Model model, Clock clock) {
        this.file = stateDirectory.resolve(FILE);
        this.model = model;
        this.clock = clock;
        read();
        activity.waiting("Starts when a slideshow plays music", 0, 0, Optional.empty());
    }

    // -- the albums --------------------------------------------------------------------

    /** The tracks grouped by the folder holding them, relative to the soundtrack folder. */
    static Map<String, List<String>> albums(List<String> tracks) {
        Map<String, List<String>> albums = new LinkedHashMap<>();
        for (String track : tracks) {
            int slash = track.lastIndexOf('/');
            albums.computeIfAbsent(slash < 0 ? "" : track.substring(0, slash), key -> new ArrayList<>()).add(track);
        }
        return albums;
    }

    /** What an album in the folder was labelled with, if it was. */
    synchronized Optional<Mood> labelOf(Path folder, String album) {
        return Optional.ofNullable(labels.get(key(folder, album)));
    }

    /** Sets the albums not labelled yet to be, in the background, unless that was done lately. */
    void label(Path folder, List<String> tracks) {
        synchronized (this) {
            Instant now = clock.instant();
            if (labelling || tracks.isEmpty()
                    || labelledAt != null && Duration.between(labelledAt, now).compareTo(LABELLING_EVERY) < 0) {
                return;
            }
            labelling = true;
            labelledAt = now;
        }
        Thread.ofVirtual().name("labelling-music").start(() -> {
            try {
                labelAll(folder, tracks);
            } finally {
                synchronized (this) {
                    labelling = false;
                }
            }
        });
    }

    /** What the albums' labelling is doing, for the status page. */
    Activity activity() {
        return activity;
    }

    private void labelAll(Path folder, List<String> tracks) {
        int done = 0;
        Map<String, List<String>> albums = albums(tracks);
        int looked = 0;
        for (Map.Entry<String, List<String>> album : albums.entrySet()) {
            looked++;
            String key = key(folder, album.getKey());
            synchronized (this) {
                // Labelled before with moods only: labelled again, the old label kept until then.
                Mood known = labels.get(key);
                if (known != null && known.rich()) {
                    continue;
                }
            }
            activity.working(String.format("Labelling albums: %,d of %,d looked at", looked, albums.size()),
                    looked, albums.size());
            Optional<Mood> mood = labelAlbum(folder, album.getKey(), album.getValue());
            if (mood.isPresent()) {
                synchronized (this) {
                    labels.put(key, mood.get());
                }
                if (++done % 10 == 0) {
                    save();
                }
            }
        }
        if (done > 0) {
            save();
            int labelled = done;
            LOG.info(() -> "Labelled " + labelled + " albums of the slideshows' music");
        }
        activity.waiting(String.format("%,d albums looked at, %,d labelled now; looked at again when a slideshow"
                + " plays music, at most every %d minutes", albums.size(), done, LABELLING_EVERY.toMinutes()),
                albums.size(), albums.size(), Optional.empty());
    }

    private Optional<Mood> labelAlbum(Path folder, String relative, List<String> tracks) {
        List<String> folders = new ArrayList<>(relative.isEmpty()
                ? List.of(String.valueOf(folder.getFileName()))
                : List.of(relative.split("/")));
        Path first = folder.resolve(tracks.getFirst());
        AudioTags.Tags tags = AudioTags.read(first);
        Optional<MusicIdentity.Album> album = MusicIdentity.album(folders, Optional.of(first));
        String artist = album.map(MusicIdentity.Album::artist)
                .or(() -> tags.artist()).or(() -> MusicIdentity.artist(folders)).orElse(folders.getFirst());
        String name = album.map(MusicIdentity.Album::album).or(() -> tags.album()).orElse(folders.getLast());
        List<String> titles = tracks.stream().limit(TITLES_TOLD)
                .map(track -> MusicFiles.title(track.substring(track.lastIndexOf('/') + 1), folders))
                .toList();
        return model.answer(albumPrompt(artist, name, tags.genre(), titles), artist + " – " + name)
                .flatMap(SmartSoundtrack::mood);
    }

    static String albumPrompt(String artist, String album, Optional<String> genre, List<String> titles) {
        return "Music is being labelled so that it can be chosen to suit a slideshow of family photographs.\n"
                + "Artist: " + artist + "\nAlbum: " + album + "\n"
                + genre.map(value -> "Genre: " + value + "\n").orElse("")
                + "Tracks: " + String.join("; ", titles) + "\n"
                + "Answer with JSON only: {\"moods\": [one to three of " + String.join(", ", MOODS) + "], "
                + "\"energy\": a number from 1 (very quiet) to 5 (loud and fast), "
                + "\"genres\": [one to three lower-case genres, the most fitting first, e.g. \"jazz\", \"folk rock\"], "
                + "\"decade\": the decade it was made, e.g. \"1980s\", "
                + "\"language\": the language it is sung in, in English, or \"instrumental\", "
                + "\"occasions\": [up to three of " + String.join(", ", OCCASIONS) + "]}. "
                + "If you do not know this music, judge by its names and genre.";
    }

    /** The moods and liveliness in an answer, the moods only those on the list. */
    static Optional<Mood> mood(JsonObject answer) {
        Set<String> moods = new LinkedHashSet<>();
        answer.get("moods").ifPresent(value -> {
            if (value instanceof JsonArray list) {
                for (JsonValue item : list.elements()) {
                    if (item instanceof JsonString text) {
                        String mood = text.value().strip().toLowerCase(Locale.ROOT);
                        if (MOODS.contains(mood) && moods.size() < 3) {
                            moods.add(mood);
                        }
                    }
                }
            }
        });
        if (moods.isEmpty()) {
            return Optional.empty();
        }
        int energy = answer.get("energy")
                .map(value -> value instanceof JsonNumber number ? (int) Math.round(number.value()) : 3)
                .orElse(3);
        List<String> genres = words(answer, "genres", null, 3);
        List<String> occasions = words(answer, "occasions", OCCASIONS, 3);
        String decade = answer.nonBlankString("decade").map(String::strip)
                .filter(text -> text.matches("\\d{4}s")).orElse("");
        String language = answer.nonBlankString("language").map(text -> text.strip().toLowerCase(Locale.ROOT))
                .orElse("");
        return Optional.of(new Mood(List.copyOf(moods), Math.max(1, Math.min(5, energy)), genres, decade, language,
                occasions));
    }

    /** Lower-case words in a list in the answer, only those allowed if a list of them is given. */
    private static List<String> words(JsonObject answer, String name, List<String> allowed, int most) {
        Set<String> words = new LinkedHashSet<>();
        answer.get(name).ifPresent(value -> {
            if (value instanceof JsonArray list) {
                for (JsonValue item : list.elements()) {
                    if (item instanceof JsonString text && words.size() < most) {
                        String word = text.value().strip().toLowerCase(Locale.ROOT);
                        if (!word.isEmpty() && (allowed == null || allowed.contains(word))) {
                            words.add(word);
                        }
                    }
                }
            }
        });
        return List.copyOf(words);
    }

    synchronized int labelled() {
        return labels.size();
    }

    /** What every album labelled was labelled with. */
    synchronized List<Mood> labelsKnown() {
        return List.copyOf(labels.values());
    }

    /** What every album labelled was labelled with, by its folder relative to the music's. */
    synchronized Map<String, Mood> labelsByAlbum() {
        return byAlbum(labels);
    }

    /** The labels kept in the state folder by album, read without labelling more. */
    static Map<String, Mood> labelsByAlbumIn(Path stateDirectory) {
        return byAlbum(read(stateDirectory.resolve(FILE)));
    }

    private static Map<String, Mood> byAlbum(Map<String, Mood> labels) {
        Map<String, Mood> albums = new LinkedHashMap<>();
        labels.forEach((key, mood) -> albums.put(key.substring(key.indexOf('|') + 1), mood));
        return albums;
    }

    // -- a slideshow --------------------------------------------------------------------

    /**
     * The music for a slideshow: the albums suiting its photographs, once
     * the model has said what suits them; until then, while that is asked,
     * none and still choosing; all the tracks when nothing can be chosen.
     */
    Choice choose(String slideshow, Path folder, List<String> tracks, Supplier<Photographs> photographs,
            int liveliest) {
        Asked asked;
        synchronized (this) {
            asked = slideshows.get(slideshow);
            if (asked == null || asked.mood().isDone() && asked.mood().join().isEmpty()
                    && Duration.between(asked.at(), clock.instant()).compareTo(LABELLING_EVERY) > 0) {
                asked = new Asked(CompletableFuture.supplyAsync(() -> slideshowMood(photographs.get()),
                        command -> Thread.ofVirtual().name("choosing-music").start(command)), clock.instant());
                slideshows.put(slideshow, asked);
            }
        }
        if (!asked.mood().isDone()) {
            if (Duration.between(asked.at(), clock.instant()).compareTo(CHOOSING_AT_MOST) < 0) {
                return new Choice(List.of(), Optional.empty(), true);
            }
            return new Choice(tracks, Optional.empty(), false);
        }
        // Slideshow music stays in the background: the model's wish is calmed to the liveliest allowed.
        Optional<Mood> mood = asked.mood().join().map(wanted -> wanted.energy() <= liveliest ? wanted
                : new Mood(wanted.moods(), liveliest, wanted.genres(), wanted.decade(), wanted.language(),
                        wanted.occasions()));
        if (mood.isEmpty()) {
            return new Choice(tracks, Optional.empty(), false);
        }
        Map<String, Mood> known;
        synchronized (this) {
            known = new TreeMap<>(labels);
        }
        List<String> chosen = chosen(mood.get(), albums(tracks), relative -> Optional.ofNullable(known.get(key(folder, relative))));
        return new Choice(chosen.isEmpty() ? tracks : chosen, mood, false);
    }

    private Optional<Mood> slideshowMood(Photographs photographs) {
        try {
            return model.answer(slideshowPrompt(photographs), photographs.name()).flatMap(SmartSoundtrack::mood);
        } catch (RuntimeException e) {
            LOG.log(Level.INFO, "Could not choose the music for " + photographs.name(), e);
            return Optional.empty();
        }
    }

    static String slideshowPrompt(Photographs photographs) {
        StringBuilder prompt = new StringBuilder(
                "Music is to be chosen for a slideshow of family photographs.\n");
        prompt.append("Folder: ").append(photographs.name()).append('\n');
        prompt.append("Photographs: ").append(photographs.count()).append('\n');
        when(photographs.taken()).ifPresent(text -> prompt.append("Taken: ").append(text).append('\n'));
        if (!photographs.places().isEmpty()) {
            prompt.append("Places: ").append(String.join("; ", photographs.places())).append('\n');
        }
        if (!photographs.lines().isEmpty()) {
            prompt.append("Some of them:\n");
            photographs.lines().forEach(line -> prompt.append("- ").append(line).append('\n'));
        }
        prompt.append("Answer with JSON only: {\"moods\": [one to three of ").append(String.join(", ", MOODS))
                .append("], \"energy\": a number from 1 (very quiet) to 5 (loud and fast)}, the music that would")
                .append(" suit watching these photographs.");
        return prompt.toString();
    }

    /** "July to August 2019, summer", from when the photographs were taken. */
    static Optional<String> when(List<Long> taken) {
        List<LocalDate> dates = taken.stream().filter(time -> time > 0)
                .map(time -> Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate())
                .sorted().toList();
        if (dates.isEmpty()) {
            return Optional.empty();
        }
        LocalDate first = dates.getFirst();
        LocalDate last = dates.getLast();
        String from = month(first) + (first.getYear() == last.getYear() ? "" : " " + first.getYear());
        String to = month(last) + " " + last.getYear();
        String span = from.equals(month(last)) ? to : from + " to " + to;
        Set<String> seasons = new LinkedHashSet<>();
        dates.forEach(date -> seasons.add(season(date)));
        return Optional.of(span + (seasons.size() <= 2 ? ", " + String.join(" and ", seasons) : ""));
    }

    private static String month(LocalDate date) {
        return date.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
    }

    private static String season(LocalDate date) {
        return switch (date.getMonthValue()) {
            case 12, 1, 2 -> "winter";
            case 3, 4, 5 -> "spring";
            case 6, 7, 8 -> "summer";
            default -> "autumn";
        };
    }

    /**
     * The tracks of the albums that suit the mood: each scored by the moods
     * it shares with it, less those that clash with it and how far apart
     * they are in liveliness. Only albums that come out ahead are played: the best,
     * and the next best until there are enough tracks.
     */
    static List<String> chosen(Mood wanted, Map<String, List<String>> albums,
            Function<String, Optional<Mood>> label) {
        record Scored(String album, int score) {
        }
        List<Scored> scored = new ArrayList<>();
        for (String album : albums.keySet()) {
            label.apply(album).ifPresent(mood -> {
                int shared = (int) mood.moods().stream().filter(wanted.moods()::contains).count();
                int clashing = (int) mood.moods().stream()
                        .filter(own -> wanted.moods().stream().anyMatch(other -> clash(own, other)))
                        .count();
                int score = shared * 3 - clashing * 3 - 2 * Math.abs(mood.energy() - wanted.energy());
                if (shared > 0 && score > 0) {
                    scored.add(new Scored(album, score));
                }
            });
        }
        scored.sort(Comparator.comparingInt(Scored::score).reversed());
        List<String> tracks = new ArrayList<>();
        int best = scored.isEmpty() ? 0 : scored.getFirst().score();
        for (Scored album : scored) {
            if (album.score() < best && tracks.size() >= FEWEST_TRACKS) {
                break;
            }
            tracks.addAll(albums.get(album.album()));
        }
        return List.copyOf(tracks);
    }

    /** Whether the two moods do not go together, whichever way round the list has them. */
    static boolean clash(String one, String other) {
        return CLASHES.getOrDefault(one, Set.of()).contains(other) || CLASHES.getOrDefault(other, Set.of()).contains(one);
    }

    // -- what is kept --------------------------------------------------------------------

    private static String key(Path folder, String relative) {
        return folder.toAbsolutePath().normalize() + "|" + relative;
    }

    private void read() {
        labels.putAll(read(file));
    }

    /**
     * The albums' labels kept in the state folder, read without labelling
     * more: what was labelled while the model was set up still counts.
     */
    static List<Mood> labelsIn(Path stateDirectory) {
        return List.copyOf(read(stateDirectory.resolve(FILE)).values());
    }

    private static Map<String, Mood> read(Path file) {
        Map<String, Mood> read = new TreeMap<>();
        if (!Files.isRegularFile(file)) {
            return read;
        }
        try {
            JsonObject document = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            for (Map.Entry<String, JsonValue> entry : document.members().entrySet()) {
                if (entry.getValue() instanceof JsonObject label) {
                    mood(label).ifPresent(mood -> read.put(entry.getKey(), mood));
                }
            }
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not read the music's labels in " + file, e);
        }
        return read;
    }

    private void save() {
        Map<String, JsonValue> document = new LinkedHashMap<>();
        synchronized (this) {
            labels.forEach((key, mood) -> {
                Map<String, JsonValue> label = new LinkedHashMap<>();
                label.put("moods", new JsonArray(mood.moods().stream().<JsonValue>map(JsonString::new).toList()));
                label.put("energy", new JsonNumber(mood.energy()));
                if (mood.rich()) {
                    label.put("genres", new JsonArray(mood.genres().stream().<JsonValue>map(JsonString::new).toList()));
                    label.put("decade", new JsonString(mood.decade()));
                    label.put("language", new JsonString(mood.language()));
                    label.put("occasions",
                            new JsonArray(mood.occasions().stream().<JsonValue>map(JsonString::new).toList()));
                }
                document.put(key, new JsonObject(label));
            });
        }
        try {
            Files.createDirectories(file.getParent());
            Path written = file.resolveSibling(FILE + ".tmp");
            Files.writeString(written, Json.write(new JsonObject(document)), StandardCharsets.UTF_8);
            Files.move(written, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not keep the music's labels in " + file, e);
        }
    }

    /** The places named most often first, a few of them. */
    static List<String> commonest(Collection<String> places) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        places.forEach(place -> counts.merge(place, 1, Integer::sum));
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(PLACES_TOLD).map(Map.Entry::getKey).toList();
    }
}
