package mediacenter.server;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import mediacenter.config.TvSettings;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.scrape.UsageLedger;

/**
 * The models' use for the settings page: each line with what it cost at the
 * prices set and, where a DefAPI price for Ollama's work is set, what the
 * same tokens would have cost there.
 */
final class UsageReport {

    static final String OLLAMA = "Ollama";
    static final String JEV = "Jev";

    private UsageReport() {
    }

    static JsonObject of(UsageLedger ledger, TvSettings.Scraping prices) {
        boolean comparing = prices.ollamaPriceOnDefapiPerMillionTokens() > 0;
        List<JsonValue> lines = new ArrayList<>();
        double total = 0;
        double totalOnDefapi = 0;
        for (UsageLedger.Entry entry : ledger.entries()) {
            double cost = cost(entry, prices);
            double onDefapi = onDefapi(entry, prices);
            total += cost;
            totalOnDefapi += onDefapi;
            Map<String, JsonValue> line = new LinkedHashMap<>();
            line.put("service", new JsonString(entry.service()));
            line.put("model", new JsonString(entry.model()));
            line.put("requests", new JsonNumber(entry.requests()));
            line.put("inputTokens", new JsonNumber(entry.inputTokens()));
            line.put("outputTokens", new JsonNumber(entry.outputTokens()));
            line.put("estimated", new JsonBoolean(entry.estimated()));
            line.put("cost", new JsonNumber(cost));
            if (comparing) {
                line.put("costOnDefapi", new JsonNumber(onDefapi));
            }
            lines.add(new JsonObject(line));
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("since", new JsonString(ledger.since().toString()));
        body.put("entries", new JsonArray(lines));
        body.put("cost", new JsonNumber(total));
        if (comparing) {
            body.put("costOnDefapi", new JsonNumber(totalOnDefapi));
        }
        return new JsonObject(body);
    }

    /** What a service's model cost: its tokens at its service's price per million. */
    static double cost(UsageLedger.Entry entry, TvSettings.Scraping prices) {
        return perMillion(entry, switch (entry.service()) {
            case OLLAMA -> prices.ollamaPricePerMillionTokens();
            case JEV -> prices.jevPricePerMillionTokens();
            default -> 0;
        });
    }

    /** What it would have cost with everything on DefAPI, where Jev already is. */
    static double onDefapi(UsageLedger.Entry entry, TvSettings.Scraping prices) {
        return switch (entry.service()) {
            case OLLAMA -> perMillion(entry, prices.ollamaPriceOnDefapiPerMillionTokens());
            case JEV -> perMillion(entry, prices.jevPricePerMillionTokens());
            default -> 0;
        };
    }

    private static double perMillion(UsageLedger.Entry entry, double price) {
        return entry.tokens() * price / 1_000_000;
    }
}
