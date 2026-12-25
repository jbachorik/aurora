package mediacenter.media;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * An MP4 from a point in it to its end, as an MP4 of its own: a new index,
 * then the original's bytes from there on, untouched.
 *
 * <p>For a player that cannot jump. A television's may only ever read a file
 * from its beginning: told to go elsewhere it moves its clock and shows the
 * beginning all the same. Given a file that begins where it should, it has
 * nothing to get wrong. Nothing is encoded or written: the new index is a few
 * megabytes at most, worked out from the original's.
 *
 * <p>Pictures can only start at a keyframe, so the cut is at one, and says
 * which moment that is. The first picture and sound tracks are kept. A file
 * this cannot be done for (in fragments, or edited into pieces) has no cut.
 *
 * @param start  where in the original it begins, in seconds
 * @param head   what goes before the original's bytes
 * @param from   where in the original its bytes begin
 * @param length how many of them there are
 */
public record Mp4Cut(double start, byte[] head, long from, long length) {

    private static final int MAX_INDEX_BYTES = 64 * 1024 * 1024;
    private static final int WALK_LIMIT = 512;
    private static final int CONTAINER_HEADER = 8;
    /** Moments this close are the same one: a start given back as it was told, rounded. */
    private static final double SAME_MOMENT = 0.002;
    /** A jump forward lands at least this far on. */
    private static final double FORWARD = 0.5;

    /** The size of the whole cut file. */
    public long size() {
        return head.length + length;
    }

    /**
     * The file from the last keyframe at or before a moment.
     *
     * @param after where a jump forward sets out from: it lands past this,
     *              at the next keyframe if need be, rather than going back
     * @return empty when the file cannot be cut
     */
    public static Optional<Mp4Cut> at(FileChannel channel, double seconds, OptionalDouble after) throws IOException {
        try {
            return cut(channel, seconds, after);
        } catch (RuntimeException e) {
            // An index that contradicts itself, or ends too soon.
            return Optional.empty();
        }
    }

    private static Optional<Mp4Cut> cut(FileChannel channel, double seconds, OptionalDouble after) throws IOException {
        byte[] type = null;
        ByteBuffer index = null;
        long size = channel.size();
        long position = 0;
        for (int i = 0; i < WALK_LIMIT && position + 8 <= size && index == null; i++) {
            ByteBuffer header = read(channel, position, (int) Math.min(16, size - position));
            long length = Integer.toUnsignedLong(header.getInt(0));
            String name = name(header, 4);
            int headerLength = CONTAINER_HEADER;
            if (length == 1) {
                length = header.getLong(8);
                headerLength = 16;
            } else if (length == 0) {
                length = size - position;
            }
            if (length < headerLength || position + length > size) {
                return Optional.empty();
            }
            if (name.equals("ftyp") && length < 4096) {
                type = read(channel, position, (int) length).array();
            } else if (name.equals("moov")) {
                if (length > MAX_INDEX_BYTES) {
                    return Optional.empty();
                }
                index = read(channel, position + headerLength, (int) length - headerLength);
            }
            position += length;
        }
        if (type == null || index == null || find(index, "mvex").isPresent()) {
            return Optional.empty();
        }
        ByteBuffer movie = find(index, "mvhd").orElseThrow();
        long movieScale = Integer.toUnsignedLong(movie.getInt(movie.get(0) == 1 ? 20 : 12));

        Track video = null;
        Track audio = null;
        for (ByteBuffer box : all(index, "trak")) {
            String kind = name(find(box, "mdia", "hdlr").orElseThrow(), 8);
            if (kind.equals("vide") && video == null) {
                video = new Track(box, movieScale);
            } else if (kind.equals("soun") && audio == null) {
                audio = new Track(box, movieScale);
            }
        }
        if (video == null || video.sizes.length == 0) {
            return Optional.empty();
        }

        int first = video.keyframe(seconds, after);
        double start = video.shownAt(first);
        List<Part> parts = new ArrayList<>();
        parts.add(new Part(video, first, start));
        if (audio != null && audio.sizes.length > 0) {
            int heard = audio.playingAt(start);
            if (audio.shownAt(heard) + audio.lasts(heard) > start) {
                parts.add(new Part(audio, heard, start));
            }
        }
        long from = Long.MAX_VALUE;
        long to = 0;
        for (Part part : parts) {
            for (int sample = part.first; sample < part.track.sizes.length; sample++) {
                from = Math.min(from, part.track.offsets[sample]);
                to = Math.max(to, part.track.offsets[sample] + part.track.sizes[sample]);
            }
        }
        if (to > size) {
            return Optional.empty();
        }
        long length = to - from;
        // The offsets depend on the index's length, which does not depend on them.
        boolean wide = to > 0xF000_0000L;
        int indexLength = index(movie, parts, movieScale, 0, wide).length;
        long before = type.length + indexLength + 16L;
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        head.write(type);
        head.write(index(movie, parts, movieScale, before - from, wide));
        DataOutputStream out = new DataOutputStream(head);
        out.writeInt(1);
        out.writeBytes("mdat");
        out.writeLong(length + 16);
        return Optional.of(new Mp4Cut(Math.max(0, start), head.toByteArray(), from, length));
    }

