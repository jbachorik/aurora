package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpServer;

import mediacenter.json.Json;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonString;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReasoningTest {

    @AfterEach
    void forget() {
        Reasoning.forgetRefusals();
    }

    @Test
    @DisplayName("a model is asked not to reason, and gpt-oss, which cannot stop, to reason little")
    void asksForTheLeast() {
        assertEquals(new JsonBoolean(false), Reasoning.least("deepseek-v4.1-flash"));
        assertEquals(new JsonBoolean(false), Reasoning.least("qwen3:8b"));
        assertEquals(new JsonString("low"), Reasoning.least("gpt-oss:20b"));
        assertEquals(new JsonString("low"), Reasoning.least("GPT-OSS:120b-cloud"));
    }

    @Test
    @DisplayName("a model that refuses the field is asked once more without it, and from then on")
    void remembersARefusal() {
        Map<String, JsonValue> body = new LinkedHashMap<>();
        Reasoning.limit(body, "plain-model");
        assertTrue(body.containsKey("think"));

        assertFalse(Reasoning.refused("plain-model", 500, "\"think\" broke"), "only a 400 is a refusal");
        assertFalse(Reasoning.refused("plain-model", 400, "{\"error\":\"model not found\"}"));
        assertTrue(Reasoning.refused("plain-model", 400, "{\"error\":\"\\\"plain-model\\\" does not support thinking\"}"));
        assertFalse(Reasoning.refused("plain-model", 400, "does not support thinking"), "asked again once, not forever");

        Map<String, JsonValue> later = new LinkedHashMap<>();
        Reasoning.limit(later, "plain-model");
        assertFalse(later.containsKey("think"));
    }

    @Test
    @DisplayName("the title service asks without the field when the model refuses it")
    void theTitleServiceAsksAgain() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/chat", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            boolean refuse = body.contains("\"think\"");
            byte[] answer = (refuse
                    ? "{\"error\":\"\\\"stubborn\\\" does not support thinking\"}"
                    : "{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"title\\\":\\\"Zoya\\\"}\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(refuse ? 400 : 200, answer.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(answer);
            }
        });
        server.start();
        try {
            OllamaTitleService service = new OllamaTitleService(
                    "http://127.0.0.1:" + server.getAddress().getPort(), Optional.empty(), "stubborn");
            var answer = service.answer("Which title?", "zoya", Duration.ofSeconds(5));
            assertEquals(Optional.of("Zoya"), answer.flatMap(reply -> reply.nonBlankString("title")));
            assertEquals(2, bodies.size());
            assertTrue(Json.parseObject(bodies.get(0)).get("think").isPresent());
            assertFalse(Json.parseObject(bodies.get(1)).get("think").isPresent());
        } finally {
            server.stop(0);
        }
    }
}
