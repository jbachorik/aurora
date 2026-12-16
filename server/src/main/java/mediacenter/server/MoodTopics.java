package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * Ready-made playlists and slideshows to pick by mood, without typing: the
 * text model is shown what the music's albums and the photographs were
 * labelled with, counted, and proposes a handful of broad topics; each is
 * then chosen for as a typed request would be, ahead of time, and kept in
 * the state folder. They are made again once many more have been labelled.
 */
final class MoodTopics {

    private static final Logger LOG = Logger.getLogger(MoodTopics.class.getName());

    static final String FILE = "mood-topics.json";

    /** Topics asked for; the model is held to this many at most. */
    static final int FEWEST = 5;
    static final int MOST = 10;

    /** Labelled albums and photographs needed before topics are worth making. */
    static final int FEWEST_ALBUMS = 20;
    static final int FEWEST_PHOTOS = 200;

    /** A topic with less than this is dropped: too little to pick. */
    static final int SMALLEST_ALBUMS = 3;
    static final int SMALLEST_PHOTOS = 30;

    /** Made again once this many times as much is labelled as when they were made. */
    static final double GROWN = 1.25;

    /** Labels of a kind told to the model, the commonest first. */
    static final int LABELS_TOLD = 60;

    /** How often to look whether they should be made again, and the rest between the model's answers. */
    static final Duration AGAIN = Duration.ofHours(6);

    /** How soon to look again while the music is still being found, or too little is labelled yet. */
    static final Duration SOON = Duration.ofMinutes(10);
    static final Duration REST = Duration.ofSeconds(5);

    /** A topic to pick: its name, the request it stands for, and what was chosen for it. */
    record MusicTopic(String title, String request, List<String> albums) {
        MusicTopic {
            albums = List.copyOf(albums);
        }
    }

    record PhotoTopic(String title, String request, PhotoSearch.Filter filter) {
    }

    /** Topics as made: how much was labelled then, and when. */
    record Made<T>(List<T> topics, long basis, Instant at) {
        Made {
            topics = List.copyOf(topics);
        }

        static <T> Made<T> none() {
            return new Made<>(List.of(), 0, Instant.EPOCH);
        }
    }

    /** The music the topics are made from: its tracks, by its folder, and what its albums were labelled with. */
    record Music(List<String> tracks, Function<String, Optional<SmartSoundtrack.Mood>> moods,
            Function<String, List<String>> given) {
    }

    /** A proposal of the model's, before anything is chosen for it. */
    record Proposal(String title, String request) {
    }

    private final Path file;
    private final Optional<SmartSoundtrack.Model> model;
    private final MusicPlaylist playlists;
    private final PhotoSearch search;
    private final Supplier<Optional<Music>> music;
    private final Supplier<Map<Path, PhotoNotes.Labelled>> photos;
    private final ZoneId zone;
    private final Clock clock;
    private final Duration rest;
    private final Activity activity = new Activity();
    private volatile Made<MusicTopic> musicTopics = Made.none();
    private volatile Made<PhotoTopic> photoTopics = Made.none();
    private volatile Thread thread;

    /**
     * @param music  the labelled music, once its tracks are all found
     * @param photos every labelled photograph
     */
    MoodTopics(Path stateDirectory, Optional<SmartSoundtrack.Model> model, MusicPlaylist playlists,
            PhotoSearch search, Supplier<Optional<Music>> music, Supplier<Map<Path, PhotoNotes.Labelled>> photos,
            ZoneId zone, Clock clock) {
        this(stateDirectory, model, playlists, search, music, photos, zone, clock, REST);
    }

    /** @param rest the rest between the model's answers, none in tests */
    MoodTopics(Path stateDirectory, Optional<SmartSoundtrack.Model> model, MusicPlaylist playlists,
            PhotoSearch search, Supplier<Optional<Music>> music, Supplier<Map<Path, PhotoNotes.Labelled>> photos,
            ZoneId zone, Clock clock, Duration rest) {
        this.rest = rest;
        this.file = stateDirectory.resolve(FILE);
        this.model = model;
        this.playlists = playlists;
        this.search = search;
        this.music = music;
        this.photos = photos;
        this.zone = zone;
        this.clock = clock;
        read();
    }

    List<MusicTopic> music() {
        return musicTopics.topics();
    }

    List<PhotoTopic> photos() {
        return photoTopics.topics();
    }

