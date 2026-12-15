package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import mediacenter.json.JsonValue.JsonObject;

class StatusReportTest {

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    @Test
    @DisplayName("a job that is off says why, and one under way says how far it is")
    void offAndWorking() {
        Activity labelling = new Activity(Clock.fixed(NOW, ZoneOffset.UTC));
        labelling.working("120 of 400 labelled", 120, 400);

        JsonObject report = StatusReport.of(List.of(
                new StatusReport.Job("photos", "Labelling photographs", Optional.of(labelling), "unused"),
                new StatusReport.Job("tempo", "Measuring", Optional.empty(), "No music folder")),
                List.of(), Optional.empty());

        List<JsonObject> jobs = report.objectArray("jobs");
        assertEquals("working", jobs.get(0).string("state").orElseThrow());
        assertEquals("120 of 400 labelled", jobs.get(0).string("note").orElseThrow());
        assertEquals(120L, jobs.get(0).longValue("done").orElseThrow());
        assertEquals(400L, jobs.get(0).longValue("total").orElseThrow());
        assertEquals("off", jobs.get(1).string("state").orElseThrow());
        assertEquals("No music folder", jobs.get(1).string("note").orElseThrow());
        assertFalse(jobs.get(1).get("total").isPresent());
        assertTrue(report.objectArray("conversions").isEmpty());
        assertTrue(((JsonObject) report.get("ffmpeg").orElseThrow()).booleanValue("ready", false));
    }

    @Test
    @DisplayName("a job resting keeps its counts and says until when")
    void restingKeepsCounts() {
        Activity labelling = new Activity(Clock.fixed(NOW, ZoneOffset.UTC));
        labelling.working("working", 5, 10);
        labelling.resting("the model failed", Duration.ofMinutes(10));

        JsonObject job = StatusReport.of(List.of(new StatusReport.Job("photos", "Labelling", Optional.of(labelling),
                "")), List.of(), Optional.of("ffmpeg was not found")).objectArray("jobs").getFirst();

        assertEquals("resting", job.string("state").orElseThrow());
        assertEquals(5L, job.longValue("done").orElseThrow());
        assertEquals(NOW.plus(Duration.ofMinutes(10)).toEpochMilli(), job.longValue("until").orElseThrow());
    }

    @Test
    @DisplayName("ffmpeg missing is said, with why")
    void ffmpegMissing() {
        JsonObject ffmpeg = (JsonObject) StatusReport.of(List.of(), List.of(), Optional.of("ffmpeg was not found"))
                .get("ffmpeg").orElseThrow();

        assertFalse(ffmpeg.booleanValue("ready", true));
        assertEquals("ffmpeg was not found", ffmpeg.string("problem").orElseThrow());
    }
}