    /** A track, from one of its samples on, in a file that begins at a moment of the original. */
    private record Part(Track track, int first, double start) {

        double seconds() {
            int last = track.sizes.length - 1;
            return Math.max(0, track.shownAt(last) + track.lasts(last) - start);
        }
    }

    /** One track's index, laid out sample by sample. */
    private static final class Track {
        final ByteBuffer header;
        final ByteBuffer mediaHeader;
        final ByteBuffer handler;
        final ByteBuffer information;
        final ByteBuffer descriptions;
        final long scale;
        final int[] sizes;
        final long[] offsets;
        final int[] description;
        /** The first sample of each chunk, by which the samples are grouped again. */
        final boolean[] opensChunk;
        final long[] decoded;
        final int[] lasting;
        final int[] shift;
        final boolean shifted;
        final boolean[] key;
        /** Seconds from a sample's own time to when it is shown: what the edit list says. */
        final double moved;

        Track(ByteBuffer box, long movieScale) {
            header = find(box, "tkhd").orElseThrow();
            mediaHeader = find(box, "mdia", "mdhd").orElseThrow();
            handler = find(box, "mdia", "hdlr").orElseThrow();
            information = find(box, "mdia", "minf").orElseThrow();
            scale = Integer.toUnsignedLong(mediaHeader.getInt(mediaHeader.get(0) == 1 ? 20 : 12));
            ByteBuffer table = find(information, "stbl").orElseThrow();
            descriptions = find(table, "stsd").orElseThrow();

            ByteBuffer stsz = find(table, "stsz").orElseThrow();
            int count = stsz.getInt(8);
            sizes = new int[count];
            for (int i = 0; i < count; i++) {
                sizes[i] = stsz.getInt(4) != 0 ? stsz.getInt(4) : stsz.getInt(12 + 4 * i);
            }

            offsets = new long[count];
            description = new int[count];
            opensChunk = new boolean[count];
            Optional<ByteBuffer> narrow = find(table, "stco");
            ByteBuffer chunks = narrow.or(() -> find(table, "co64")).orElseThrow();
            ByteBuffer stsc = find(table, "stsc").orElseThrow();
            int run = -1;
            int sample = 0;
            for (int chunk = 0; chunk < chunks.getInt(4); chunk++) {
                while (run + 1 < stsc.getInt(4) && stsc.getInt(8 + 12 * (run + 1)) <= chunk + 1) {
                    run++;
                }
                long offset = narrow.isPresent() ? Integer.toUnsignedLong(chunks.getInt(8 + 4 * chunk))
                        : chunks.getLong(8 + 8 * chunk);
                for (int i = 0; i < stsc.getInt(12 + 12 * run) && sample < count; i++) {
                    opensChunk[sample] = i == 0;
                    offsets[sample] = offset;
                    description[sample] = stsc.getInt(16 + 12 * run);
                    offset += sizes[sample++];
                }
            }
            if (sample != count) {
                throw new IllegalStateException("Fewer samples in the chunks than there are");
            }

            decoded = new long[count];
            lasting = runs(find(table, "stts").orElseThrow(), count);
            for (int i = 1; i < count; i++) {
                decoded[i] = decoded[i - 1] + lasting[i - 1];
            }
            Optional<ByteBuffer> ctts = find(table, "ctts");
            shifted = ctts.isPresent();
            shift = shifted ? runs(ctts.get(), count) : new int[count];
            key = new boolean[count];
            Optional<ByteBuffer> stss = find(table, "stss");
            if (stss.isEmpty()) {
                Arrays.fill(key, true);
            } else {
                for (int i = 0; i < stss.get().getInt(4); i++) {
                    key[stss.get().getInt(8 + 4 * i) - 1] = true;
                }
            }
            moved = find(box, "edts", "elst").map(list -> moved(list, movieScale)).orElse(0.0);
        }

