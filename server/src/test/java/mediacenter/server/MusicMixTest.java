package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class MusicMixTest {

    private static MusicMix.Track track(String path) {
        return new MusicMix.Track(path, Path.of(path));
    }

    @Test
    @DisplayName("each track starts where the one before ends, minus the head of it already faded in")
    void plan() {
        MusicMix.Track a = track("A/x/1.mp3");
        MusicMix.Track b = track("B/y/1.mp3");
        MusicMix.Track c = track("C/z/1.mp3");
        Map<MusicMix.Track, Double> lengths = Map.of(a, 200.0, b, 180.0, c, 240.0);
        // a and b go together, b a little slower: nudged and faded long; b and c clash: faded short.
        Map<MusicMix.Track, Double> tempos = Map.of(a, 124.0, b, 120.0, c, 140.0);
        List<MusicMix.Part> parts = MusicMix.plan(List.of(a, b, c), lengths::get,
                track -> Optional.ofNullable(tempos.get(track)));
        assertEquals(MusicMix.LONG_FADE, parts.get(0).fade());
        assertEquals(124.0 / 120, parts.get(0).speed(), 1e-9);
        assertEquals(0, parts.get(0).start());
        assertEquals(200, parts.get(1).start(), 1e-9);
        assertEquals(MusicMix.LONG_FADE * 124 / 120, parts.get(1).offset(), 1e-9);
        assertEquals(MusicMix.SHORT_FADE, parts.get(1).fade());
        assertEquals(1, parts.get(1).speed());
        assertEquals(200 + 180 - MusicMix.LONG_FADE * 124 / 120, parts.get(2).start(), 1e-9);
        assertEquals(0, parts.get(2).fade());
    }

    @Test
    @DisplayName("the order leans to near tempos, and where tempos clash, to like moods")
    void order() {
        MusicMix.Track metal = track("Metal/a/1.mp3");
        MusicMix.Track metal2 = track("Metal2/b/1.mp3");
        MusicMix.Track chill = track("Chill/c/1.mp3");
        SmartSoundtrack.Mood loud = new SmartSoundtrack.Mood(List.of("energetic", "dark"), 5);
        SmartSoundtrack.Mood calm = new SmartSoundtrack.Mood(List.of("calm", "dreamy"), 1);
        Map<MusicMix.Track, SmartSoundtrack.Mood> moods = Map.of(metal, loud, metal2, loud, chill, calm);
        // The chill track shares metal's tempo; the other metal clashes with it, yet is liked better.
        Map<MusicMix.Track, Double> tempos = Map.of(metal, 100.0, metal2, 150.0 * 1.2, chill, 100.0);
        int metalNext = 0;
        for (int seed = 0; seed < 40; seed++) {
            List<MusicMix.Track> order = MusicMix.order(List.of(metal, metal2, chill),
                    track -> Optional.of(tempos.get(track)), track -> Optional.of(moods.get(track)), new Random(seed));
            int at = order.indexOf(metal);
            if (at < 2 && order.get(at + 1).equals(metal2)) {
                metalNext++;
            }
        }
        assertTrue(metalNext > 0);
        assertEquals(0.0, MusicMix.unlike(Optional.of(loud), Optional.of(loud)), 1e-9);
        assertEquals(1.0, MusicMix.unlike(Optional.of(loud), Optional.of(calm)), 1e-9);
    }

    @Test
    @DisplayName("a track is made as MPEG-TS from where it starts, its end faded into the next, its times going on")
    void command() {
        MusicMix.Part part = new MusicMix.Part(track("A/x/1.mp3"), 200, 8.5, 180, 171.5, 8, 1.03, Optional.of(120.0));
        String command = String.join(" ", MusicMix.command(Path.of("ffmpeg"), part, Optional.of(Path.of("B/1.mp3")),
                Path.of("p1.ts")));
        assertTrue(command.contains("-ss 8.500 -i A"));
        assertTrue(command.contains("-t 8.240 -i B"));
        assertTrue(command.contains("atempo=1.0300"));
        assertTrue(command.contains("acrossfade=d=8.000"));
        assertTrue(command.contains("-output_ts_offset 200.000 -f mpegts p1.ts"));
    }
}
