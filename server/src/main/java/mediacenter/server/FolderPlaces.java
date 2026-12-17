package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNull;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * Where the photographs in a folder were taken, for those of them that do
 * not say so themselves: most cameras write no position.
 *
 * <p>A folder's own photographs that do have a position decide first: where
 * most of them agree on a town, or on a country, that is the folder's place.
 * Otherwise the text model is shown the folder's names, from the top of the
 * library down, and asked whether they name where it was taken; many do not,
 * and it is told so. What it answers is kept only as far as it holds: the
 * country must be one, and the town must be in GeoNames' list for that
 * country, or the country alone is kept.
 */
final class FolderPlaces {

    private static final Logger LOG = Logger.getLogger(FolderPlaces.class.getName());

    static final String FILE = "folder-places.json";

    /** Photographs with a position a folder needs before they decide its place. */
    static final int FEWEST_PLACED = 3;
    /** The share of them that must agree on a town. */
    static final double TOWN_SHARE = 0.6;
    /** The share of them that must agree on a country, where they do not on a town. */
    static final double COUNTRY_SHARE = 0.8;
    /** Folders shown to the model at once. */
    static final int ASKED_AT_ONCE = 25;

    private static final Duration AGAIN = Duration.ofHours(6);
    private static final Duration SOON = Duration.ofMinutes(10);
    /** How many times the list of towns is looked at before the pass gives up until the next. */
    private static final int TOWNS_WAITED_FOR = 60;

    /** The towns GeoNames knows, to hold the model's answers to. */
    interface Gazetteer {
        /** Whether the list has been read; until it is, no town can be told from a word. */
        boolean ready();

        /** The town of that name in that country, spelled as GeoNames does; empty where there is none. */
        Optional<String> town(String name, String countryCode);
    }

    /**
     * A folder's place.
     *
     * @param place  where it was taken, as "town, country" or the country; empty where nothing says
     * @param byGps  whether its own photographs' positions said so, rather than its names
     * @param placed how many of its photographs had a position when it was decided
     */
    record Decided(Optional<String> place, boolean byGps, int placed) {
    }

    private final Path file;
    private final Optional<SmartSoundtrack.Model> model;
    private final Optional<Gazetteer> gazetteer;
    private final Supplier<Map<Path, PhotoNotes.Labelled>> labels;
    private final Function<Path, Optional<List<String>>> names;
    private final Duration rest;
    private final Map<Path, Decided> decided = new ConcurrentHashMap<>();
    private final Activity activity = new Activity();
    private volatile Thread thread;

    /**
     * @param labels what the photographs were labelled with, by their files
     * @param names  a folder's names from the top of its photo library down,
     *               the library's own left out; empty outside one
     * @param rest   the pause between questions to the model, and between
     *               looks at whether the list of towns is read
     */
    FolderPlaces(Path stateDirectory, Optional<SmartSoundtrack.Model> model, Optional<Gazetteer> gazetteer,
            Supplier<Map<Path, PhotoNotes.Labelled>> labels, Function<Path, Optional<List<String>>> names,
            Duration rest) {
        this.file = stateDirectory.resolve(FILE);
        this.model = model;
        this.gazetteer = gazetteer;
        this.labels = labels;
        this.names = names;
        this.rest = rest;
        read();
    }

    /** Where the photographs in the folder were taken, where that is known. */
    Optional<String> place(Path folder) {
        Decided known = decided.get(folder);
        return known == null ? Optional.empty() : known.place();
    }

    /** What the naming is doing, for the status page. */
    Activity activity() {
        return activity;
    }

