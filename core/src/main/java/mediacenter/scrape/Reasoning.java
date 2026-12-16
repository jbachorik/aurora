package mediacenter.scrape;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonString;

/**
 * How much a model is let think before it answers: as little as it allows.
 *
 * <p>Every question put to Ollama here wants a short JSON answer, which a
 * model's reasoning only delays: a thinking model left to think took longer
 * than the time allowed for a title. So each request asks for no reasoning
 * ({@code "think": false}); a model that cannot be stopped from reasoning but
 * can be held to a level (gpt-oss) is asked for the lowest one; and a model
 * that refuses the field altogether is remembered and asked without it.
 */
final class Reasoning {

    private static final Logger LOG = Logger.getLogger(Reasoning.class.getName());

    /** Models that answered a request with the field by refusing it. */
    private static final Set<String> REFUSED = ConcurrentHashMap.newKeySet();

    private Reasoning() {
    }

    /** The least reasoning the model can be asked for. */
    static JsonValue least(String model) {
        String name = model.toLowerCase(Locale.ROOT);
        // gpt-oss ignores false and thinks anyway; it takes a level instead.
        return name.startsWith("gpt-oss") || name.contains("/gpt-oss")
                ? new JsonString("low")
                : new JsonBoolean(false);
    }

    /** Puts the least reasoning into a request body, unless the model refused the field before. */
    static void limit(Map<String, JsonValue> body, String model) {
        if (!REFUSED.contains(model)) {
            body.put("think", least(model));
        }
    }

    /**
     * Whether this answer refused the reasoning field, the first time this
     * model did: then the request is sent again without it.
     */
    static boolean refused(String model, int status, String responseBody) {
        if (status != 400 || responseBody == null
                || !responseBody.toLowerCase(Locale.ROOT).contains("think")) {
            return false;
        }
        boolean first = REFUSED.add(model);
        if (first) {
            LOG.log(Level.INFO, () -> "The model " + model
                    + " cannot be told how much to reason; asking it without that from now on");
        }
        return first;
    }

    /** For tests: forget the models that refused. */
    static void forgetRefusals() {
        REFUSED.clear();
    }
}
