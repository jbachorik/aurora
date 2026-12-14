package mediacenter.server;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * What the server is doing in the background, for the settings page's status
 * tab: each job with where it stands, the conversions asked for, and whether
 * ffmpeg is there.
 */
final class StatusReport {

    private StatusReport() {
    }

    /**
     * One background job.
     *
     * @param activity what it is doing; empty when it is off
     * @param off      why it is off, for a person, when it is
     */
    record Job(String id, String title, Optional<Activity> activity, String off) {
    }

    static JsonObject of(List<Job> jobs, List<Conversions.Listed> conversions, Optional<String> ffmpegProblem) {
        Map<String, JsonValue> body = new LinkedHashMap<>();
        List<JsonValue> shown = new ArrayList<>();
        for (Job job : jobs) {
            shown.add(job(job));
        }
        body.put("jobs", new JsonArray(shown));
        List<JsonValue> converting = new ArrayList<>();
        for (Conversions.Listed listed : conversions) {
            converting.add(conversion(listed));
        }
        body.put("conversions", new JsonArray(converting));
        Map<String, JsonValue> ffmpeg = new LinkedHashMap<>();
        ffmpeg.put("ready", new JsonBoolean(ffmpegProblem.isEmpty()));
        ffmpegProblem.ifPresent(problem -> ffmpeg.put("problem", new JsonString(problem)));
        body.put("ffmpeg", new JsonObject(ffmpeg));
        return new JsonObject(body);
    }

    private static JsonObject job(Job job) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("id", new JsonString(job.id()));
        members.put("title", new JsonString(job.title()));
        if (job.activity().isEmpty()) {
            members.put("state", new JsonString("off"));
            members.put("note", new JsonString(job.off()));
            return new JsonObject(members);
        }
        Activity.Snapshot now = job.activity().get().snapshot();
        members.put("state", new JsonString(now.state().name().toLowerCase(Locale.ROOT)));
        members.put("note", new JsonString(now.note()));
        if (now.total() > 0) {
            members.put("done", new JsonNumber(now.done()));
            members.put("total", new JsonNumber(now.total()));
        }
        now.until().ifPresent(until -> members.put("until", new JsonNumber(until.toEpochMilli())));
        return new JsonObject(members);
    }

    private static JsonObject conversion(Conversions.Listed listed) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        Path source = listed.source();
        members.put("name", new JsonString(String.valueOf(source.getFileName())));
        members.put("folder", new JsonString(String.valueOf(source.getParent())));
        members.put("state", new JsonString(listed.status().state().name().toLowerCase(Locale.ROOT)));
        members.put("progress", new JsonNumber(listed.status().progress()));
        listed.status().reason().ifPresent(reason -> members.put("reason", new JsonString(reason)));
        return new JsonObject(members);
    }
}