    Optional<MusicTopic> music(String title) {
        return music().stream().filter(topic -> topic.title().equals(title)).findFirst();
    }

    Optional<PhotoTopic> photos(String title) {
        return photos().stream().filter(topic -> topic.title().equals(title)).findFirst();
    }

    /** What the making is doing, for the status page. */
    Activity activity() {
        return activity;
    }

    void start() {
        if (model.isEmpty()) {
            return;
        }
        thread = Thread.ofVirtual().name("mood-topics").start(this::run);
    }

    void stop() {
        Thread running = thread;
        if (running != null) {
            running.interrupt();
        }
    }

    private void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                boolean ready = refreshMusic() & refreshPhotos();
                Duration next = ready ? AGAIN : SOON;
                activity.waiting(music().size() + " playlists and " + photos().size()
                        + " slideshows to pick by mood; made again once much more is labelled", 0, 0,
                        Optional.of(next));
                Thread.sleep(next);
            }
        } catch (InterruptedException e) {
            // Stopped with the server; what was made is kept.
        } catch (RuntimeException e) {
            LOG.log(Level.INFO, "Making the topics to pick by mood failed", e);
        }
    }

    /**
     * Makes the music's topics again where there are none yet, or much more is
     * labelled than then.
     *
     * @return false while the music is still being found, or too little of it is labelled
     */
    boolean refreshMusic() throws InterruptedException {
        Optional<Music> found = music.get();
        if (found.isEmpty()) {
            return false;
        }
        Music library = found.get();
        Map<String, SmartSoundtrack.Mood> labelled = new TreeMap<>();
        for (String album : SmartSoundtrack.albums(library.tracks()).keySet()) {
            library.moods().apply(album).ifPresent(mood -> labelled.put(album, mood));
        }
        if (!due(labelled.size(), FEWEST_ALBUMS, musicTopics)) {
            return labelled.size() >= FEWEST_ALBUMS;
        }
        activity.working("Proposing playlists to pick by mood", 0, 0);
        List<Proposal> proposals = model.flatMap(ask -> ask.answer(musicPrompt(labelled), "music topics"))
                .map(MoodTopics::proposals).orElse(List.of());
        List<MusicTopic> made = new ArrayList<>();
        for (Proposal proposal : proposals) {
            activity.working("Choosing the music for “" + proposal.title() + "”", made.size(),
                    proposals.size());
            Thread.sleep(rest);
            MusicPlaylist.Choice choice = playlists.choose(proposal.request(), library.tracks(), library.moods(),
                    library.given());
            if (choice.chosenByModel() && choice.albums().size() >= SMALLEST_ALBUMS) {
                made.add(new MusicTopic(proposal.title(), proposal.request(), choice.albums()));
            }
        }
        if (!made.isEmpty()) {
            musicTopics = new Made<>(made, labelled.size(), clock.instant());
            save();
            LOG.info(() -> "Made " + made.size() + " playlists to pick by mood");
        }
        return true;
    }

    /**
     * Makes the photographs' topics again where there are none yet, or many
     * more are labelled than then.
     *
     * @return false while too few are labelled
     */
    boolean refreshPhotos() throws InterruptedException {
        Map<Path, PhotoNotes.Labelled> labels = photos.get();
        if (!due(labels.size(), FEWEST_PHOTOS, photoTopics)) {
            return labels.size() >= FEWEST_PHOTOS;
        }
        activity.working("Proposing slideshows to pick by mood", 0, 0);
        List<Proposal> proposals = model.flatMap(ask -> ask.answer(photoPrompt(labels, zone), "photograph topics"))
                .map(MoodTopics::proposals).orElse(List.of());
        List<PhotoTopic> made = new ArrayList<>();
        for (Proposal proposal : proposals) {
            activity.working("Finding the photographs for “" + proposal.title() + "”", made.size(),
                    proposals.size());
            Thread.sleep(rest);
            Optional<PhotoSearch.Filter> filter = search.filterFor(proposal.request());
            if (filter.isPresent() && search.count(filter.get()) >= SMALLEST_PHOTOS) {
                made.add(new PhotoTopic(proposal.title(), proposal.request(), filter.get()));
            }
        }
        if (!made.isEmpty()) {
            photoTopics = new Made<>(made, labels.size(), clock.instant());
            save();
            LOG.info(() -> "Made " + made.size() + " slideshows to pick by mood");
        }
        return true;
    }

    /** Whether topics should be made: enough is labelled, and there are none, or much more is labelled than then. */
    static boolean due(long labelled, long fewest, Made<?> made) {
        return labelled >= fewest && (made.topics().isEmpty() || labelled >= made.basis() * GROWN);
    }

    static String musicPrompt(Map<String, SmartSoundtrack.Mood> albums) {
        Map<String, Integer> moods = new HashMap<>();
        Map<String, Integer> genres = new HashMap<>();
        Map<String, Integer> occasions = new HashMap<>();
        Map<String, Integer> decades = new HashMap<>();
        Map<String, Integer> languages = new HashMap<>();
        Map<String, Integer> energies = new HashMap<>();
        for (SmartSoundtrack.Mood mood : albums.values()) {
            mood.moods().forEach(name -> count(moods, name));
            mood.genres().forEach(name -> count(genres, name));
            mood.occasions().forEach(name -> count(occasions, name));
            count(decades, mood.decade());
            count(languages, mood.language());
            count(energies, String.valueOf(mood.energy()));
        }
        return "Someone wants a handful of ready-made playlists from their music collection, to pick one by "
                + "their mood or the moment without typing. Below is what its " + albums.size()
                + " albums were labelled with, each label with how many albums have it.\n"
                + "Propose " + FEWEST + " to " + MOST + " playlists, broad and clearly different from each other, "
                + "each one something many of the albums suit: a mood, an energy, a time of day, an occasion, a "
                + "genre or an era; together they should cover most of the collection. For each give a title of "
                + "two to four English words and a request: one English sentence saying what to play, as someone "
                + "would ask for it. Reply only with JSON {\"topics\": [{\"title\": \"...\", \"request\": \"...\"}]}."
                + "\n\nMoods: " + counted(moods) + "\nEnergy, 1 (quiet) to 5 (loud): " + counted(energies)
                + "\nGenres: " + counted(genres) + "\nOccasions: " + counted(occasions)
                + "\nDecades: " + counted(decades) + "\nLanguages sung in: " + counted(languages) + "\n";
    }

    static String photoPrompt(Map<Path, PhotoNotes.Labelled> photos, ZoneId zone) {
        Map<String, Integer> tags = new HashMap<>();
        Map<String, Integer> countries = new HashMap<>();
        Map<String, Integer> seasons = new HashMap<>();
        int alone = 0;
        int withPeople = 0;
        for (PhotoNotes.Labelled label : photos.values()) {
            new LinkedHashSet<>(label.tags()).forEach(tag -> count(tags, tag.strip().toLowerCase(Locale.ROOT)));
            label.place().map(place -> place.substring(place.lastIndexOf(',') + 1).strip())
                    .ifPresent(country -> count(countries, country));
            if (label.taken() > 0) {
                int month = Instant.ofEpochMilli(label.taken()).atZone(zone).getMonthValue();
                count(seasons, month <= 2 || month == 12 ? "winter" : month <= 5 ? "spring" : month <= 8 ? "summer"
                        : "autumn");
            }
            if (label.people() > 0) {
                withPeople++;
            } else {
                alone++;
            }
        }
        return "Someone wants a handful of ready-made slideshows from their family photographs, to pick one by "
                + "their mood without typing. Below is what its " + photos.size() + " photographs were labelled "
                + "with, each label with how many photographs have it.\n"
                + "Propose " + FEWEST + " to " + MOST + " slideshows, broad and clearly different from each other, "
                + "each with many photographs: what is seen, a kind of place, a season, people or none, or a mood "
                + "(for one: the sea and beaches; snow and mountains; celebrations with family) rather than one "
                + "trip or one year. For each give a title of two to four English words and a request: one "
                + "English sentence saying what to show, as someone would ask for it. Reply only with JSON "
                + "{\"topics\": [{\"title\": \"...\", \"request\": \"...\"}]}.\n\n"
                + "Tags: " + counted(tags) + "\nCountries: " + counted(countries) + "\nSeasons: " + counted(seasons)
                + "\nWith people: " + withPeople + ", without: " + alone + "\n";
    }

    private static void count(Map<String, Integer> counts, String name) {
        if (name != null && !name.isBlank()) {
            counts.merge(name.strip(), 1, Integer::sum);
        }
    }

    /** "calm 40, cheerful 31, …": the commonest first, as many as are told. */
    static String counted(Map<String, Integer> counts) {
        if (counts.isEmpty()) {
            return "(none)";
        }
        return String.join(", ", counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(LABELS_TOLD).map(entry -> entry.getKey() + " " + entry.getValue()).toList());
    }

    /** The model's proposals: titled, asked for, none twice, at most {@link #MOST}. */
    static List<Proposal> proposals(JsonObject answer) {
        List<Proposal> found = new ArrayList<>();
        Set<String> titles = new LinkedHashSet<>();
        if (answer.members().get("topics") instanceof JsonArray topics) {
            for (JsonValue value : topics.elements()) {
                if (value instanceof JsonObject topic && found.size() < MOST) {
                    Optional<String> title = topic.nonBlankString("title").map(String::strip);
                    Optional<String> request = topic.nonBlankString("request").map(String::strip);
                    if (title.isPresent() && request.isPresent()
                            && titles.add(title.get().toLowerCase(Locale.ROOT))) {
                        found.add(new Proposal(title.get(), request.get()));
                    }
                }
            }
        }
        return found;
    }

    private synchronized void save() {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("music", made(musicTopics, topic -> {
            Map<String, JsonValue> item = topic(topic.title(), topic.request());
            item.put("albums", new JsonArray(topic.albums().stream().<JsonValue>map(JsonString::new).toList()));
            return item;
        }));
        members.put("photos", made(photoTopics, topic -> {
            Map<String, JsonValue> item = topic(topic.title(), topic.request());
            item.put("filter", PhotoSearch.json(topic.filter()));
            return item;
        }));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the topics in " + file + ": " + e.getMessage());
        }
    }

    private static <T> JsonObject made(Made<T> made, Function<T, Map<String, JsonValue>> item) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("basis", new JsonNumber(made.basis()));
        members.put("at", new JsonNumber(made.at().toEpochMilli()));
        members.put("topics", new JsonArray(made.topics().stream().<JsonValue>map(topic -> new JsonObject(
                item.apply(topic))).toList()));
        return new JsonObject(members);
    }

    private static Map<String, JsonValue> topic(String title, String request) {
        Map<String, JsonValue> item = new LinkedHashMap<>();
        item.put("title", new JsonString(title));
        item.put("request", new JsonString(request));
        return item;
    }

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            JsonObject kept = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (kept.members().get("music") instanceof JsonObject made) {
                musicTopics = read(made, item -> item.members().get("albums") instanceof JsonArray albums
                        ? Optional.of(albums.elements().stream().filter(JsonString.class::isInstance)
                                .map(album -> ((JsonString) album).value()).toList())
                        : Optional.<List<String>>empty(),
                        (title, request, albums) -> new MusicTopic(title, request, albums));
            }
            if (kept.members().get("photos") instanceof JsonObject made) {
                photoTopics = read(made, item -> item.members().get("filter") instanceof JsonObject filter
                        ? Optional.of(PhotoSearch.filter(filter)) : Optional.<PhotoSearch.Filter>empty(),
                        (title, request, filter) -> new PhotoTopic(title, request, filter));
            }
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not read the topics in " + file);
        }
    }

    @FunctionalInterface
    private interface Topic<C, T> {
        T of(String title, String request, C chosen);
    }

    private static <C, T> Made<T> read(JsonObject made, Function<JsonObject, Optional<C>> chosen, Topic<C, T> topic) {
        List<T> topics = new ArrayList<>();
        if (made.members().get("topics") instanceof JsonArray items) {
            for (JsonValue value : items.elements()) {
                if (value instanceof JsonObject item) {
                    Optional<String> title = item.nonBlankString("title");
                    Optional<String> request = item.nonBlankString("request");
                    Optional<C> found = chosen.apply(item);
                    if (title.isPresent() && request.isPresent() && found.isPresent()) {
                        topics.add(topic.of(title.get(), request.get(), found.get()));
                    }
                }
            }
        }
        long basis = made.members().get("basis") instanceof JsonNumber(double value) ? (long) value : 0;
        Instant at = made.members().get("at") instanceof JsonNumber(double value)
                ? Instant.ofEpochMilli((long) value) : Instant.EPOCH;
        return new Made<>(topics, basis, at);
    }
}
