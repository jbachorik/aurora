package mediacenter.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * Which of the music may play behind a slideshow: soft tracks, in the
 * background, never by an artist or in a genre the settings skip. How lively a
 * track is comes from its own label, else its album's; both are in memory, so
 * the whole soundtrack is sorted through without touching the share.
 */
final class SlideshowMusic {

    /** What is known of one track: how lively, 1 to 5, and its album's genres. */
    record Known(Optional<Integer> energy, List<String> genres) {
    }

    private SlideshowMusic() {
    }

    /**
     * The tracks that suit a slideshow, in their order. Tracks whose liveliness
     * is not known yet are left out while any labelled one suits; with none,
     * every track not skipped is played rather than none.
     *
     * @param tracks  paths in the soundtrack folder, with / between folders
     * @param known   what is known of each
     * @param most    the liveliest allowed
     * @param skipped artists (folder names) and genres (parts of a genre) never played
     */
    static List<String> suiting(List<String> tracks, Function<String, Known> known, int most, List<String> skipped) {
        List<String> suiting = new ArrayList<>();
        List<String> notSkipped = new ArrayList<>();
        for (String track : tracks) {
            Known about = known.apply(track);
            if (skips(track, about.genres(), skipped)) {
                continue;
            }
            notSkipped.add(track);
            if (about.energy().isPresent() && about.energy().get() <= most) {
                suiting.add(track);
            }
        }
        return suiting.isEmpty() ? notSkipped : List.copyOf(suiting);
    }

    /**
     * Whether a folder in the track's path is named as skipped ("Artist", or
     * "Artist - Album"), or a genre of its album contains a skipped name.
     */
    static boolean skips(String track, List<String> genres, List<String> skipped) {
        if (skipped.isEmpty()) {
            return false;
        }
        String[] parts = track.replace('\\', '/').split("/");
        for (String name : skipped) {
            String wanted = name.trim().toLowerCase(Locale.ROOT);
            if (wanted.isEmpty()) {
                continue;
            }
            for (int i = 0; i < parts.length - 1; i++) {
                String folder = parts[i].trim().toLowerCase(Locale.ROOT);
                if (folder.equals(wanted) || folder.startsWith(wanted + " - ")) {
                    return true;
                }
            }
            for (String genre : genres) {
                if (genre.toLowerCase(Locale.ROOT).contains(wanted)) {
                    return true;
                }
            }
        }
        return false;
    }
}
