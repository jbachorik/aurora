package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class VisionAnimationCheckTest {

    @Test
    @DisplayName("the model's answer is read, fenced or not, and anything else says nothing")
    void readsTheAnswer() {
        assertEquals(Optional.of(true), VisionAnimationCheck.parse(
                "{\"message\": {\"content\": \"{\\\"animated\\\": true}\"}}"));
        assertEquals(Optional.of(false), VisionAnimationCheck.parse(
                "{\"message\": {\"content\": \"```json\\n{\\\"animated\\\": false}\\n```\"}}"));
        assertEquals(Optional.empty(), VisionAnimationCheck.parse(
                "{\"message\": {\"content\": \"{\\\"animated\\\": \\\"maybe\\\"}\"}}"));
        assertEquals(Optional.empty(), VisionAnimationCheck.parse("not json"));
    }

    @Test
    @DisplayName("a video that gives no frames is undecided, and nobody is asked")
    void noFramesNoVerdict() {
        VisionAnimationCheck check = new VisionAnimationCheck("http://127.0.0.1:9", Optional.empty(), "m",
                (video, count) -> List.of());
        assertEquals(Optional.empty(), check.isAnimated(Path.of("film.mkv")));
    }
}