        /** Nothing played before it begins, and where in the track that is; more pieces than one are not followed. */
        private double moved(ByteBuffer list, long movieScale) {
            boolean wide = list.get(0) == 1;
            double waits = 0;
            Double skips = null;
            for (int i = 0; i < list.getInt(4); i++) {
                int entry = 8 + i * (wide ? 20 : 12);
                long lasts = wide ? list.getLong(entry) : Integer.toUnsignedLong(list.getInt(entry));
                long begins = wide ? list.getLong(entry + 8) : list.getInt(entry + 4);
                if (skips != null) {
                    throw new IllegalStateException("Edited into pieces");
                }
                if (begins < 0) {
                    waits += (double) lasts / movieScale;
                } else {
                    skips = (double) begins / scale;
                }
            }
            return waits - (skips == null ? 0 : skips);
        }

        private static int[] runs(ByteBuffer box, int count) {
            int[] values = new int[count];
            int sample = 0;
            for (int i = 0; i < box.getInt(4); i++) {
                for (int j = 0; j < box.getInt(8 + 8 * i) && sample < count; j++) {
                    values[sample++] = box.getInt(12 + 8 * i);
                }
            }
            return values;
        }

        double shownAt(int sample) {
            return (double) (decoded[sample] + shift[sample]) / scale + moved;
        }

        double lasts(int sample) {
            return (double) lasting[sample] / scale;
        }

        int keyframe(double seconds, OptionalDouble after) {
            int found = -1;
            for (int i = 0; i < sizes.length; i++) {
                if (!key[i]) {
                    continue;
                }
                boolean inTime = shownAt(i) <= seconds + SAME_MOMENT;
                boolean tooEarly = found < 0
                        || after.isPresent() && shownAt(found) < after.getAsDouble() + FORWARD;
                if (!inTime && !tooEarly) {
                    break;
                }
                found = i;
            }
            if (found < 0) {
                throw new IllegalStateException("No keyframe");
            }
            return found;
        }

        /** The last sample that begins by a moment, or the first. */
        int playingAt(double seconds) {
            int found = 0;
            for (int i = 0; i < sizes.length && shownAt(i) <= seconds; i++) {
                found = i;
            }
            return found;
        }
    }

    // -- writing the new index -----------------------------------------------------

    @FunctionalInterface
    private interface Content {
        void write(DataOutputStream out) throws IOException;
    }

    private static void box(DataOutputStream out, String name, Content content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        content.write(new DataOutputStream(bytes));
        out.writeInt(bytes.size() + CONTAINER_HEADER);
        out.writeBytes(name);
        bytes.writeTo(out);
    }

    private static void copy(DataOutputStream out, String name, ByteBuffer content) throws IOException {
        box(out, name, to -> to.write(bytes(content)));
    }

