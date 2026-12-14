package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.json.Json;

class ArtistInfoTest {

    @TempDir
    Path state;

    private static final String ARTICLE = "Koop is a Swedish nu jazz duo.\nThey met in 1995.\n\n== History ==\nMore.";

    @Test
    void readsWikipediasAnswer() {
        String body = """
                {"batchcomplete":true,"query":{"pages":[{"pageid":1,"ns":0,"title":"Koop (band)",
                "description":"Swedish nu jazz duo","extract":"Koop is a Swedish duo."}]}}""";
        assertEquals(Optional.of(new ArtistInfo.Page("Koop (band)", "Swedish nu jazz duo", "Koop is a Swedish duo.", false)),
                ArtistInfo.page(body));
        assertEquals(Optional.empty(), ArtistInfo.page("""
                {"query":{"pages":[{"ns":0,"title":"Nobody (band)","missing":true}]}}"""));
        assertTrue(ArtistInfo.page("""
                {"query":{"pages":[{"title":"Koop","extract":"Koop may mean:","pageprops":{"disambiguation":""}}]}}""")
                .orElseThrow().disambiguation());
        assertEquals(Optional.empty(), ArtistInfo.page("not json"));
    }

    @Test
    void takesOnlyAPageAboutMusic() {
        assertTrue(ArtistInfo.musical(new ArtistInfo.Page("Metallica", "American heavy metal band", "Metallica is…", false)));
        assertFalse(ArtistInfo.musical(new ArtistInfo.Page("Koop", "Town in Germany", "Koop is a town.", false)));
        assertFalse(ArtistInfo.musical(new ArtistInfo.Page("Koop", "", "Koop may mean: a band", true)));
        assertTrue(ArtistInfo.musical(new ArtistInfo.Page("Koop", "", "Koop is a Swedish jazz duo.", false)));
    }

    @Test
    void keepsTheOpening() {
        assertEquals("Koop is a Swedish nu jazz duo.\nThey met in 1995.", ArtistInfo.opening(ARTICLE));
        String long_ = "A sentence about the band. ".repeat(100);
        String opening = ArtistInfo.opening(long_);
        assertTrue(opening.length() <= ArtistInfo.OPENING_KEPT && opening.endsWith("band."), opening);
    }

    @Test
    void picksAtMostFiveFacts() throws Exception {
        assertEquals(List.of("One.", "Two."), ArtistInfo.facts(Json.parseObject("{\"facts\":[\" One. \",\"\",\"Two.\",3]}")));
        assertEquals(5, ArtistInfo.facts(Json.parseObject("{\"facts\":[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\"]}")).size());
        assertEquals(List.of(), ArtistInfo.facts(Json.parseObject("{}")));
    }

    @Test
    void looksUpOnceAndKeepsIt() throws Exception {
        List<String> asked = new ArrayList<>();
        Map<String, ArtistInfo.Page> wiki = Map.of(
                "Koop (band)", new ArtistInfo.Page("Koop (band)", "Swedish nu jazz duo", ARTICLE, false),
                "Koop", new ArtistInfo.Page("Koop", "", "Koop may mean:", true));
        ArtistInfo.Encyclopedia encyclopedia = title -> {
            asked.add(title);
            return Optional.ofNullable(wiki.get(title));
        };
        List<String> prompts = new ArrayList<>();
        var facts = Json.parseObject("{\"facts\":[\"They met in 1995.\"]}");
        ArtistInfo info = new ArtistInfo(state, encyclopedia, Optional.of((prompt, subject) -> {
            prompts.add(prompt);
            return Optional.of(facts);
        }), "https://wiki.test/wiki/", Clock.systemUTC());

        assertTrue(info.artist("Koop").looking());
        ArtistInfo.Artist found = settle(info, "Koop");
        assertEquals("Koop (band)", found.title());
        assertEquals("Swedish nu jazz duo", found.description());
        assertEquals(List.of("They met in 1995."), found.facts());
        assertEquals("https://wiki.test/wiki/Koop_(band)", found.url());
        assertEquals(List.of("Koop (band)"), asked);
        assertTrue(prompts.getFirst().contains("== History =="), "the model reads the whole article");

        ArtistInfo again = new ArtistInfo(state, title -> { throw new AssertionError("asked again"); },
                Optional.empty(), "https://wiki.test/wiki/", Clock.systemUTC());
        assertEquals("Koop (band)", again.artist("koop").title());
    }

    @Test
    void asksAboutAMissAgainOnlyAfterAWhile() throws Exception {
        List<String> asked = new ArrayList<>();
        Instant now = Instant.parse("2026-12-14T10:00:00Z");
        ArtistInfo info = new ArtistInfo(state, title -> {
            asked.add(title);
            return Optional.empty();
        }, Optional.empty(), "https://wiki.test/wiki/", Clock.fixed(now, ZoneOffset.UTC));
        assertFalse(settle(info, "Nobody").found());
        assertEquals(ArtistInfo.titles("Nobody"), asked);
        assertFalse(info.artist("Nobody").looking());
        assertEquals(ArtistInfo.titles("Nobody").size(), asked.size());

        ArtistInfo later = new ArtistInfo(state, title -> Optional.empty(), Optional.empty(), "https://wiki.test/wiki/",
                Clock.fixed(now.plus(ArtistInfo.MISS_KEPT).plus(Duration.ofMinutes(1)), ZoneOffset.UTC));
        assertTrue(later.artist("Nobody").looking());
        settle(later, "Nobody");
    }

    private static ArtistInfo.Artist settle(ArtistInfo info, String artist) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            ArtistInfo.Artist known = info.artist(artist);
            if (!known.looking()) {
                return known;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("never settled");
    }
}
