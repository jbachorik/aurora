package mediacenter.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import mediacenter.config.TvSettings;
import mediacenter.json.JsonException;
import mediacenter.json.JsonFiles;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * Reading and changing the server's configuration file from its settings
 * page.
 *
 * <p>What is shown is every setting with its value, defaults included. What is
 * saved is checked exactly as the server checks the file when it starts, and
 * a few values the reader would quietly replace — a port out of range, say —
 * are refused instead, so that what is saved is what was asked for. The file
 * before the change is kept beside it as {@code .bak}. API keys are never sent
 * to the page: it gets a mask, and a mask sent back keeps the key there is.
 *
 * <p>The file keeps only what differs from the defaults, so that it stays
 * readable and later defaults still reach whatever was left at its default.
 */
final class SettingsPage {

    /** What the page shows in place of a key that is set. */
    static final String SECRET_MASK = "********";

    private static final List<String> SECRET_KEYS = List.of("ollamaApiKey", "tvdbApiKey", "tmdbApiKey", "jevApiKey");

    private final Path file;
    private final TvSettings current;
    private final Path defaultStateDirectory;
    private final Runnable apply;

    /**
     * @param file  the configuration file the server was started from
     * @param apply told once a change is saved; restarts the server with it
     */
    SettingsPage(Path file, TvSettings current, Path defaultStateDirectory, Runnable apply) {
        this.file = file;
        this.current = current;
        this.defaultStateDirectory = defaultStateDirectory;
        this.apply = apply;
    }

    Path file() {
        return file;
    }

    /** The settings as the page shows them, keys masked. */
    JsonObject shown() {
        return withScraper(current.toJson(), scraper -> {
            for (String key : SECRET_KEYS) {
                if (scraper.get(key) instanceof JsonString(String value) && !value.isEmpty()) {
                    scraper.put(key, new JsonString(SECRET_MASK));
                }
            }
        });
    }

    /** A change that cannot be saved; the message is for the person who made it. */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;

        Refused(String message) {
            super(message);
        }
    }

    /**
     * Checks and saves a change, then has it applied.
     *
     * @return the settings as saved
     */
    TvSettings save(JsonObject submitted) throws Refused, IOException {
        JsonObject document = withScraper(submitted, scraper -> {
            JsonObject before = (JsonObject) current.toJson().get("scraper").orElseThrow();
            for (String key : SECRET_KEYS) {
                if (scraper.get(key) instanceof JsonString(String value) && value.equals(SECRET_MASK)) {
                    scraper.put(key, before.get(key).orElse(new JsonString("")));
                }
            }
        });
        refuseWhatTheReaderWouldReplace(document);
        TvSettings saved;
        try {
            saved = TvSettings.fromJson(document, defaultStateDirectory);
        } catch (JsonException | IllegalArgumentException e) {
            throw new Refused(e.getMessage());
        }
        if (Files.exists(file)) {
            Files.copy(file, backup(), StandardCopyOption.REPLACE_EXISTING);
        }
        JsonFiles.write(file, withoutDefaults(saved));
        apply.run();
        return saved;
    }

    /**
     * The settings with every member that is at its default left out. What a
     * default is can depend on other settings (the library follows the first
     * media root, the ledger the state folder), so the defaults are those of
     * the same media roots and state folder; and the result is read back to
     * make sure it means the same settings, or all of them are written.
     */
    JsonObject withoutDefaults(TvSettings settings) {
        JsonObject full = settings.toJson();
        Map<String, JsonValue> essentials = new LinkedHashMap<>();
        essentials.put("mediaRoots", full.get("mediaRoots").orElseThrow());
        essentials.put("stateDirectory", full.get("stateDirectory").orElseThrow());
        JsonObject defaults;
        try {
            defaults = TvSettings.fromJson(new JsonObject(essentials), defaultStateDirectory).toJson();
        } catch (JsonException | IllegalArgumentException e) {
            return full;
        }
        Map<String, JsonValue> kept = new LinkedHashMap<>();
        for (Map.Entry<String, JsonValue> member : full.members().entrySet()) {
            String key = member.getKey();
            if (member.getValue() instanceof JsonObject section
                    && defaults.get(key).orElse(null) instanceof JsonObject defaultSection) {
                Map<String, JsonValue> changed = new LinkedHashMap<>();
                section.members().forEach((name, value) -> {
                    if (!value.equals(defaultSection.get(name).orElse(null))) {
                        changed.put(name, value);
                    }
                });
                if (!changed.isEmpty()) {
                    kept.put(key, new JsonObject(changed));
                }
            } else if (key.equals("mediaRoots")
                    || (key.equals("stateDirectory") && !settings.stateDirectory().equals(defaultStateDirectory))
                    || (!key.equals("stateDirectory") && !member.getValue().equals(defaults.get(key).orElse(null)))) {
                kept.put(key, member.getValue());
            }
        }
        JsonObject pruned = new JsonObject(kept);
        try {
            if (TvSettings.fromJson(pruned, defaultStateDirectory).equals(settings)) {
                return pruned;
            }
        } catch (JsonException | IllegalArgumentException e) {
            // Written in full below.
        }
        return full;
    }

    /** Where the file before the last change is kept. */
    Path backup() {
        return file.resolveSibling(file.getFileName() + ".bak");
    }

    private static void refuseWhatTheReaderWouldReplace(JsonObject document) throws Refused {
        if (document.objectArray("mediaRoots").stream().noneMatch(root -> root.nonBlankString("path").isPresent())) {
            throw new Refused("Name at least one media root, with its path");
        }
        Optional<JsonObject> server = section(document, "server");
        if (server.isPresent()) {
            Optional<JsonValue> port = server.get().get("port");
            if (port.isPresent() && !(port.get() instanceof JsonNumber(double value)
                    && value == Math.rint(value) && value >= 0 && value <= 65535)) {
                throw new Refused("The port is a whole number from 0 to 65535");
            }
        }
        Optional<JsonObject> ingest = section(document, "ingest");
        if (ingest.isPresent()) {
            Optional<JsonValue> threshold = ingest.get().get("confidenceThreshold");
            if (threshold.isPresent() && !(threshold.get() instanceof JsonNumber(double value)
                    && value >= 0 && value <= 1)) {
                throw new Refused("The confidence threshold is a number from 0 to 1");
            }
        }
        for (String name : List.of("server", "ingest", "conversion")) {
            Optional<JsonObject> members = section(document, name);
            if (members.isEmpty()) {
                continue;
            }
            for (Map.Entry<String, JsonValue> member : members.get().members().entrySet()) {
                if (member.getValue() instanceof JsonNumber(double value) && value < 0) {
                    throw new Refused(member.getKey() + " cannot be negative");
                }
            }
        }
    }

    private static Optional<JsonObject> section(JsonObject document, String name) {
        return document.get(name).flatMap(value -> value instanceof JsonObject object
                ? Optional.of(object)
                : Optional.empty());
    }

    private interface Change {
        void apply(Map<String, JsonValue> ingest);
    }

    /** A copy of the document with its ingest section changed. */
    /** The document with its scraper section changed: where the keys are kept. */
    private static JsonObject withScraper(JsonObject document, Change change) {
        Map<String, JsonValue> members = new LinkedHashMap<>(document.members());
        Map<String, JsonValue> scraper = new LinkedHashMap<>(section(document, "scraper")
                .map(JsonObject::members).orElse(Map.of()));
        change.apply(scraper);
        members.put("scraper", new JsonObject(scraper));
        return new JsonObject(members);
    }
}
