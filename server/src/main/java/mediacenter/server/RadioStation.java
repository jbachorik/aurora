package mediacenter.server;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * An internet radio station: where its sound comes from, and what the
 * station directory says of it.
 *
 * @param id       what tells it apart: the directory's id for it
 * @param name     its name
 * @param url      its stream, or a playlist naming the stream
 * @param homepage its own web page; may be empty
 * @param favicon  its picture's address; may be empty
 * @param country  where it is; may be empty
 * @param tags     what it plays, as the directory has it, commas between; may be empty
 * @param codec    the stream's format, as MP3 or AAC; may be empty
 * @param bitrate  the stream's kilobits a second; 0 where not known
 */
record RadioStation(String id, String name, String url, String homepage, String favicon, String country,
        String tags, String codec, int bitrate) {

    RadioStation {
        homepage = homepage == null ? "" : homepage;
        favicon = favicon == null ? "" : favicon;
        country = country == null ? "" : country;
        tags = tags == null ? "" : tags;
        codec = codec == null ? "" : codec;
    }

    /** As it is kept: every field. */
    JsonObject toJson() {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("id", new JsonString(id));
        members.put("name", new JsonString(name));
        members.put("url", new JsonString(url));
        members.put("homepage", new JsonString(homepage));
        members.put("favicon", new JsonString(favicon));
        members.put("country", new JsonString(country));
        members.put("tags", new JsonString(tags));
        members.put("codec", new JsonString(codec));
        members.put("bitrate", new JsonNumber(bitrate));
        return new JsonObject(members);
    }

    /** As it was kept; none without an id, a name and a stream. */
    static Optional<RadioStation> fromJson(JsonObject object) {
        Optional<String> id = object.nonBlankString("id");
        Optional<String> name = object.nonBlankString("name");
        Optional<String> url = object.nonBlankString("url");
        if (id.isEmpty() || name.isEmpty() || url.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new RadioStation(id.get(), name.get(), url.get(), object.string("homepage").orElse(""),
                object.string("favicon").orElse(""), object.string("country").orElse(""),
                object.string("tags").orElse(""), object.string("codec").orElse(""),
                object.longValue("bitrate").orElse(0L).intValue()));
    }
}
