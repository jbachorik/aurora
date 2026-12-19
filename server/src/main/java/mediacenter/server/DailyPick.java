package mediacenter.server;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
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
import mediacenter.scrape.Recommendation;

/**
 * Today's pick: a few films and a few series the library does not have,
 * chosen for the taste the library shows. Nothing is fetched but their
 * names, stories and posters.
 *
 * <p>Each day some of the library's titles are taken as seeds, those watched
 * to the end most often, and the metadata database is asked what it
 * recommends to those who liked each. What the library has, what was
 * offered on an earlier day, what was turned down and what few people liked
 * are left out; what several seeds lead to comes first. Where a text model
 * is set up it chooses among the best of them, told the library's taste
 * and what was turned down, and says in a line why each fits; without one
 * the best are taken as they rank.
 *
 * <p>"Not for me" takes a title out for good, puts a spare in its place,
 * and teaches the next days: the titles that led to it count for less as
 * seeds, and the model is told what was turned down. The day's choice, the
 * titles offered so far and those turned down are kept in the state folder.
 */
final class DailyPick {

    private static final Logger LOG = Logger.getLogger(DailyPick.class.getName());

    static final String FILE = "daily-pick.json";

    /** How many of each kind are offered a day. */
    static final int PER_KIND = 5;
    /** How many more of each kind are kept to stand in for those turned down. */
    static final int SPARES = 5;
    /** How many of the library's titles of each kind are asked about a day. */
    static final int SEEDS = 24;
    /** How many of the best the model chooses among. */
    static final int SHORTLIST = 24;
    /** Below this average of votes, out of ten, a title is not offered. */
    static final double LEAST_RATING = 6.8;
    /** How many of the library's titles the model is told of, beside those watched to the end. */
    private static final int TASTE_SAMPLE = 30;
    /** How many of those watched to the end the model is told of. */
    private static final int TASTE_FINISHED = 40;
    /** How many of the titles turned down the model is told of, the latest first. */
    private static final int TOLD_TURNED_DOWN = 30;
    /** How much of a story the model reads. */
    private static final int STORY_READ = 220;

    /** Films or series: each has its own recommendations and its own picks. */
    enum Kind {
        FILM("film", 300),
        SERIES("series", 150);

        final String word;
        /** Fewer votes than this and the rating says too little: a new release nobody has seen yet. */
        final long leastVotes;

        Kind(String word, long leastVotes) {
            this.word = word;
            this.leastVotes = leastVotes;
        }