    void start() {
        thread = Thread.ofVirtual().name("folder-places").start(this::run);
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
                boolean complete = refresh();
                long named = decided.values().stream().filter(found -> found.place().isPresent()).count();
                Duration next = complete ? AGAIN : SOON;
                activity.waiting(named + " of " + decided.size() + " folders of photographs have a place",
                        0, 0, Optional.of(next));
                Thread.sleep(next);
            }
        } catch (InterruptedException e) {
            // Stopped with the server; what was decided is kept.
        } catch (RuntimeException e) {
            LOG.log(Level.INFO, "Naming the places of the photographs' folders failed", e);
        }
    }

    /**
     * Decides the place of every folder of labelled photographs not decided
     * yet, or whose photographs with a position have changed in number.
     *
     * @return false where some were left for later: the list of towns is
     *         still being read, or the model did not answer
     */
    boolean refresh() throws InterruptedException {
        Map<Path, List<String>> gps = new HashMap<>();
        labels.get().forEach((photo, label) -> {
            Path folder = photo.getParent();
            if (folder != null) {
                List<String> places = gps.computeIfAbsent(folder, key -> new ArrayList<>());
                label.place().ifPresent(places::add);
            }
        });
        List<Path> asked = new ArrayList<>();
        boolean changed = false;
        for (Map.Entry<Path, List<String>> folder : new TreeMap<>(gps).entrySet()) {
            List<String> placed = folder.getValue();
            Decided before = decided.get(folder.getKey());
            if (before != null && before.placed() == placed.size()) {
                continue;
            }
            Optional<String> agreed = agreed(placed);
            if (agreed.isPresent()) {
                decided.put(folder.getKey(), new Decided(agreed, true, placed.size()));
                changed = true;
            } else if (before == null || before.byGps()) {
                asked.add(folder.getKey());
            } else {
                // Its names decided it, and they have not changed.
                decided.put(folder.getKey(), new Decided(before.place(), false, placed.size()));
                changed = true;
            }
        }
        if (changed) {
            save();
        }
        if (asked.isEmpty()) {
            return true;
        }
        if (model.isEmpty()) {
            // Left undecided, for a model set later to read.
            return true;
        }
        // Read once a server starts: it is waited for, a while, rather than the next pass.
        for (int waited = 0; gazetteer.isPresent() && !gazetteer.get().ready(); waited++) {
            if (waited >= TOWNS_WAITED_FOR) {
                return false;
            }
            activity.working("Waiting for the list of towns to be read", 0, 0);
            Thread.sleep(rest);
        }
        boolean complete = true;
        for (int from = 0; from < asked.size(); from += ASKED_AT_ONCE) {
            activity.working("Reading where the photographs' folders were taken", from, asked.size());
            List<Path> batch = asked.subList(from, Math.min(asked.size(), from + ASKED_AT_ONCE));
            List<List<String>> named = batch.stream().map(folder -> names.apply(folder).orElse(List.of())).toList();
            Optional<JsonObject> answer = model.get().answer(prompt(named), "folder places");
            if (answer.isEmpty()) {
                complete = false;
            } else {
                Map<Integer, Optional<String>> places = places(answer.get(), batch.size());
                for (int i = 0; i < batch.size(); i++) {
                    Path folder = batch.get(i);
                    decided.put(folder, new Decided(places.getOrDefault(i, Optional.empty()), false,
                            gps.get(folder).size()));
                }
                save();
            }
            Thread.sleep(rest);
        }
        return complete;
    }

    /** The town most of the positions agree on, else the country most agree on; none where too few have one. */
    static Optional<String> agreed(List<String> places) {
        if (places.size() < FEWEST_PLACED) {
            return Optional.empty();
        }
        Optional<String> town = mostOf(places, Function.identity(), TOWN_SHARE);
        return town.isPresent() ? town : mostOf(places, FolderPlaces::country, COUNTRY_SHARE);
    }

    private static Optional<String> mostOf(List<String> places, Function<String, String> by, double share) {
        Map<String, Integer> counts = new HashMap<>();
        places.forEach(place -> counts.merge(by.apply(place), 1, Integer::sum));
        return counts.entrySet().stream()
                .filter(entry -> entry.getValue() >= share * places.size())
                .map(Map.Entry::getKey).findFirst();
    }

    /** The country of a place as {@link Places} names it: after its last comma. */
    static String country(String place) {
        int comma = place.lastIndexOf(',');
        return (comma < 0 ? place : place.substring(comma + 1)).strip();
    }

    static String prompt(List<List<String>> folders) {
        StringBuilder text = new StringBuilder("""
                Each numbered line is a folder of a family's photographs: the names of its folders from the \
                top of the photo library down, "/" between them. Some of the names say where the photographs \
                were taken: a town, a region, a country, often in Czech or another language, shortened or \
                misspelled. Many say nothing of where: people's names, events, years, "home", "phone", a camera, \
                a subject. Say where a folder was taken only where its names clearly name the place; a person, \
                an event or a thing is not a place, and a name that might be either is not one either. A place \
                named by a folder above counts for the folders inside it, unless their own names name another: \
                in a folder named after a country, a folder named "kz1" or "beach" was taken in that country. \
                Where the names tell the country but not the town, say the country alone.
                Answer with JSON only: {"folders": [{"n": 1, "town": "...", "local": "...", "country": "XX"}]} \
                where n is the folder's number, town is the town or city named, in English as it is usually \
                spelled, local is its name in its own country's language, both "" where the names name a region \
                or a country only, and country is its country's two-letter ISO code. Leave out every folder \
                whose names do not say where.
                """);
        for (int i = 0; i < folders.size(); i++) {
            text.append(i + 1).append(". ").append(String.join(" / ", folders.get(i))).append('\n');
        }
        return text.toString();
    }

    /** The model's places, by the folders' places in the batch, held to what is known. */
    Map<Integer, Optional<String>> places(JsonObject answer, int asked) {
        Map<Integer, Optional<String>> found = new HashMap<>();
        for (JsonObject folder : answer.objectArray("folders")) {
            Optional<Integer> n = folder.longValue("n").map(Long::intValue).filter(i -> i >= 1 && i <= asked);
            Optional<String> code = folder.nonBlankString("country").map(text -> text.strip().toUpperCase(Locale.ROOT))
                    .filter(COUNTRIES::contains);
            if (n.isEmpty() || code.isEmpty()) {
                continue;
            }
            String country = Locale.of("", code.get()).getDisplayCountry(Locale.ENGLISH);
            // GeoNames spells a city as English does, a smaller town as its country does.
            Optional<String> town = folder.nonBlankString("town").flatMap(name -> known(name, code.get()))
                    .or(() -> folder.nonBlankString("local").flatMap(name -> known(name, code.get())));
            found.put(n.get() - 1, Optional.of(town.map(name -> name + ", " + country).orElse(country)));
        }
        return found;
    }

    private Optional<String> known(String town, String countryCode) {
        return gazetteer.flatMap(towns -> towns.town(town.strip(), countryCode));
    }

    private static final Set<String> COUNTRIES = Set.of(Locale.getISOCountries());

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)).members().forEach((folder, value) -> {
                if (value instanceof JsonObject entry) {
                    decided.put(Path.of(folder), new Decided(entry.nonBlankString("place"),
                            entry.booleanValue("gps", false), entry.longValue("placed").orElse(0L).intValue()));
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not read the photographs' folders' places in " + file, e);
        }
    }

    private synchronized void save() {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        new TreeMap<>(decided).forEach((folder, known) -> {
            Map<String, JsonValue> entry = new LinkedHashMap<>();
            entry.put("place", known.place().<JsonValue>map(JsonString::new).orElse(JsonNull.INSTANCE));
            entry.put("gps", new JsonBoolean(known.byGps()));
            entry.put("placed", new JsonNumber(known.placed()));
            members.put(folder.toString(), new JsonObject(entry));
        });
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the photographs' folders' places in " + file + ": " + e.getMessage());
        }
    }

    /** For tests: every folder decided so far. */
    Map<Path, Decided> decided() {
        return Collections.unmodifiableMap(decided);
    }
}
