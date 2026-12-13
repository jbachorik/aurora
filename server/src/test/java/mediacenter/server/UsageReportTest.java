package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import mediacenter.config.TvSettings;
import mediacenter.json.Json;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.scrape.UsageLedger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UsageReportTest {

    private static TvSettings.Scraping prices(String scraper) throws Exception {
        return TvSettings.fromJson(Json.parseObject("{\"mediaRoots\": [{\"path\": \"V\"}], \"scraper\": " + scraper + "}"),
                Path.of("state")).scraping();
    }

    @Test
    @DisplayName("each line costs its tokens at its service's price, and the total adds them up")
    void costs(@TempDir Path temp) throws Exception {
        UsageLedger ledger = new UsageLedger(temp.resolve("u.json"));
        ledger.used("Ollama", "reader", 1_500_000, 500_000, false);
        ledger.used("Jev", "judge", 800_000, 200_000, true);

        JsonObject report = UsageReport.of(ledger, prices("{\"jevPricePerMillionTokens\": 0.1}"));

        assertEquals(0.1, report.get("cost").map(value -> ((JsonNumber) value).value())
                .orElseThrow(), 1e-9, "Ollama a subscription, Jev a million tokens at 0.1");
        assertTrue(report.get("costOnDefapi").isEmpty(), "no DefAPI price for Ollama's work, no comparison");
    }

    @Test
    @DisplayName("with a DefAPI price for Ollama's work, the report says what everything would have cost there")
    void comparesWithDefapi(@TempDir Path temp) throws Exception {
        UsageLedger ledger = new UsageLedger(temp.resolve("u.json"));
        ledger.used("Ollama", "reader", 1_500_000, 500_000, false);
        ledger.used("Jev", "judge", 800_000, 200_000, true);
        TvSettings.Scraping prices = prices(
                "{\"jevPricePerMillionTokens\": 0.1, \"ollamaPriceOnDefapiPerMillionTokens\": 0.25}");

        assertEquals(0.5 + 0.1, UsageReport.of(ledger, prices).get("costOnDefapi")
                .map(value -> ((JsonNumber) value).value()).orElseThrow(), 1e-9);
    }
}
