package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PhotoTurnsTest {

    @TempDir
    Path folder;

    /** A grid that says which turn is in which place, as text. */
    private final List<List<Integer>> grids = new ArrayList<>();
    private final Function<List<Integer>, Optional<byte[]>> grid = order -> {
        grids.add(List.copyOf(order));
        return Optional.of(order.toString().getBytes(StandardCharsets.US_ASCII));
    };

    /** A model that sees a photograph wanting the turn, and first says what it is told to. */
    private static PhotoTurns.Turner model(Optional<Integer> first, int wanted) {
        return new PhotoTurns.Turner() {
            @Override
            public Optional<Integer> turn(byte[] jpeg) {
                return first;
            }

            @Override
            public Optional<Integer> upright(byte[] four) {
                List<Integer> order = order(four);
                return Optional.of(order.indexOf(wanted) + 1);
            }
        };
    }

    private static List<Integer> order(byte[] four) {
        String text = new String(four, StandardCharsets.US_ASCII);
        return Arrays.stream(text.substring(1, text.length() - 1).split(", ")).map(Integer::valueOf).toList();
    }

    @Test
    void anUprightOneIsLookedAtOnce() {
        assertEquals(Optional.of(0), PhotoTurns.decide(new byte[0], model(Optional.of(0), 90), grid, new Random(1)));
        assertTrue(grids.isEmpty());
    }

    @Test
    void oneCalledTurnedIsTurnedAsTheGridsShow() {
        // The first look says 90 whichever way it is turned; the grids tell.
        for (int wanted : List.of(90, 180, 270)) {
            grids.clear();
            assertEquals(Optional.of(wanted),
                    PhotoTurns.decide(new byte[0], model(Optional.of(90), wanted), grid, new Random(wanted)));
            assertEquals(2, grids.size());
            // Each copy is somewhere else the second time.
            for (int i = 0; i < 4; i++) {
                assertTrue(!grids.get(0).get(i).equals(grids.get(1).get(i)));
            }
        }
    }

    @Test
    void theGridsCanSayItIsUprightAfterAll() {
        assertEquals(Optional.of(0), PhotoTurns.decide(new byte[0], model(Optional.of(180), 0), grid, new Random(3)));
    }

    @Test
    void notTurnedWhereTheGridsDisagree() {
        PhotoTurns.Turner unsure = new PhotoTurns.Turner() {
            @Override
            public Optional<Integer> turn(byte[] jpeg) {
                return Optional.of(90);
            }

            @Override
            public Optional<Integer> upright(byte[] four) {
                return Optional.of(1);
            }
        };
        assertEquals(Optional.of(0), PhotoTurns.decide(new byte[0], unsure, grid, new Random(4)));
    }

    @Test
    void askedAgainWhereTheModelDoesNotAnswer() {
        assertEquals(Optional.empty(), PhotoTurns.decide(new byte[0], model(Optional.empty(), 0), grid, new Random(5)));
        PhotoTurns.Turner silent = new PhotoTurns.Turner() {
            @Override
            public Optional<Integer> turn(byte[] jpeg) {
                return Optional.of(270);
            }

            @Override
            public Optional<Integer> upright(byte[] four) {
                return Optional.empty();
            }
        };
        assertEquals(Optional.empty(), PhotoTurns.decide(new byte[0], silent, grid, new Random(6)));
    }

    @Test
    void lookedAtAgainWhereNoGridCanBeMade() {
        assertEquals(Optional.empty(), PhotoTurns.decide(new byte[0], model(Optional.of(90), 270),
                order -> Optional.empty(), new Random(7)));
    }

    @Test
    void keptBetweenStarts() throws Exception {
        Path file = folder.resolve("turns.json");
        PhotoTurns turns = new PhotoTurns(file);
        turns.remember("a.jpg|1|2", 90);
        turns.remember("b.jpg|1|2", 0);
        turns.save();
        PhotoTurns again = new PhotoTurns(file);
        assertEquals(Optional.of(90), again.turn("a.jpg|1|2"));
        assertEquals(Optional.of(0), again.turn("b.jpg|1|2"));
        assertEquals(Optional.empty(), again.turn("c.jpg|1|2"));
        assertEquals(1, again.turnedCount());

        Files.writeString(file, "{\"odd.jpg|1|2\": 45, \"fine.jpg|1|2\": 180}");
        PhotoTurns read = new PhotoTurns(file);
        assertEquals(Optional.empty(), read.turn("odd.jpg|1|2"));
        assertEquals(Optional.of(180), read.turn("fine.jpg|1|2"));
    }

    @Test
    void turningFilters() {
        assertEquals("", PhotoResizer.turning(0));
        assertEquals("transpose=clock,", PhotoResizer.turning(90));
        assertEquals("hflip,vflip,", PhotoResizer.turning(180));
        assertEquals("transpose=cclock,", PhotoResizer.turning(270));
    }
}
