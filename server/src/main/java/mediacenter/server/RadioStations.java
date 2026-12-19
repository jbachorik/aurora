package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonObject;

/**
 * The radio stations kept, in the order they were added, in the state
 * folder; and those found lately in the directory, for a while, so that one
 * can be played before it is kept. Only these can be played: the server
 * relays no other address.
 */
final class RadioStations {

    private static final Logger LOG = Logger.getLogger(RadioStations.class.getName());

    static final String FILE = "radio-stations.json";

    /** How many found stations are remembered, the latest searches' first. */
    static final int FOUND_REMEMBERED = 400;

    private final Path file;
    private final Map<String, RadioStation> kept = new LinkedHashMap<>();
    private final Map<String, RadioStation> found = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, RadioStation> eldest) {
            return size() > FOUND_REMEMBERED;
        }
    };

    RadioStations(Path stateDirectory) {
        this.file = stateDirectory.resolve(FILE);
        read();
    }

    synchronized List<RadioStation> kept() {
        return List.copyOf(kept.values());
    }

    synchronized boolean isKept(String id) {
        return kept.containsKey(id);
    }

    /** A station kept or found lately; none for any other id. */
    synchronized Optional<RadioStation> station(String id) {
        RadioStation station = kept.get(id);
        return Optional.ofNullable(station != null ? station : found.get(id));
    }

    /** Remembers what a search found, so that it can be played and kept. */
    synchronized void found(List<RadioStation> stations) {
        stations.forEach(station -> found.put(station.id(), station));
    }

    /** Keeps a station found lately, last in the list; false where there is none of that id. */
    synchronized boolean keep(String id) {
        RadioStation station = found.get(id);
        if (station == null) {
            return kept.containsKey(id);
        }
        kept.putIfAbsent(id, station);
        save();
        return true;
    }

    /** No longer keeps it; it can still be played while it is among those found lately. */
    synchronized void drop(String id) {
        RadioStation station = kept.remove(id);
        if (station != null) {
            found.put(id, station);
            save();
        }
    }

    private void save() {
        List<JsonValue> stations = new ArrayList<>();
        kept.values().forEach(station -> stations.add(station.toJson()));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(Map.of("stations", new JsonArray(stations)))),
                    StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.WARNING, () -> "Could not keep the radio stations in " + file + ": " + e.getMessage());
        }
    }

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            for (JsonObject item : Json.parseObject(Files.readString(file, StandardCharsets.UTF_8))
                    .objectArray("stations")) {
                RadioStation.fromJson(item).ifPresent(station -> kept.put(station.id(), station));
            }
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.WARNING, () -> "Could not read the radio stations from " + file + ": " + e.getMessage());
        }
    }
}
