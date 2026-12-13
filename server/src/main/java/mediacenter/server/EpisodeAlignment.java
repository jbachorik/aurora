package mediacenter.server;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.logging.Logger;

import mediacenter.scrape.TmdbClient;

/**
 * Lines a series' videos, in the order they stand on disk, up against the
 * episodes TMDB lists, in order.
 *
 * <p>The videos whose own names found their episode are the anchors, as many
 * of them as run in the same order on both sides. Between two anchors, the
 * videos left are given the episodes left, one by one, where there are as many
 * of each; where there are not, which is where TMDB cuts its seasons
 * differently, lacks episodes or merges two into one, the judge is asked.
 */
final class EpisodeAlignment {

    private static final Logger LOG = Logger.getLogger(EpisodeAlignment.class.getName());

    /**
     * An episode as TMDB lists it, or one part of a double episode TMDB lists
     * as one.
     *
     * @param runtime its length in minutes, 0 where not known
     * @param part    0 for a whole episode, 1 or 2 for a double's halves
     */
    record Slot(int season, int episode, String name, int runtime, int part) {

        Slot(int season, int episode, String name) {
            this(season, episode, name, 0, 0);
        }
    }

    /** How much longer than its season's usual an episode runs to be two. */
    static final double DOUBLE_LENGTH = 1.6;

    /**
     * A video on disk.
     *
     * @param path   where it is, relative to the series folder
     * @param name   its file name
     * @param anchor the place in the episode list its own name found, if any
     */
    record Video(String path, String name, OptionalInt anchor) {
    }

    /** Settles a stretch where videos and episodes do not pair off. */
    interface Judge {

        /**
         * Pairs videos with episodes, both in order: each video's index to
         * its episode's index, for the videos it can place. Empty when it
         * cannot be asked.
         */
        Optional<Map<Integer, Integer>> pair(List<Video> videos, List<Slot> slots);

        Judge NONE = (videos, slots) -> Optional.empty();
    }

    private EpisodeAlignment() {
    }

    /** The episode each video without one of its own stands for, by its path; anchors are left out. */
    static Map<String, Slot> align(List<Video> videos, List<Slot> slots, Judge judge) {
        boolean[] anchored = anchors(videos);
        Map<String, Slot> placed = new LinkedHashMap<>();
        int from = 0;
        int slotFrom = 0;
        for (int i = 0; i <= videos.size(); i++) {
            boolean end = i == videos.size();
            if (!end && !anchored[i]) {
                continue;
            }
            int slotTo = end ? slots.size() : videos.get(i).anchor().getAsInt();
            List<Video> gap = new ArrayList<>();
            for (int j = from; j < i; j++) {
                // A video whose own name found an episode out of order keeps
                // what it found and takes no part.
                if (videos.get(j).anchor().isEmpty()) {
                    gap.add(videos.get(j));
                }
            }
            fill(gap, slots.subList(slotFrom, Math.max(slotFrom, slotTo)), judge, placed);
            if (!end) {
                from = i + 1;
                slotFrom = slotTo + 1;
            }
        }
        return placed;
    }

    private static void fill(List<Video> gap, List<Slot> slots, Judge judge, Map<String, Slot> placed) {
        if (gap.isEmpty() || slots.isEmpty()) {
            return;
        }
        if (gap.size() == slots.size()) {
            for (int k = 0; k < gap.size(); k++) {
                placed.put(gap.get(k).path(), slots.get(k));
            }
            return;
        }
        // With no names to go by, as TMDB's "Episode 40", there is nothing to judge.
        if (slots.stream().allMatch(slot -> TmdbClient.isPlaceholder(slot.name()))) {
            return;
        }
        judge.pair(gap, slots).ifPresent(pairs -> {
            // Only pairs in order on both sides: a judge's slip places nothing wrongly out of turn.
            int lastSlot = -1;
            int kept = 0;
            for (int k = 0; k < gap.size(); k++) {
                Integer slot = pairs.get(k);
                if (slot != null && slot > lastSlot && slot < slots.size()) {
                    placed.put(gap.get(k).path(), slots.get(slot));
                    lastSlot = slot;
                    kept++;
                }
            }
            int placedHere = kept;
            LOG.info(() -> "The judge paired " + pairs.size() + " of " + gap.size() + " videos with "
                    + slots.size() + " episodes from " + gap.get(0).path() + "; " + placedHere + " kept in order");
        });
    }