        static Optional<Kind> named(String word) {
            for (Kind kind : values()) {
                if (kind.word.equals(word)) {
                    return Optional.of(kind);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * A title of the library, as the metadata database knows it.
     *
     * @param title  its name, with its year where known
     * @param weight how much it says of the taste: 3 watched to the end, 2
     *               started, 1 only kept
     */
    record Owned(Kind kind, long id, String title, int weight) {
    }

    /** What the database recommends to those who liked a title; empty when it cannot be asked. */
    interface Recommender {
        Optional<List<Recommendation>> recommended(Kind kind, long id);
    }

    /**
     * A title offered.
     *
     * @param why     a line on why it fits
     * @param because the library's titles it was recommended for
     */
    record Pick(Kind kind, Recommendation title, String why, List<String> because) {
    }

    /** A title turned down, and the library's titles that had led to it. */
    record TurnedDown(Kind kind, long id, String title, List<String> because) {
    }

    /** The day's picks, and whether a newer choice is still being made. */
    record Today(List<Pick> picks, boolean pending) {
    }

    private final Path file;
    private final Supplier<List<Owned>> library;
    private final Recommender recommender;
    private final Optional<SmartSoundtrack.Model> model;
    private final Clock clock;
    private final AtomicBoolean making = new AtomicBoolean();

    private LocalDate day;
    private List<Pick> picks = List.of();
    private List<Pick> spares = List.of();
    /** Every title offered so far, by its kind and id, as "film:27205". */
    private final Set<String> offered = new LinkedHashSet<>();
    private final List<TurnedDown> turnedDown = new ArrayList<>();

    DailyPick(Path stateDirectory, Supplier<List<Owned>> library, Recommender recommender,
            Optional<SmartSoundtrack.Model> model, Clock clock) {
        this.file = stateDirectory.resolve(FILE);
        this.library = library;
        this.recommender = recommender;
        this.model = model;
        this.clock = clock;
        read();
    }

    /**
     * The day's picks. A day without them yet has them made behind the
     * answer, which meanwhile holds the last day's and says it is pending.
     */
    Today today() {
        LocalDate now = LocalDate.now(clock);
        synchronized (this) {
            if (now.equals(day)) {
                return new Today(picks, false);
            }
        }
        if (making.compareAndSet(false, true)) {
            Thread.ofVirtual().name("daily-pick").start(() -> {
                try {
                    make(now);
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, e, () -> "Today's pick could not be made");
                } finally {
                    making.set(false);
                }
            });
        }
        synchronized (this) {
            return new Today(picks, true);
        }
    }

    /**
     * Turns a title down: it goes for good, a spare of its kind takes its
     * place, and its seeds count for less from the next day.
     *
     * @return whether it was among the day's picks
     */
    synchronized boolean turnDown(Kind kind, long id) {
        Optional<Pick> found = picks.stream()
                .filter(pick -> pick.kind() == kind && pick.title().id() == id).findFirst();
        if (found.isEmpty()) {
            return false;
        }
        turnedDown.add(new TurnedDown(kind, id, shown(found.get().title()), found.get().because()));
        List<Pick> kept = new ArrayList<>();
        List<Pick> left = new ArrayList<>(spares);
        for (Pick pick : picks) {
            if (pick != found.get()) {
                kept.add(pick);
            } else {
                left.stream().filter(spare -> spare.kind() == kind).findFirst().ifPresent(spare -> {
                    kept.add(spare);
                    left.remove(spare);
                    offered.add(key(kind, spare.title().id()));
                });
            }
        }
        picks = List.copyOf(kept);
        spares = List.copyOf(left);
        save();
        return true;
    }

    /** Makes the picks of a day, and keeps them. */
    void make(LocalDate on) {
        List<Owned> owned = library.get();
        List<TurnedDown> down;
        Set<String> before;
        synchronized (this) {
            down = List.copyOf(turnedDown);
            before = Set.copyOf(offered);
        }
        List<Pick> chosen = new ArrayList<>();
        List<Pick> spare = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Kind kind : Kind.values()) {
                List<Pick> made = choose(kind, owned, down, before, on, executor);
                chosen.addAll(made.subList(0, Math.min(PER_KIND, made.size())));
                spare.addAll(made.subList(Math.min(PER_KIND, made.size()), made.size()));
            }
        }
        synchronized (this) {
            day = on;
            picks = List.copyOf(chosen);
            spares = List.copyOf(spare);
            chosen.forEach(pick -> offered.add(key(pick.kind(), pick.title().id())));
            save();
        }
    }

