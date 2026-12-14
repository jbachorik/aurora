package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import mediacenter.json.Json;
import mediacenter.json.JsonException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UsageLedgerTest {

    private static final Instant MONDAY = Instant.parse("2026-12-14T08:00:00Z");

    @Test
    @DisplayName("answers are totalled per service and model, and a restart remembers them")
    void totalsAndRemembers(@TempDir Path temp) {
        Path file = temp.resolve("state").resolve("model-usage.json");
        UsageLedger ledger = new UsageLedger(file, Clock.fixed(MONDAY, ZoneOffset.UTC));
        ledger.used("Ollama", "reader", 100, 20, false);
        ledger.used("Ollama", "reader", 50, 10, false);
        ledger.used("Jev", "judge", 300, 40, true);

        UsageLedger later = new UsageLedger(file, Clock.systemUTC());
        assertEquals(MONDAY, later.since());
        assertEquals(List.of(
                new UsageLedger.Entry("Ollama", "reader", 2, 150, 30, false),
                new UsageLedger.Entry("Jev", "judge", 1, 300, 40, true)), later.entries());
    }

    @Test
    @DisplayName("counting afresh forgets the totals and starts from now")
    void startsAfresh(@TempDir Path temp) {
        Path file = temp.resolve("model-usage.json");
        UsageLedger ledger = new UsageLedger(file, Clock.fixed(MONDAY, ZoneOffset.UTC));
        ledger.used("Ollama", "reader", 100, 20, false);
        ledger.reset();
        assertEquals(List.of(), new UsageLedger(file).entries());
    }

    @Test
    @DisplayName("a file that cannot be read is counted afresh, not fatal")
    void unreadableFile(@TempDir Path temp) throws IOException {
        Path file = Files.writeString(temp.resolve("model-usage.json"), "{not json");
        assertEquals(List.of(), new UsageLedger(file).entries());
    }

    @Test
    @DisplayName("token counts are read as Ollama gives them, and from a usage block under either naming")
    void readsTokenCounts() throws JsonException {
        assertEquals(List.of(120L, 7L), list(ModelUsage.ollamaTokens(Json.parseObject(
                "{\"message\": {}, \"prompt_eval_count\": 120, \"eval_count\": 7}"))));
        assertTrue(ModelUsage.ollamaTokens(Json.parseObject("{\"message\": {}}")).isEmpty());
        assertEquals(List.of(10L, 2L), list(ModelUsage.usageTokens(Json.parseObject(
                "{\"usage\": {\"input_tokens\": 10, \"output_tokens\": 2}}"))));
        assertEquals(List.of(11L, 3L), list(ModelUsage.usageTokens(Json.parseObject(
                "{\"usage\": {\"prompt_tokens\": 11, \"completion_tokens\": 3}}"))));
        assertTrue(ModelUsage.usageTokens(Json.parseObject("{\"answers\": {}}")).isEmpty());
    }

    @Test
    @DisplayName("Jev's tokens are guessed from the text's length when it reports none")
    void guessesJevTokens(@TempDir Path temp) {
        UsageLedger ledger = new UsageLedger(temp.resolve("u.json"));
        JevMatchReferee.count(ledger, "judge", "x".repeat(400), "{\"answers\": {}}");
        JevMatchReferee.count(ledger, "judge", "x", "{\"answers\": {}, \"usage\": {\"input_tokens\": 5, \"output_tokens\": 1}}");
        assertEquals(List.of(new UsageLedger.Entry("Jev", "judge", 2, 100 + 5, 4 + 1, true)), ledger.entries());
    }

    private static List<Long> list(Optional<long[]> tokens) {
        long[] found = tokens.orElseThrow();
        return List.of(found[0], found[1]);
    }
}
