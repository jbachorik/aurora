package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import mediacenter.json.Json;
import mediacenter.json.JsonValue.JsonObject;

class JevMatchRefereeTest {

    private static final List<TitleCandidate> CANDIDATES = List.of(
            candidate(1, "Ordinatory", 2010),
            candidate(2, "The Interns", 2014));

    private static TitleCandidate candidate(long id, String name, int year) {
        return new TitleCandidate(id, name, List.of(), Optional.of(year), Optional.of("About " + name),
                Optional.empty(), Optional.empty());
    }

    @Test
    @DisplayName("the question names every candidate, and none of them, as choices")
    void asksASingleChoice() {
        JevMatchReferee referee = new JevMatchReferee("https://example.test/", "key", "typesafe/jev-1.14.0", 0.8);

        JsonObject body = referee.requestBody("series", "A folder named \"Ordinatory\".", CANDIDATES);

        assertEquals("typesafe/jev-1.14.0", body.string("model").orElseThrow());
        assertEquals("A folder named \"Ordinatory\".", body.string("state").orElseThrow());
        JsonObject question = (JsonObject) ((JsonObject) body.get("questions").orElseThrow()).get("match").orElseThrow();
        assertEquals("choice", question.string("type").orElseThrow());
        JsonObject criteria = (JsonObject) question.get("criteria").orElseThrow();
        assertEquals(List.of("candidate1", "candidate2", "none"), List.copyOf(criteria.members().keySet()));
        assertTrue(criteria.string("candidate1").orElseThrow().startsWith("Ordinatory (2010)"));
    }

    @Test
    @DisplayName("a sure pick is taken; an unsure one, or none, is no match")
    void takesOnlyASurePick() {
        assertEquals(Optional.of(CANDIDATES.get(0)), JevMatchReferee.pick(answer("candidate1", 0.93), CANDIDATES, 0.8));
        assertEquals(Optional.empty(), JevMatchReferee.pick(answer("candidate1", 0.6), CANDIDATES, 0.8));
        assertEquals(Optional.empty(), JevMatchReferee.pick(answer("none", 0.99), CANDIDATES, 0.8));
        assertEquals(Optional.empty(), JevMatchReferee.pick(answer("candidate7", 0.99), CANDIDATES, 0.8));
        assertEquals(Optional.empty(), JevMatchReferee.pick("{\"answers\": {}}", CANDIDATES, 0.8));
        assertEquals(Optional.empty(), JevMatchReferee.pick("not json", CANDIDATES, 0.8));
    }

    @Test
    @DisplayName("whether a folder is one series is a choice between one series and a collection")
    void asksForTheShape() {
        JevMatchReferee referee = new JevMatchReferee("https://example.test/", "key", "typesafe/jev-1.14.0", 0.8);

        JsonObject body = referee.shapeRequestBody("A folder named \"Animated\".");

        assertEquals("A folder named \"Animated\".", body.string("state").orElseThrow());
        JsonObject question = (JsonObject) ((JsonObject) body.get("questions").orElseThrow()).get("shape").orElseThrow();
        JsonObject criteria = (JsonObject) question.get("criteria").orElseThrow();
        assertEquals(List.of("series", "collection"), List.copyOf(criteria.members().keySet()));
    }

    @Test
    @DisplayName("a sure answer on the shape is taken; an unsure or strange one is no answer")
    void takesOnlyASureShape() {
        assertEquals(Optional.of(false), JevMatchReferee.shape(shapeAnswer("collection", 0.95), 0.8));
        assertEquals(Optional.of(true), JevMatchReferee.shape(shapeAnswer("series", 0.9), 0.8));
        assertEquals(Optional.empty(), JevMatchReferee.shape(shapeAnswer("collection", 0.6), 0.8));
        assertEquals(Optional.empty(), JevMatchReferee.shape(shapeAnswer("candidate1", 0.99), 0.8));
        assertEquals(Optional.empty(), JevMatchReferee.shape("not json", 0.8));
    }

    private static String shapeAnswer(String choice, double probability) {
        return answer(choice, probability).replace("\"match\"", "\"shape\"");
    }

    private static String answer(String choice, double probability) {
        return """
                {"model": "typesafe/jev-1.14.0",
                 "answers": {"match": {"type": "choice", "choice": "%s",
                   "probabilities": {"%s": %s, "other": %s}, "confidence": 0.7}},
                 "usage": {"input_tokens": 120, "output_tokens": 0}}
                """.formatted(choice, choice, probability, 1 - probability);
    }
}