    /** What the model is asked, and the candidates it chooses among, best first. */
    private List<Pick> choose(Kind kind, List<Owned> owned, List<TurnedDown> down, Set<String> before,
            LocalDate on, ExecutorService executor) {
        List<Owned> mine = owned.stream().filter(title -> title.kind() == kind).toList();
        if (mine.isEmpty()) {
            return List.of();
        }
        Set<Long> have = new HashSet<>();
        mine.forEach(title -> have.add(title.id()));
        Set<Long> refused = new HashSet<>();
        Map<String, Integer> misled = new HashMap<>();
        for (TurnedDown title : down) {
            if (title.kind() == kind) {
                refused.add(title.id());
                title.because().forEach(seed -> misled.merge(seed, 1, Integer::sum));
            }
        }
        Random random = new Random(on.toEpochDay() * 31 + kind.ordinal());
        List<Owned> seeds = seeds(mine, misled, random);
        List<Future<Optional<List<Recommendation>>>> asked = seeds.stream()
                .map(seed -> executor.submit(() -> recommender.recommended(kind, seed.id()))).toList();

        Map<Long, Candidate> candidates = new LinkedHashMap<>();
        for (int i = 0; i < seeds.size(); i++) {
            Owned seed = seeds.get(i);
            List<Recommendation> found;
            try {
                found = asked.get(i).get().orElse(List.of());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return List.of();
            } catch (java.util.concurrent.ExecutionException e) {
                continue;
            }
            for (Recommendation title : found) {
                if (have.contains(title.id()) || refused.contains(title.id())
                        || before.contains(key(kind, title.id())) || title.overview().isEmpty()
                        || title.rating() < LEAST_RATING || title.votes() < kind.leastVotes) {
                    continue;
                }
                Candidate candidate = candidates.computeIfAbsent(title.id(), id -> new Candidate(title));
                candidate.score += weight(seed, misled);
                candidate.because.add(seed.title());
            }
        }
        List<Candidate> ranked = new ArrayList<>(candidates.values());
        ranked.sort(Comparator.comparingDouble((Candidate candidate) -> candidate.score).reversed()
                .thenComparing(Comparator.comparingDouble((Candidate candidate) ->
                        candidate.title.rating() * Math.log10(candidate.title.votes())).reversed()));
        List<Candidate> shortlist = ranked.subList(0, Math.min(SHORTLIST, ranked.size()));
        int wanted = PER_KIND + SPARES;
        List<Pick> chosen = new ArrayList<>();
        Set<Long> taken = new HashSet<>();
        model.flatMap(asking -> asking.answer(prompt(kind, mine, down, shortlist, random), "today's " + kind.word))
                .ifPresent(answer -> {
                    for (JsonObject pick : answer.objectArray("picks")) {
                        Optional<Long> id = pick.longValue("id");
                        Optional<Candidate> candidate = id.flatMap(wantedId -> shortlist.stream()
                                .filter(each -> each.title.id() == wantedId).findFirst());
                        if (candidate.isPresent() && taken.add(id.get()) && chosen.size() < wanted) {
                            chosen.add(candidate.get().pick(kind, pick.nonBlankString("why")));
                        }
                    }
                });
        // Without a model, or past what it chose: the best as they rank. Days differ all the same,
        // as the seeds are drawn afresh and nothing offered once is offered again.
        for (Candidate candidate : shortlist) {
            if (chosen.size() < wanted && taken.add(candidate.title.id())) {
                chosen.add(candidate.pick(kind, Optional.empty()));
            }
        }
        return chosen;
    }

    /**
     * Some of the library's titles, drawn by how much each says of the taste:
     * those watched to the end most often, those that led to titles turned
     * down less.
     */
    private static List<Owned> seeds(List<Owned> mine, Map<String, Integer> misled, Random random) {
        // Weighted drawing without putting back: each keeps the largest of random^(1/weight).
        Map<Owned, Double> keys = new HashMap<>();
        for (Owned title : mine) {
            keys.put(title, Math.pow(random.nextDouble(), 1 / weight(title, misled)));
        }
        return mine.stream().sorted(Comparator.comparingDouble((Owned title) -> keys.get(title)).reversed())
                .limit(SEEDS).toList();
    }

    private static double weight(Owned title, Map<String, Integer> misled) {
        return title.weight() / (1.0 + misled.getOrDefault(title.title(), 0));
    }

