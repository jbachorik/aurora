package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.media.ExifFacts;

/**
 * When photographs were taken, read once and kept on the server's disk: a
 * slideshow of thousands is ordered without reading each header again. A
 * photograph's camera date counts where it has one, its file's time otherwise.
 */
final class PhotoDates {

    private static final Logger LOG = Logger.getLogger(PhotoDates.class.getName());

    private final Path file;
    private final ZoneId zone;
    private final Map<String, Long> known = new ConcurrentHashMap<>();
    private volatile boolean changed;

    PhotoDates(Path file, ZoneId zone) {
        this.file = file;
        this.zone = zone;
        read();
    }

    /** When the photograph was taken, in milliseconds since 1970. */
    long taken(Path photo, long size, long lastModified) {
        String key = photo + "|" + size + "|" + lastModified;
        Long kept = known.get(key);
        if (kept != null) {
            return kept;
        }
        long taken = ExifFacts.taken(photo)
                .map(date -> date.atZone(zone).toInstant().toEpochMilli())
                .orElse(lastModified);
        known.put(key, taken);
        changed = true;
        return taken;
    }

    /** Keeps what was learned, if anything was. */
    void save() {
        if (!changed) {
            return;
        }
        changed = false;
        Map<String, JsonValue> members = new LinkedHashMap<>();
        known.forEach((key, taken) -> members.put(key, new JsonNumber(taken)));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(file.getFileName() + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the photographs' dates in " + file + ": " + e.getMessage());
        }
    }

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)).members().forEach((key, value) -> {
                if (value instanceof JsonNumber number) {
                    known.put(key, (long) number.value());
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not read the photographs' dates in " + file);
        }
    }
}
