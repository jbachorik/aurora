package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonString;

/**
 * The series and films taken out of Continue watching, by their path on
 * disk, with when. One comes back once something of it is played after
 * that; its watched marks and where it stopped are not touched. Kept in the
 * state folder.
 */
final class SetAside {

    private static final Logger LOG = Logger.getLogger(SetAside.class.getName());

    static final String FILE = "continue-set-aside.json";

    private final Path file;
    /** By {@link Path}, not its text: Windows' paths are the same however their letters are cased. */
    private final Map<Path, Instant> setAside = new ConcurrentHashMap<>();

    SetAside(Path stateDirectory) {
        this.file = stateDirectory.resolve(FILE);
        read();
    }

    /** Takes a series' folder or a film out of Continue watching, as of now. */
    synchronized void add(Path what, Instant at) {
        setAside.put(what, at);
        save();
    }

    /** Whether it stays out: it was taken out, and nothing of it was seen since. */
    boolean hides(Path what, Instant lastSeen) {
        Instant at = setAside.get(what);
        return at != null && !lastSeen.isAfter(at);
    }

    private void save() {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        setAside.forEach((path, at) -> members.put(path.toString(), new JsonString(at.toString())));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonValue.JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.WARNING, () -> "Could not keep what was taken out of Continue watching in " + file
                    + ": " + e.getMessage());
        }
    }

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)).members().forEach((path, value) -> {
                if (value instanceof JsonString(String at)) {
                    try {
                        setAside.put(Path.of(path), Instant.parse(at));
                    } catch (RuntimeException ignored) {
                        // A date that does not read is no reason to keep the row out.
                    }
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.WARNING, () -> "Could not read what was taken out of Continue watching from " + file
                    + ": " + e.getMessage());
        }
    }
}
