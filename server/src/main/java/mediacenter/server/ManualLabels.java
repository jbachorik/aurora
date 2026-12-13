package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * Labels given by hand to photographs and music, and to their folders, by
 * their path in the library ("Photos/Malta/2019"): a folder's are its
 * contents' too. Kept in the state folder; the media is never touched.
 */
final class ManualLabels {

    private static final Logger LOG = Logger.getLogger(ManualLabels.class.getName());

    static final String FILE = "manual-labels.json";

    /** Most labels on one thing, and the longest label. */
    static final int MOST = 20;
    static final int LONGEST = 40;

    private final Path file;
    private final Map<String, List<String>> labels = new ConcurrentHashMap<>();

    ManualLabels(Path stateDirectory) {
        this.file = stateDirectory.resolve(FILE);
        read();
    }

    /** The labels given to this very thing. */
    List<String> own(String path) {
        return labels.getOrDefault(path, List.of());
    }

    /** The labels given to the folders it is in, the nearest last. */
    List<String> inherited(String path) {
        Set<String> found = new LinkedHashSet<>();
        int slash = -1;
        while ((slash = path.indexOf('/', slash + 1)) > 0) {
            found.addAll(labels.getOrDefault(path.substring(0, slash), List.of()));
        }
        found.removeAll(own(path));
        return List.copyOf(found);
    }

    /** Every label that applies: the folders' and its own. */
    List<String> all(String path) {
        Set<String> found = new LinkedHashSet<>(inherited(path));
        found.addAll(own(path));
        return List.copyOf(found);
    }

    /** Everything labelled by hand, by its path. */
    Map<String, List<String>> given() {
        return Map.copyOf(labels);
    }

    /** Whether anything was labelled at all, so the rest can be skipped cheaply. */
    boolean isEmpty() {
        return labels.isEmpty();
    }

    /** Gives this thing these labels in place of its own; none takes them away. */
    synchronized List<String> set(String path, List<String> given) {
        List<String> cleaned = cleaned(given);
        if (cleaned.isEmpty()) {
            labels.remove(path);
        } else {
            labels.put(path, cleaned);
        }
        save();
        return cleaned;
    }

    /** "sea, Grandma's 80th; boats" as labels: split at commas and semicolons, trimmed, lower case, once each. */
    static List<String> parse(String text) {
        return cleaned(List.of(text.split("[,;\\n]")));
    }

    private static List<String> cleaned(List<String> given) {
        Set<String> cleaned = new LinkedHashSet<>();
        for (String label : given) {
            String word = label.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
            if (!word.isEmpty() && word.length() <= LONGEST && cleaned.size() < MOST) {
                cleaned.add(word);
            }
        }
        return List.copyOf(cleaned);
    }

    private void save() {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        labels.forEach((path, words) ->
                members.put(path, new JsonArray(words.stream().<JsonValue>map(JsonString::new).toList())));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.WARNING, () -> "Could not keep the labels given by hand in " + file + ": " + e.getMessage());
        }
    }

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)).members().forEach((path, value) -> {
                if (value instanceof JsonArray array) {
                    List<String> words = new ArrayList<>();
                    for (JsonValue item : array.elements()) {
                        if (item instanceof JsonString word) {
                            words.add(word.value());
                        }
                    }
                    labels.put(path, cleaned(words));
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.WARNING, () -> "Could not read the labels given by hand in " + file);
        }
    }
}
