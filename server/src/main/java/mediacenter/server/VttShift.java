package mediacenter.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** WebVTT subtitles for a video sent from a moment on: their times counted from there, those over by then left out. */
final class VttShift {

    private static final String TIME = "((?:\\d+:)?\\d{2}:\\d{2}\\.\\d{3})";
    private static final Pattern TIMING = Pattern.compile("(?m)^[ \\t]*" + TIME + "[ \\t]+-->[ \\t]+" + TIME);

    private VttShift() {
    }

    static String from(String subtitles, double seconds) {
        long moved = Math.round(seconds * 1000);
        List<String> kept = new ArrayList<>();
        for (String block : subtitles.replace("\r\n", "\n").replace('\r', '\n').split("\n{2,}")) {
            Matcher timing = TIMING.matcher(block);
            if (!timing.find()) {
                kept.add(block);
                continue;
            }
            long begins = millis(timing.group(1)) - moved;
            long ends = millis(timing.group(2)) - moved;
            if (ends > 0) {
                kept.add(block.substring(0, timing.start()) + time(Math.max(0, begins)) + " --> " + time(ends)
                        + block.substring(timing.end()));
            }
        }
        return String.join("\n\n", kept) + "\n";
    }

    private static long millis(String time) {
        String[] parts = time.split("[:.]");
        long total = 0;
        for (int i = 0; i < parts.length - 1; i++) {
            total = total * 60 + Long.parseLong(parts[i]);
        }
        return total * 1000 + Long.parseLong(parts[parts.length - 1]);
    }

    private static String time(long millis) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", millis / 3_600_000, millis / 60_000 % 60,
                millis / 1000 % 60, millis % 1000);
    }
}