    /** The question for the model: the taste, what was turned down, and the candidates. */
    static String prompt(Kind kind, List<Owned> mine, List<TurnedDown> down, List<Candidate> shortlist,
            Random random) {
        String plural = kind == Kind.FILM ? "films" : "series";
        List<String> finished = new ArrayList<>(mine.stream().filter(title -> title.weight() >= 2)
                .map(Owned::title).toList());
        java.util.Collections.shuffle(finished, random);
        List<String> kept = new ArrayList<>(mine.stream().filter(title -> title.weight() < 2)
                .map(Owned::title).toList());
        java.util.Collections.shuffle(kept, random);
        List<String> refused = down.reversed().stream().filter(title -> title.kind() == kind)
                .map(TurnedDown::title).limit(TOLD_TURNED_DOWN).toList();
        StringBuilder text = new StringBuilder();
        text.append("You choose ").append(plural).append(" for a household with a particular taste. ")
                .append("Most new mainstream releases bore them. They do not have any of the candidates below.\n\n");
        if (!finished.isEmpty()) {
            text.append("The ").append(plural).append(" of their library they watched: ")
                    .append(String.join("; ", finished.subList(0, Math.min(TASTE_FINISHED, finished.size()))))
                    .append("\n");
        }
        if (!kept.isEmpty()) {
            text.append("Some of the others they keep: ")
                    .append(String.join("; ", kept.subList(0, Math.min(TASTE_SAMPLE, kept.size()))))
                    .append("\n");
        }
        if (!refused.isEmpty()) {
            text.append("They turned these down, so choose nothing like them: ")
                    .append(String.join("; ", refused)).append("\n");
        }
        text.append("\nCandidates:\n");
        for (Candidate candidate : shortlist) {
            Recommendation title = candidate.title;
            String story = title.overview().orElse("");
            text.append(title.id()).append(": ").append(shown(title))
                    .append(title.language().map(language -> " [" + language + "]").orElse(""))
                    .append(" — ").append(story.length() > STORY_READ ? story.substring(0, STORY_READ) + "…" : story)
                    .append("\n");
        }
        text.append("\nChoose the ").append(PER_KIND + SPARES).append(" candidates that fit their taste best, ")
                .append("the best fit first. Answer only with JSON: {\"picks\": [{\"id\": <the candidate's number>, ")
                .append("\"why\": \"one sentence of at most 15 words on why it fits them, naming one of their ")
                .append(plural).append(" when that helps\"}]}");
        return text.toString();
    }

    /** A title recommended, how much the seeds that led to it weigh, and which they were. */
    static final class Candidate {
        final Recommendation title;
        double score;
        final List<String> because = new ArrayList<>();

        Candidate(Recommendation title) {
            this.title = title;
        }

        Pick pick(Kind kind, Optional<String> why) {
            List<String> seeds = because.stream().distinct().toList();
            String line = why.orElseGet(() -> "For those who liked "
                    + String.join(" and ", seeds.subList(0, Math.min(2, seeds.size()))));
            return new Pick(kind, title, line, seeds);
        }
    }

    /** Its name and year, with the name it was released under where that is another. */
    static String shown(Recommendation title) {
        return title.title() + title.originalTitle().map(original -> " (" + original + ")").orElse("")
                + title.year().map(year -> " (" + year + ")").orElse("");
    }

    private static String key(Kind kind, long id) {
        return kind.word + ":" + id;
    }

