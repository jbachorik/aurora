package mediacenter.scrape;

import java.util.Optional;

import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;

/** Where the language models' answers are counted: one call per answer received. */
@FunctionalInterface
public interface ModelUsage {

    /**
     * @param service      who answered, as "Ollama" or "Jev"
     * @param model        which model
     * @param inputTokens  the tokens sent, as the service counted them
     * @param outputTokens the tokens received
     * @param estimated    whether the counts are guessed from the text's length,
     *                     the service having reported none
     */
    void used(String service, String model, long inputTokens, long outputTokens, boolean estimated);

    /** Counts nothing. */
    static ModelUsage none() {
        return (service, model, inputTokens, outputTokens, estimated) -> { };
    }

    /** Roughly how many tokens a text is: four characters to a token, the usual rule of thumb. */
    static long estimateTokens(String text) {
        return (text.length() + 3) / 4;
    }

    /** Ollama's own counts in an answer: {@code prompt_eval_count} and {@code eval_count}. */
    static Optional<long[]> ollamaTokens(JsonObject answer) {
        Optional<Long> input = number(answer, "prompt_eval_count");
        Optional<Long> output = number(answer, "eval_count");
        if (input.isEmpty() && output.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new long[] {input.orElse(0L), output.orElse(0L)});
    }

    /**
     * A usage block's counts, under the names the common APIs give them:
     * {@code input_tokens}/{@code output_tokens} or
     * {@code prompt_tokens}/{@code completion_tokens}.
     */
    static Optional<long[]> usageTokens(JsonObject answer) {
        Optional<JsonObject> usage = answer.get("usage")
                .flatMap(value -> value instanceof JsonObject block ? Optional.of(block) : Optional.empty());
        if (usage.isEmpty()) {
            return Optional.empty();
        }
        Optional<Long> input = number(usage.get(), "input_tokens").or(() -> number(usage.get(), "prompt_tokens"));
        Optional<Long> output = number(usage.get(), "output_tokens")
                .or(() -> number(usage.get(), "completion_tokens"));
        if (input.isEmpty() && output.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new long[] {input.orElse(0L), output.orElse(0L)});
    }

    private static Optional<Long> number(JsonObject object, String key) {
        return object.get(key).flatMap((JsonValue value) -> value instanceof JsonNumber(double number)
                ? Optional.of((long) number) : Optional.empty());
    }
}