    /**
     * TMDB's season for each of the disk's, where the disk numbers its seasons
     * differently but holds the same seasons: as many, in order, each with as
     * many episodes as TMDB's. Empty where they differ, or are numbered alike.
     *
     * @param diskSeasons each video's season on disk, in disk order
     * @param tmdbSizes   how many episodes each of TMDB's seasons has
     */
    static Optional<Map<Integer, Integer>> renumbered(List<Integer> diskSeasons, Map<Integer, Integer> tmdbSizes) {
        Map<Integer, Integer> diskSizes = new LinkedHashMap<>();
        int last = Integer.MIN_VALUE;
        for (int season : diskSeasons) {
            if (season != last && diskSizes.containsKey(season)) {
                return Optional.empty();
            }
            diskSizes.merge(season, 1, Integer::sum);
            last = season;
        }
        List<Map.Entry<Integer, Integer>> tmdb = tmdbSizes.entrySet().stream()
                .filter(season -> season.getKey() >= 1)
                .sorted(Map.Entry.comparingByKey()).toList();
        List<Map.Entry<Integer, Integer>> disk = List.copyOf(diskSizes.entrySet());
        if (disk.size() != tmdb.size() || disk.size() < 2) {
            return Optional.empty();
        }
        Map<Integer, Integer> seasons = new LinkedHashMap<>();
        boolean differs = false;
        int previous = Integer.MIN_VALUE;
        for (int i = 0; i < disk.size(); i++) {
            int diskSeason = disk.get(i).getKey();
            if (diskSeason <= previous || !disk.get(i).getValue().equals(tmdb.get(i).getValue())) {
                return Optional.empty();
            }
            previous = diskSeason;
            seasons.put(diskSeason, tmdb.get(i).getKey());
            differs |= diskSeason != tmdb.get(i).getKey();
        }
        return differs ? Optional.of(seasons) : Optional.empty();
    }

    /**
     * A season's episodes with each double split into its halves, where the
     * disk holds as many videos as that makes: TMDB lists a two-part episode
     * as one, twice as long, where the disk has two files. Empty where the
     * counts do not say so.
     */
    static Optional<List<Slot>> splitDoubles(List<Slot> season, int videos) {
        List<Integer> runtimes = season.stream().map(Slot::runtime).filter(runtime -> runtime > 0).sorted().toList();
        if (videos <= season.size() || runtimes.isEmpty()) {
            return Optional.empty();
        }
        // The lower quarter: doubles never make up most of a season, but may half of a short one.
        int usual = runtimes.get(runtimes.size() / 4);
        List<Slot> split = new ArrayList<>();
        for (Slot slot : season) {
            if (slot.runtime() >= usual * DOUBLE_LENGTH) {
                split.add(new Slot(slot.season(), slot.episode(), slot.name(), slot.runtime(), 1));
                split.add(new Slot(slot.season(), slot.episode(), slot.name(), slot.runtime(), 2));
            } else {
                split.add(slot);
            }
        }
        return split.size() == videos ? Optional.of(split) : Optional.empty();
    }

    /** Which videos anchor: the longest run whose found places rise in order. */
    static boolean[] anchors(List<Video> videos) {
        int n = videos.size();
        int[] tails = new int[n];
        int[] tailPlace = new int[n];
        int[] previous = new int[n];
        Arrays.fill(previous, -1);
        int length = 0;
        for (int i = 0; i < n; i++) {
            OptionalInt anchor = videos.get(i).anchor();
            if (anchor.isEmpty()) {
                continue;
            }
            int place = anchor.getAsInt();
            int low = 0;
            int high = length;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (tailPlace[middle] < place) {
                    low = middle + 1;
                } else {
                    high = middle;
                }
            }
            tails[low] = i;
            tailPlace[low] = place;
            previous[i] = low > 0 ? tails[low - 1] : -1;
            if (low == length) {
                length++;
            }
        }
        boolean[] anchored = new boolean[n];
        for (int i = length > 0 ? tails[length - 1] : -1; i >= 0; i = previous[i]) {
            anchored[i] = true;
        }
        return anchored;
    }
}
