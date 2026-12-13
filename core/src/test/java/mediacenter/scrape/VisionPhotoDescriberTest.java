package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class VisionPhotoDescriberTest {

    private static String reply(String content) {
        return "{\"message\": {\"role\": \"assistant\", \"content\": " + content + "}, \"prompt_eval_count\": 300}";
    }

    @Test
    @DisplayName("the model's line is read from its JSON, fenced or not, and tidied")
    void parse() {
        assertEquals(Optional.of("Two children building a sandcastle on a beach"),
                VisionPhotoDescriber.parse(reply("\"{\\\"description\\\": \\\"two children building a sandcastle on a beach.\\\"}\"")));
        assertEquals(Optional.of("A red tram in the snow"),
                VisionPhotoDescriber.parse(reply("\"```json\\n{\\\"description\\\": \\\"A red tram in the snow\\\"}\\n```\"")));
        assertEquals(Optional.empty(), VisionPhotoDescriber.parse(reply("\"{\\\"description\\\": \\\"  \\\"}\"")));
        assertEquals(Optional.empty(), VisionPhotoDescriber.parse(reply("\"I cannot see\"")));
        assertEquals(Optional.empty(), VisionPhotoDescriber.parse("not json"));
    }

    @Test
    @DisplayName("a long line is cut at a word with an ellipsis")
    void tidy() {
        String line = VisionPhotoDescriber.tidy("word ".repeat(60));
        assertTrue(line.length() <= VisionPhotoDescriber.MOST_CHARACTERS, line);
        assertTrue(line.endsWith("…"), line);
        assertEquals("Spaces   collapse".replaceAll(" +", " "), VisionPhotoDescriber.tidy("  spaces \n  collapse. "));
    }
}
