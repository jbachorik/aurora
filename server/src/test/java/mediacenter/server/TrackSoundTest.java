package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import mediacenter.json.Json;

class TrackSoundTest {

    /** Thirty seconds of beats: clicks at the tempo, of the loudness given, over a hum. */
    private static short[] beats(double bpm, double loudness) {
        short[] samples = new short[TrackTempo.RATE * 30];
        int every = (int) (TrackTempo.RATE * 60 / bpm);
        for (int i = 0; i < samples.length; i++) {
            double hum = 0.05 * Math.sin(2 * Math.PI * 110 * i / TrackTempo.RATE);
            double click = i % every < 400 ? Math.sin(2 * Math.PI * 880 * i / TrackTempo.RATE) : 0;
            samples[i] = (short) (Short.MAX_VALUE * loudness * (hum + click) / 1.05);
        }
        return samples;
    }

    @Test
    @DisplayName("a louder track measures louder, and a busier one busier")
    void loudAndBusy() {
        TrackTempo.Sound quiet = TrackTempo.soundOf(beats(90, 0.1)).orElseThrow();
        TrackTempo.Sound loud = TrackTempo.soundOf(beats(90, 0.9)).orElseThrow();
        TrackTempo.Sound busy = TrackTempo.soundOf(beats(180, 0.5)).orElseThrow();
        TrackTempo.Sound still = TrackTempo.soundOf(beats(60, 0.5)).orElseThrow();
        assertTrue(loud.loudness() > quiet.loudness() + 15, loud + " " + quiet);
        assertTrue(busy.busy() > still.busy() * 2, busy + " " + still);
    }

    @Test
    @DisplayName("where a value falls among others, 0 to 1")
    void rank() {
        double[] sorted = {1, 2, 3, 4, 5};
        assertEquals(0.0, TrackTempo.rank(sorted, 1), 1e-9);
        assertEquals(0.5, TrackTempo.rank(sorted, 3), 1e-9);
        assertEquals(1.0, TrackTempo.rank(sorted, 5), 1e-9);
    }

    @Test
    @DisplayName("the model's labels for a batch: by number, moods only from the list, energy within 1 to 5")
    void trackLabels() throws Exception {
        List<String> batch = List.of("Metallica/Black/01 Enter Sandman.mp3", "Koop/Waltz/02 Waltz for Koop.mp3");
        Map<String, TrackMoods.Label> labels = TrackMoods.labels(Json.parseObject("""
                {"tracks": [{"n": 1, "moods": ["energetic", "dark", "grumpy"], "energy": 7},
                            {"n": 2, "moods": ["dreamy"], "energy": 2},
                            {"n": 3, "moods": ["calm"], "energy": 1}]}"""), batch);
        assertEquals(new TrackMoods.Label(List.of("energetic", "dark"), 5), labels.get(batch.get(0)));
        assertEquals(new TrackMoods.Label(List.of("dreamy"), 2), labels.get(batch.get(1)));
        assertEquals(2, labels.size());
        assertEquals("Metallica — Black — Enter Sandman", TrackMoods.described(batch.get(0)));
        String prompt = TrackMoods.prompt(batch);
        assertTrue(prompt.contains("2: Koop — Waltz — "), prompt);
    }
}
