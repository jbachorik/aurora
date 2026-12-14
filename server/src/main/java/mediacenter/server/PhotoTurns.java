package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;

/**
 * Which photographs are stored turned, without their EXIF saying so: a
 * scanned print, a copy saved without its header, a camera that guessed
 * wrong. The vision model finds them while it labels the photographs, and
 * they are shown the right way up; the files are not changed. Kept beside
 * the small copies, by photograph, size and time, so a changed file is
 * looked at again.
 */
final class PhotoTurns {

    private static final Logger LOG = Logger.getLogger(PhotoTurns.class.getName());

    /** The turns a copy may be given, clockwise. */
    static final List<Integer> TURNS = List.of(0, 90, 180, 270);

    /** Asks the vision model about a photograph's copy. */
    interface Turner {

        /** How far the copy wants turning, by the model's first look: 0 when upright; empty when not answered. */
        Optional<Integer> turn(byte[] jpeg);

        /** Which of four copies in a 2x2 grid stands upright, 1 to 4; empty when not answered. */
        Optional<Integer> upright(byte[] grid);
    }

    private final Path file;
    private final Map<String, Integer> known = new ConcurrentHashMap<>();
    private volatile boolean changed;

    PhotoTurns(Path file) {
        this.file = file;
        read();
    }

    /** How far the photograph is turned to stand upright, clockwise; empty when not found yet. */
    Optional<Integer> turn(String key) {
        return Optional.ofNullable(known.get(key));
    }

    void remember(String key, int turn) {
        known.put(key, turn);
        changed = true;
    }

    /** How many photographs are turned. */
    long turnedCount() {
        return known.values().stream().filter(turn -> turn != 0).count();
    }

    /**
     * How far a photograph's copy is to be turned, clockwise. The model's
     * first look calls nearly every photograph upright, and is right; asked
     * alone it cannot tell which way a turned one is turned. So one it calls
     * turned is shown as four copies, each turned, twice in different
     * places, and the model picks the upright one: turned only where both
     * agree. Empty when the model could not be asked or no grid made, to be looked at again.
     *
     * @param grid makes the 2x2 grid of the copy turned by four turns; empty when it cannot
     */
    static Optional<Integer> decide(byte[] jpeg, Turner turner, Function<List<Integer>, Optional<byte[]>> grid,
            Random random) {
        Optional<Integer> first = turner.turn(jpeg);
        if (first.isEmpty()) {
            return Optional.empty();
        }
        if (first.get() == 0) {
            return Optional.of(0);
        }
        List<Integer> order = new ArrayList<>(TURNS);
        Collections.shuffle(order, random);
        // The second time each copy is in another place.
        List<Integer> moved = new ArrayList<>(order.subList(1, 4));
        moved.add(order.getFirst());
        Optional<Integer> once = Optional.empty();
        for (List<Integer> layout : List.of(order, moved)) {
            Optional<byte[]> four = grid.apply(layout);
            if (four.isEmpty()) {
                // No grid could be made: looked at again another time.
                return Optional.empty();
            }
            Optional<Integer> panel = turner.upright(four.get());
            if (panel.isEmpty()) {
                return Optional.empty();
            }
            int turn = layout.get(panel.get() - 1);
            if (once.isPresent()) {
                return Optional.of(once.get() == turn ? turn : 0);
            }
            once = Optional.of(turn);
        }
        return Optional.of(0);
    }

    /** Keeps what was learned, if anything was. */
    void save() {
        if (!changed) {
            return;
        }
        changed = false;
        Map<String, JsonValue> members = new LinkedHashMap<>();
        known.forEach((key, turn) -> members.put(key, new JsonNumber(turn)));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(file.getFileName() + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the photographs' turns in " + file + ": " + e.getMessage());
        }
    }

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)).members().forEach((key, value) -> {
                if (value instanceof JsonNumber number && TURNS.contains((int) number.value())) {
                    known.put(key, (int) number.value());
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not read the photographs' turns in " + file);
        }
    }
}
