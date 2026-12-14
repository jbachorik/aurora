package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class VisionPhotoDescriberTest {

    private static String reply(String content) {
        return "{\"message\": {\"role\": \"assistant\", \"content\": " + content + "}, \"prompt_eval_count\": 300}";
    }

    @Test
    @DisplayName("a turn or a panel is read from the answer, in a code fence or not, and only if allowed")
    void number() {
        List<Integer> turns = List.of(0, 90, 180, 270);
        assertEquals(Optional.of(90), VisionPhotoDescriber.number(reply("\"{\\\"turn\\\": 90}\""), "turn", turns));
        assertEquals(Optional.of(3), VisionPhotoDescriber.number(
                reply("\"```json\\n{\\\"upright\\\": 3}\\n```\""), "upright", List.of(1, 2, 3, 4)));
        assertEquals(Optional.empty(), VisionPhotoDescriber.number(reply("\"{\\\"turn\\\": 45}\""), "turn", turns));
        assertEquals(Optional.empty(), VisionPhotoDescriber.number(reply("\"{\\\"turn\\\": 90.5}\""), "turn", turns));
        assertEquals(Optional.empty(), VisionPhotoDescriber.number(reply("\"It looks upright.\""), "turn", turns));
    }

    @Test
    @DisplayName("a label gives the line, the tags in lower case without repeats, and the people seen")
    void parseLabel() {
        String body = reply("\"{\\\"description\\\": \\\"palm trees on an empty beach.\\\", "
                + "\\\"tags\\\": [\\\"Beach\\\", \\\"palm  trees\\\", \\\"beach\\\", \\\"sea\\\"], "
                + "\\\"people\\\": 0}\"");
        assertEquals(Optional.of(new VisionPhotoDescriber.Label("Palm trees on an empty beach",
                List.of("beach", "palm trees", "sea"), 0)), VisionPhotoDescriber.parseLabel(body));
        assertEquals(2, VisionPhotoDescriber.parseLabel(reply(
                "\"{\\\"description\\\": \\\"Two hikers\\\", \\\"people\\\": 2}\"")).orElseThrow().people());
        assertEquals(Optional.empty(), VisionPhotoDescriber.parseLabel(reply("\"{\\\"tags\\\": []}\"")));
    }

    @Test
    @DisplayName("the model's line is read from its JSON, fenced or not, and tidied")
    void parse() {
        assertEquals(Optional.of("Two children building a sandcastle on a beach"),
                VisionPhotoDescriber.parse(reply("\"{\\\"description\\\": \\\"two children building a sandcastle on a beach.\\\"}\"")));
        assertEquals(Optional.of("A red tram in the snow"),
                VisionPhotoDescriber.parse(reply("\"```json\\n{\\\"description\\\": \\\"A red tram in the snow\\\"}\\n```\"")));
        // Left empty: nothing particular to say, which is an answer too.
        assertEquals(Optional.of(""), VisionPhotoDescriber.parse(reply("\"{\\\"description\\\": \\\"  \\\"}\"")));
        assertEquals(Optional.empty(), VisionPhotoDescriber.parse(reply("\"I cannot see\"")));
        assertEquals(Optional.empty(), VisionPhotoDescriber.parse("not json"));
    }

    @Test
    @DisplayName("what is known about a photograph comes before the question, when anything is")
    void question() {
        assertEquals("Q", VisionPhotoDescriber.question("Q", " "));
        assertEquals("What is known about it:\nIts folders: Malta 2019\n\nQ",
                VisionPhotoDescriber.question("Q", "Its folders: Malta 2019\n"));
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
