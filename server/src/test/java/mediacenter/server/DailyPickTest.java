package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.scrape.Recommendation;

class DailyPickTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 19);

    @TempDir
    Path state;

    /** The library: two films watched to the end and one only kept, and a series. */
    private final List<DailyPick.Owned> library = List.of(
            new DailyPick.Owned(DailyPick.Kind.FILM, 1, "Amélie (2001)", 3),
            new DailyPick.Owned(DailyPick.Kind.FILM, 2, "Fargo (1996)", 3),
            new DailyPick.Owned(DailyPick.Kind.FILM, 3, "Delicatessen (1991)", 1),
            new DailyPick.Owned(DailyPick.Kind.SERIES, 50, "The Bridge (2011)", 3));

    /** What the database recommends for each of the library's titles. */
    private final Map<Long, List<Recommendation>> recommended = new HashMap<>();

    private static Recommendation title(long id, String name, double rating, long votes) {
        return new Recommendation(id, name, Optional.empty(), Optional.of(2000), Optional.of("The story of " + name),
                Optional.of("https://image.example/" + id + ".jpg"), rating, votes, Optional.of("fr"));
    }

    private DailyPick pick(Optional<SmartSoundtrack.Model> model) {
        return new DailyPick(state, () -> library, (kind, id) -> Optional.ofNullable(recommended.get(id)), model,
                Clock.fixed(DAY.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
    }

    private void recommendPlenty() {
        List<Recommendation> forAmelie = new ArrayList<>();
        List<Recommendation> forFargo = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            forAmelie.add(title(100 + i, "Film " + i, 7.5, 1000));
            forFargo.add(title(200 + i, "Other " + i, 7.2, 2000));
        }
        // Recommended for both films watched: it comes first.
        forAmelie.add(title(300, "City of Lost Children", 7.5, 1500));
        forFargo.add(title(300, "City of Lost Children", 7.5, 1500));
        // What the library has, what few voted for, and what was not liked are not offered.
        forAmelie.add(title(3, "Delicatessen", 7.6, 5000));
        forAmelie.add(title(400, "New and unseen", 9.0, 20));
        forFargo.add(title(401, "Loud and stupid", 5.1, 90000));
        recommended.put(1L, forAmelie);
        recommended.put(2L, forFargo);
        recommended.put(50L, List.of(title(500, "The Killing", 8.0, 900), title(501, "Borgen", 8.1, 600)));
    }

    private static List<Long> ids(List<DailyPick.Pick> picks, DailyPick.Kind kind) {
        return picks.stream().filter(pick -> pick.kind() == kind).map(pick -> pick.title().id()).toList();
    }

    @Test
    @DisplayName("five films and the series there are, the library's own, the little-known and the disliked left out")
    void picksWhatFits() {
        recommendPlenty();
        DailyPick daily = pick(Optional.empty());

        daily.make(DAY);
        DailyPick.Today today = daily.today();

        assertFalse(today.pending());
        List<Long> films = ids(today.picks(), DailyPick.Kind.FILM);
        assertEquals(DailyPick.PER_KIND, films.size());
        assertEquals(300L, films.getFirst(), "what several of the library's films lead to comes first");
        assertFalse(films.contains(3L));
        assertFalse(films.contains(400L));
        assertFalse(films.contains(401L));
        assertEquals(List.of(500L, 501L), ids(today.picks(), DailyPick.Kind.SERIES).stream().sorted().toList());
        DailyPick.Pick first = today.picks().getFirst();
        assertEquals(List.of("Amélie (2001)", "Fargo (1996)"), first.because().stream().sorted().toList());
        assertEquals("For those who liked " + String.join(" and ", first.because()), first.why());
    }

    @Test
    @DisplayName("the model chooses among the best and says why; what it invents is ignored")
    void modelChooses() throws JsonException {
        recommendPlenty();
        AtomicReference<String> asked = new AtomicReference<>();
        JsonObject answer = Json.parseObject("""
                {"picks": [{"id": 105, "why": "Whimsical Paris, like Amélie"},
                           {"id": 999999, "why": "Invented"},
                           {"id": 300, "why": "Dark fairy tale from the Delicatessen pair"}]}
                """);
        DailyPick daily = pick(Optional.of((prompt, subject) -> {
            if (subject.contains("film")) {
                asked.set(prompt);
                return Optional.of(answer);
            }
            return Optional.empty();
        }));

        daily.make(DAY);
        List<DailyPick.Pick> films = daily.today().picks().stream()
                .filter(pick -> pick.kind() == DailyPick.Kind.FILM).toList();

        assertEquals(105L, films.get(0).title().id());
        assertEquals("Whimsical Paris, like Amélie", films.get(0).why());
        assertEquals(300L, films.get(1).title().id());
        assertEquals(DailyPick.PER_KIND, films.size(), "the rest are filled as they rank");
        assertTrue(asked.get().contains("Amélie (2001)"), "the model is told what was watched");
        assertTrue(asked.get().contains("Delicatessen (1991)"), "and what else is kept");
        assertFalse(asked.get().contains("Loud and stupid"));
    }

    @Test
    @DisplayName("Not for me: a spare takes its place, it never comes back, and the model is told of it")
    void turnedDownStaysDown() {
        recommendPlenty();
        DailyPick daily = pick(Optional.empty());
        daily.make(DAY);
        List<Long> before = ids(daily.today().picks(), DailyPick.Kind.FILM);

        assertTrue(daily.turnDown(DailyPick.Kind.FILM, 300));
        assertFalse(daily.turnDown(DailyPick.Kind.FILM, 300), "only what is among the day's picks");

        List<Long> after = ids(daily.today().picks(), DailyPick.Kind.FILM);
        assertEquals(DailyPick.PER_KIND, after.size());
        assertFalse(after.contains(300L));
        assertTrue(after.containsAll(before.subList(1, before.size())));

        // Kept: read again, the day's picks are as they were.
        assertEquals(after, ids(pick(Optional.empty()).today().picks(), DailyPick.Kind.FILM));

        // The next day offers neither it nor what was offered before.
        AtomicReference<String> asked = new AtomicReference<>("");
        DailyPick again = new DailyPick(state, () -> library, (kind, id) -> Optional.ofNullable(recommended.get(id)),
                Optional.of((prompt, subject) -> {
                    if (subject.contains("film")) {
                        asked.set(prompt);
                    }
                    return Optional.empty();
                }),
                Clock.fixed(DAY.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
        again.make(DAY.plusDays(1));
        List<Long> next = ids(again.today().picks(), DailyPick.Kind.FILM);
        assertFalse(next.contains(300L));
        assertTrue(next.stream().noneMatch(after::contains));
        assertTrue(asked.get().contains("They turned these down"));
        assertTrue(asked.get().contains("City of Lost Children (2000)"));
    }

    @Test
    @DisplayName("a day without picks has them made behind the answer, which says so")
    void madeBehind() throws InterruptedException {
        recommendPlenty();
        DailyPick daily = pick(Optional.empty());

        assertTrue(daily.today().pending());
        Instant until = Instant.now().plusSeconds(10);
        DailyPick.Today today = daily.today();
        while (today.pending() && Instant.now().isBefore(until)) {
            Thread.sleep(20);
            today = daily.today();
        }

        assertFalse(today.pending());
        assertEquals(DailyPick.PER_KIND + 2, today.picks().size());
    }

    @Test
    @DisplayName("a library nobody identified has nothing to pick")
    void nothingKnown() {
        DailyPick daily = new DailyPick(state, List::of, (kind, id) -> Optional.empty(), Optional.empty(),
                Clock.fixed(DAY.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC));

        daily.make(DAY);

        assertTrue(daily.today().picks().isEmpty());
        assertFalse(daily.today().pending());
    }

    @Test
    @DisplayName("a title is looked up at the address set, its name made safe for it")
    void searchLink() {
        Recommendation amelie = new Recommendation(7, "Amélie & Co: 50% off?", Optional.empty(), Optional.of(2001),
                Optional.empty(), Optional.empty(), 8, 1000, Optional.empty());

        assertEquals(Optional.of("https://find.example/search/Am%C3%A9lie%20%26%20Co%3A%2050%25%20off%3F?y=2001"),
                DailyPick.searchLink("https://find.example/search/{title}?y={year}", amelie));
        assertEquals(Optional.empty(), DailyPick.searchLink("", amelie));
        assertEquals(Optional.of("https://find.example/?q=Am%C3%A9lie%20%26%20Co%3A%2050%25%20off%3F&y="),
                DailyPick.searchLink("https://find.example/?q={title}&y={year}",
                        new Recommendation(7, amelie.title(), Optional.empty(), Optional.empty(), Optional.empty(),
                                Optional.empty(), 8, 1000, Optional.empty())));
    }
}