    private static byte[] index(ByteBuffer movie, List<Part> parts, long movieScale, long moved, boolean wide)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        long lasts = Math.round(parts.stream().mapToDouble(Part::seconds).max().orElse(0) * movieScale);
        box(new DataOutputStream(bytes), "moov", out -> {
            copy(out, "mvhd", lasting(movie, 16, 24, lasts));
            for (Part part : parts) {
                track(out, part, movieScale, moved, wide);
            }
        });
        return bytes.toByteArray();
    }

    /** A header box with another length in it, at its place in the short and in the long form. */
    private static ByteBuffer lasting(ByteBuffer header, int narrowAt, int wideAt, long length) {
        ByteBuffer changed = ByteBuffer.wrap(bytes(header));
        if (changed.get(0) == 1) {
            changed.putLong(wideAt, length);
        } else {
            changed.putInt(narrowAt, (int) length);
        }
        return changed;
    }

    private static void track(DataOutputStream out, Part part, long movieScale, long moved, boolean wide)
            throws IOException {
        Track track = part.track;
        int first = part.first;
        int count = track.sizes.length - first;
        long lasts = Math.round(part.seconds() * movieScale);
        double early = part.start - track.shownAt(first);
        box(out, "trak", trak -> {
            copy(trak, "tkhd", lasting(track.header, 20, 28, lasts));
            box(trak, "edts", edts -> box(edts, "elst", elst -> {
                boolean waits = early < 0;
                elst.writeInt(0);
                elst.writeInt(waits ? 2 : 1);
                if (waits) {
                    elst.writeInt((int) Math.round(-early * movieScale));
                    elst.writeInt(-1);
                    elst.writeInt(0x10000);
                }
                elst.writeInt((int) lasts);
                elst.writeInt((int) Math.max(0, track.shift[first] + Math.round(Math.max(0, early) * track.scale)));
                elst.writeInt(0x10000);
            }));
            box(trak, "mdia", mdia -> {
                long own = track.decoded[track.sizes.length - 1] + track.lasting[track.sizes.length - 1]
                        - track.decoded[first];
                copy(mdia, "mdhd", lasting(track.mediaHeader, 16, 24, own));
                copy(mdia, "hdlr", track.handler);
                box(mdia, "minf", minf -> {
                    for (String name : List.of("vmhd", "smhd", "dinf")) {
                        Optional<ByteBuffer> kept = find(track.information, name);
                        if (kept.isPresent()) {
                            copy(minf, name, kept.get());
                        }
                    }
                    box(minf, "stbl", stbl -> samples(stbl, track, first, count, moved, wide));
                });
            });
        });
    }

    private static void samples(DataOutputStream out, Track track, int first, int count, long moved, boolean wide)
            throws IOException {
        copy(out, "stsd", track.descriptions);
        box(out, "stts", to -> writeRuns(to, 0, track.lasting, first));
        if (track.shifted) {
            boolean negative = Arrays.stream(track.shift).anyMatch(value -> value < 0);
            box(out, "ctts", to -> writeRuns(to, negative ? 0x0100_0000 : 0, track.shift, first));
        }
        List<Integer> keys = new ArrayList<>();
        List<Integer> chunks = new ArrayList<>();
        for (int i = first; i < track.sizes.length; i++) {
            if (track.key[i]) {
                keys.add(i - first + 1);
            }
            if (i == first || track.opensChunk[i]) {
                chunks.add(i);
            }
        }
        if (keys.size() < count) {
            box(out, "stss", to -> {
                to.writeInt(0);
                to.writeInt(keys.size());
                for (int key : keys) {
                    to.writeInt(key);
                }
            });
        }
        List<int[]> runs = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            int next = i + 1 < chunks.size() ? chunks.get(i + 1) : track.sizes.length;
            int[] run = {i + 1, next - chunks.get(i), track.description[chunks.get(i)]};
            if (runs.isEmpty() || runs.getLast()[1] != run[1] || runs.getLast()[2] != run[2]) {
                runs.add(run);
            }
        }
        box(out, "stsc", to -> {
            to.writeInt(0);
            to.writeInt(runs.size());
            for (int[] run : runs) {
                for (int value : run) {
                    to.writeInt(value);
                }
            }
        });
        box(out, "stsz", to -> {
            to.writeInt(0);
            to.writeInt(0);
            to.writeInt(count);
            for (int i = first; i < track.sizes.length; i++) {
                to.writeInt(track.sizes[i]);
            }
        });
        box(out, wide ? "co64" : "stco", to -> {
            to.writeInt(0);
            to.writeInt(chunks.size());
            for (int chunk : chunks) {
                if (wide) {
                    to.writeLong(track.offsets[chunk] + moved);
                } else {
                    to.writeInt((int) (track.offsets[chunk] + moved));
                }
            }
        });
    }

    private static void writeRuns(DataOutputStream out, int version, int[] values, int first) throws IOException {
        List<int[]> runs = new ArrayList<>();
        for (int i = first; i < values.length; i++) {
            if (!runs.isEmpty() && runs.getLast()[1] == values[i]) {
                runs.getLast()[0]++;
            } else {
                runs.add(new int[] {1, values[i]});
            }
        }
        out.writeInt(version);
        out.writeInt(runs.size());
        for (int[] run : runs) {
            out.writeInt(run[0]);
            out.writeInt(run[1]);
        }
    }

    // -- reading the original's ----------------------------------------------------

    private static ByteBuffer read(FileChannel channel, long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, position + buffer.position());
            if (read < 0) {
                throw new IOException("The file ends inside its index");
            }
        }
        return buffer.flip();
    }

    private static byte[] bytes(ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.limit()];
        buffer.get(0, bytes);
        return bytes;
    }

    private static String name(ByteBuffer buffer, int at) {
        byte[] name = new byte[4];
        buffer.get(at, name);
        return new String(name, StandardCharsets.ISO_8859_1);
    }

    private static Optional<ByteBuffer> find(ByteBuffer box, String... path) {
        Optional<ByteBuffer> found = Optional.of(box);
        for (String name : path) {
            found = found.flatMap(inside -> all(inside, name).stream().findFirst());
        }
        return found;
    }

    /** The contents of the boxes of a name right inside another. */
    private static List<ByteBuffer> all(ByteBuffer box, String name) {
        List<ByteBuffer> found = new ArrayList<>();
        int position = 0;
        while (position + CONTAINER_HEADER <= box.limit()) {
            int length = box.getInt(position);
            if (length < CONTAINER_HEADER || length > box.limit() - position) {
                break;
            }
            if (name(box, position + 4).equals(name)) {
                found.add(box.slice(position + CONTAINER_HEADER, length - CONTAINER_HEADER));
            }
            position += length;
        }
        return found;
    }
}
