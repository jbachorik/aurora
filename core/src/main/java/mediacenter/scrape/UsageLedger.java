package mediacenter.scrape;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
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
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * The models' use, totalled per service and model since a day, and kept in a
 * file so that a restart does not forget it.
 */
public final class UsageLedger implements ModelUsage {

    private static final Logger LOG = Logger.getLogger(UsageLedger.class.getName());

    /** One service's model, totalled. */
    public record Entry(String service, String model, long requests, long inputTokens, long outputTokens,
            boolean estimated) {

        public long tokens() {
            return inputTokens + outputTokens;
        }

        Entry plus(long input, long output, boolean guessed) {
            return new Entry(service, model, requests + 1, inputTokens + input, outputTokens + output,
                    estimated || guessed);
        }
    }

    private final Path file;
    private final Clock clock;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private Instant since;

    public UsageLedger(Path file) {
        this(file, Clock.systemUTC());
    }

    UsageLedger(Path file, Clock clock) {
        this.file = file;
        this.clock = clock;
        this.since = clock.instant();
        load();
    }

    @Override
    public synchronized void used(String service, String model, long inputTokens, long outputTokens,
            boolean estimated) {
        String key = service + "\n" + model;
        Entry before = entries.getOrDefault(key, new Entry(service, model, 0, 0, 0, false));
        entries.put(key, before.plus(Math.max(0, inputTokens), Math.max(0, outputTokens), estimated));
        save();
    }

    /** Since when it is counted. */
    public synchronized Instant since() {
        return since;
    }

    public synchronized List<Entry> entries() {
        return List.copyOf(entries.values());
    }

    /** Starts counting afresh, from now. */
    public synchronized void reset() {
        entries.clear();
        since = clock.instant();
        save();
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            JsonObject document = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            document.nonBlankString("since").ifPresent(text -> since = Instant.parse(text));
            document.get("entries").ifPresent(value -> {
                if (value instanceof JsonArray(List<JsonValue> elements)) {
                    for (JsonValue element : elements) {
                        if (element instanceof JsonObject entry) {
                            read(entry).ifPresent(found -> entries.put(found.service() + "\n" + found.model(), found));
                        }
                    }
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.WARNING, () -> "The model use in " + file + " could not be read; counting afresh");
        }
    }

    private static Optional<Entry> read(JsonObject entry) {
        Optional<String> service = entry.nonBlankString("service");
        Optional<String> model = entry.nonBlankString("model");
        if (service.isEmpty() || model.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Entry(service.get(), model.get(), entry.longValue("requests").orElse(0L),
                entry.longValue("inputTokens").orElse(0L), entry.longValue("outputTokens").orElse(0L),
                entry.booleanValue("estimated", false)));
    }

    private void save() {
        List<JsonValue> written = new ArrayList<>();
        for (Entry entry : entries.values()) {
            Map<String, JsonValue> members = new LinkedHashMap<>();
            members.put("service", new JsonString(entry.service()));
            members.put("model", new JsonString(entry.model()));
            members.put("requests", new JsonNumber(entry.requests()));
            members.put("inputTokens", new JsonNumber(entry.inputTokens()));
            members.put("outputTokens", new JsonNumber(entry.outputTokens()));
            members.put("estimated", new JsonBoolean(entry.estimated()));
            written.add(new JsonObject(members));
        }
        Map<String, JsonValue> document = new LinkedHashMap<>();
        document.put("since", new JsonString(since.toString()));
        document.put("entries", new JsonArray(written));
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path part = file.resolveSibling(file.getFileName() + ".part");
            Files.writeString(part, Json.write(new JsonObject(document)), StandardCharsets.UTF_8);
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "The model use could not be kept in " + file + ": " + e.getMessage());
        }
    }
}
