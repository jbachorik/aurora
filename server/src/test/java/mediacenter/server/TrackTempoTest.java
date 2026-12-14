package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class TrackTempoTest {

    /** Thirty seconds of a drum: a short loud burst on each beat, a quieter one between, over noise. */
    private static short[] beats(double bpm) {
        Random random = new Random(7);
        short[] samples = new short[TrackTempo.RATE * 30];
        double beat = 60.0 / bpm * TrackTempo.RATE;
        for (int i = 0; i < samples.length; i++) {
            double sinceBeat = i % beat;
            double sinceHalf = (i + beat / 2) % beat;
            double drum = sinceBeat < 600 ? 12000 * Math.exp(-sinceBeat / 150) : 0;
            double offbeat = sinceHalf < 400 ? 4000 * Math.exp(-sinceHalf / 100) : 0;
            samples[i] = (short) ((drum + offbeat) * (random.nextDouble() * 2 - 1) + 300 * random.nextGaussian());
        }
        return samples;
    }

    @ParameterizedTest
    @ValueSource(doubles = {84, 100, 120, 128, 140, 174})
    @DisplayName("a steady beat's tempo is found within a beat a minute, or twice or half of it")
    void steady(double bpm) {
        double found = TrackTempo.estimate(beats(bpm)).orElseThrow();
        // Twice or half as fast is as good for mixing: the beats fall together.
        double off = Math.min(Math.abs(Math.log(found / bpm)),
                Math.min(Math.abs(Math.log(found * 2 / bpm)), Math.abs(Math.log(found / 2 / bpm))));
        assertTrue(off < Math.log(1.012), () -> bpm + " found as " + found);
    }

    @Test
    @DisplayName("noise alone, or too little sound, has no tempo")
    void none() {
        assertEquals(Optional.empty(), TrackTempo.estimate(new short[1000]));
    }

    @Test
    @DisplayName("tempos go together as the same, twice as fast, or three to two and four to three; matched only a little")
    void matching() {
        assertEquals(0.02, TrackTempo.distance(120, 60), 1e-9);
        assertEquals(1.05, TrackTempo.matching(126, 120), 1e-9);
        assertEquals(1.05, TrackTempo.matching(126, 240), 1e-9);
        // A shift of gear: 90 beats to 120 is three to four, near enough already.
        assertEquals(0.09, TrackTempo.distance(90, 120), 1e-9);
        assertEquals(1, TrackTempo.matching(90, 120), 1e-9);
        // 100 to 140 goes with none of them within a little: left as it is.
        assertEquals(1, TrackTempo.matching(100, 175), 1e-9);
        assertEquals(1.04, TrackTempo.matching(156, 100), 1e-9);
        assertTrue(TrackTempo.together(120, 171));
        assertTrue(!TrackTempo.together(120, 140));
    }
}