    // -- the file --------------------------------------------------------------------------------

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            JsonObject document = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            day = document.string("day").map(LocalDate::parse).orElse(null);
            picks = document.objectArray("picks").stream().flatMap(each -> pickOf(each).stream()).toList();
            spares = document.objectArray("spares").stream().flatMap(each -> pickOf(each).stream()).toList();
            strings(document, "offered").forEach(offered::add);
            for (JsonObject each : document.objectArray("turnedDown")) {
                Optional<Kind> kind = each.string("kind").flatMap(Kind::named);
                Optional<Long> id = each.longValue("id");
                if (kind.isPresent() && id.isPresent()) {
                    turnedDown.add(new TurnedDown(kind.get(), id.get(), each.string("title").orElse(""),
                            strings(each, "because")));
                }
            }
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Today's pick could not be read from " + file + "; starting afresh");
            day = null;
        }
    }

    private void save() {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        if (day != null) {
            members.put("day", new JsonString(day.toString()));
        }
        members.put("picks", new JsonArray(picks.stream().<JsonValue>map(DailyPick::toJson).toList()));
        members.put("spares", new JsonArray(spares.stream().<JsonValue>map(DailyPick::toJson).toList()));
        members.put("offered", new JsonArray(offered.stream().<JsonValue>map(JsonString::new).toList()));
        members.put("turnedDown", new JsonArray(turnedDown.stream().<JsonValue>map(title -> {
            Map<String, JsonValue> each = new LinkedHashMap<>();
            each.put("kind", new JsonString(title.kind().word));
            each.put("id", new JsonNumber(title.id()));
            each.put("title", new JsonString(title.title()));
            each.put("because", new JsonArray(title.because().stream().<JsonValue>map(JsonString::new).toList()));
            return new JsonObject(each);
        }).toList()));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.WARNING, e, () -> "Today's pick could not be kept in " + file);
        }
    }

    /**
     * Where a title is looked up: {@code {title}} in the template is replaced
     * by the title and {@code {year}} by its year (or nothing), URL-encoded.
     * Nothing when no template is set.
     */
    static Optional<String> searchLink(String template, Recommendation title) {
        if (template == null || template.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(template.strip()
                .replace("{title}", encoded(title.title()))
                .replace("{year}", title.year().map(String::valueOf).orElse("")));
    }

    private static String encoded(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A pick as the pages and the file have it. */
    static JsonObject toJson(Pick pick) {
        Recommendation title = pick.title();
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("kind", new JsonString(pick.kind().word));
        members.put("id", new JsonNumber(title.id()));
        members.put("title", new JsonString(title.title()));
        title.originalTitle().ifPresent(original -> members.put("originalTitle", new JsonString(original)));
        title.year().ifPresent(year -> members.put("year", new JsonNumber(year)));
        title.overview().ifPresent(overview -> members.put("overview", new JsonString(overview)));
        title.posterUrl().ifPresent(poster -> members.put("poster", new JsonString(poster)));
        members.put("rating", new JsonNumber(Math.round(title.rating() * 10) / 10.0));
        members.put("votes", new JsonNumber(title.votes()));
        title.language().ifPresent(language -> members.put("language", new JsonString(language)));
        members.put("why", new JsonString(pick.why()));
        members.put("because", new JsonArray(pick.because().stream().<JsonValue>map(JsonString::new).toList()));
        return new JsonObject(members);
    }

    private static Optional<Pick> pickOf(JsonObject json) {
        Optional<Kind> kind = json.string("kind").flatMap(Kind::named);
        Optional<Long> id = json.longValue("id");
        Optional<String> title = json.nonBlankString("title");
        if (kind.isEmpty() || id.isEmpty() || title.isEmpty()) {
            return Optional.empty();
        }
        double rating = json.get("rating").map(value -> value instanceof JsonNumber(double number) ? number : 0.0)
                .orElse(0.0);
        Recommendation recommended = new Recommendation(id.get(), title.get(), json.nonBlankString("originalTitle"),
                json.longValue("year").map(Long::intValue), json.nonBlankString("overview"),
                json.nonBlankString("poster"), rating, json.longValue("votes").orElse(0L),
                json.nonBlankString("language"));
        return Optional.of(new Pick(kind.get(), recommended, json.string("why").orElse(""), strings(json, "because")));
    }

    private static List<String> strings(JsonObject json, String key) {
        return json.get(key).filter(value -> value instanceof JsonArray)
                .map(value -> ((JsonArray) value).elements().stream()
                        .filter(element -> element instanceof JsonString)
                        .map(element -> ((JsonString) element).value()).toList())
                .orElse(List.of());
    }

    /** "film" or "series", lower-cased, for the pages' requests. */
    static Optional<Kind> kindOf(String word) {
        return word == null ? Optional.empty() : Kind.named(word.toLowerCase(Locale.ROOT));
    }
}
