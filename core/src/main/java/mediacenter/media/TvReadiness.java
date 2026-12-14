package mediacenter.media;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Whether a television can play a file as it is, with nothing converting it on
 * the way.
 *
 * <p>The answer is yes for exactly one shape: an MP4 whose index sits in front
 * of the media ("faststart", so playback starts before the whole file has
 * arrived), holding H.264 or HEVC video and AAC audio. That is what every
 * television browser decodes natively. Everything else — another container, an
 * index at the tail, a codec the set would have to be lucky to know — is "not
 * converted yet".
 *
 * <p>Read from the file's own header, the same way {@link MediaDurations}
 * reads a duration: the index of an MP4 that qualifies is by definition at the
 * front, and only its headers and three small boxes are read, so the verdict
 * costs a few short reads and no external tool.
 */
public final class TvReadiness {

    private static final Logger LOG = Logger.getLogger(TvReadiness.class.getName());

    /** Containers a television is handed directly; the rest are never opened. */
    private static final Set<String> MP4_EXTENSIONS = Set.of("mp4", "m4v");

    /** Sample-entry codes for H.264 and HEVC, in both parameter-set flavours. */
    private static final Set<String> VIDEO_CODECS = Set.of("avc1", "avc3", "hvc1", "hev1");

    /** MPEG-4 audio, answered as {@code mp4a} only when it is AAC. */
    private static final Set<String> AUDIO_CODECS = Set.of("mp4a");

    /** The MPEG-4 object types that are AAC: MPEG-4 audio, and MPEG-2 AAC in its three profiles. */
    private static final Set<Integer> AAC_OBJECT_TYPES = Set.of(0x40, 0x66, 0x67, 0x68);

    private static final int ES_DESCRIPTOR_TAG = 0x03;
    private static final int DECODER_CONFIG_TAG = 0x04;

    /** The sample descriptions read; a real one is a few hundred bytes. */
    private static final int MAX_SAMPLE_DESCRIPTION_BYTES = 64 * 1024;

    /**
     * An index claiming more than this is taken as damaged. A feature film's is
     * a megabyte or two; only a few hundred bytes of it are ever read.
     */
    private static final long MAX_INDEX_BYTES = 64L * 1024 * 1024;

    private static final int WALK_LIMIT = 512;

    private static final int FTYP = fourcc("ftyp");
    private static final int MOOV = fourcc("moov");
    private static final int MDAT = fourcc("mdat");
    private static final int MVHD = fourcc("mvhd");
    private static final int TRAK = fourcc("trak");
    private static final int MDIA = fourcc("mdia");
    private static final int HDLR = fourcc("hdlr");
    private static final int MINF = fourcc("minf");
    private static final int STBL = fourcc("stbl");
    private static final int STSD = fourcc("stsd");
    private static final int VIDE = fourcc("vide");
    private static final int SOUN = fourcc("soun");
    private static final int ESDS = fourcc("esds");

    /**
     * @param ready    whether the file can be played as it is
     * @param reason   why not, in a few words fit for a log or a tooltip;
     *                 empty when ready
     * @param duration the running time, when the header carries one
     */
    public record Verdict(boolean ready, String reason, Optional<Duration> duration) {

        static Verdict ready(Optional<Duration> duration) {
            return new Verdict(true, "", duration);
        }

        static Verdict notReady(String reason, Optional<Duration> duration) {
            return new Verdict(false, reason, duration);
        }
    }

    private TvReadiness() {
    }

    /** Whether the name alone already rules a file out, without opening it. */
    public static boolean isCandidate(String fileName) {
        return MP4_EXTENSIONS.contains(VideoFiles.extensionOf(fileName));
    }

    /**
     * Never throws: a file that cannot be read is simply not ready.
     *
     * <p>Blocking, and on a share as slow as the share is — call it where a
     * stalled read holds up nobody.
     */
    public static Verdict inspect(Path file) {
        String name = file.getFileName() == null ? "" : file.getFileName().toString();
        if (!isCandidate(name)) {
            String extension = VideoFiles.extensionOf(name);
            return Verdict.notReady(
                    extension.isEmpty() ? "not an MP4" : extension.toUpperCase(Locale.ROOT) + " container",
                    MediaDurations.read(file).duration());
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return inspectMp4(new Blocks(channel));
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.FINE, "Could not read the header of " + file, e);
            return Verdict.notReady("unreadable", Optional.empty());
        }
    }

    private static Verdict inspectMp4(Blocks channel) throws IOException {
        long fileSize = channel.size();
        boolean sawMediaData = false;
        List<Node> top = children(channel, new Span(0, fileSize));
        for (int i = 0; i < top.size(); i++) {
            Node node = top.get(i);
            if (i == 0 && node.type() != FTYP) {
                return Verdict.notReady("not an MP4", Optional.empty());
            }
            if (node.type() == MOOV) {
                if (node.span().length() > MAX_INDEX_BYTES) {
                    return Verdict.notReady("damaged index", Optional.empty());
                }
                return judge(channel, node.span(), sawMediaData);
            }
            if (node.type() == MDAT) {
                sawMediaData = true;
            }
        }
        // A box that claims to run past the end of the file stops the walk;
        // when that box was the index, the index is damaged.
        return top.isEmpty() || top.getFirst().type() != FTYP
                ? Verdict.notReady(top.isEmpty() ? "no index" : "not an MP4", Optional.empty())
                : Verdict.notReady(truncatedIndex(channel, top) ? "damaged index" : "no index", Optional.empty());
    }

    /**
     * Reads what the verdict needs out of the index — the movie header, and
     * each track's handler and first sample entry — without reading the
     * index itself. The sample tables that make up nearly all of a film's
     * index are walked past by their headers, so a share that delivers a few
     * megabytes a second answers in a handful of small reads.
     */
    private static Verdict judge(Blocks channel, Span index, boolean indexTrailsMedia) throws IOException {
        Optional<Duration> duration = Optional.empty();
        String video = null;
        String audio = null;
        for (Node box : children(channel, index)) {
            if (box.type() == MVHD) {
                duration = movieDuration(read(channel, box.span(), 32));
            } else if (box.type() == TRAK) {
                Track track = readTrack(channel, box.span());
                if (track.handler() == VIDE && video == null) {
                    video = track.codec();
                } else if (track.handler() == SOUN && audio == null) {
                    audio = track.codec();
                }
            }
        }
        if (indexTrailsMedia) {
            return Verdict.notReady("index at the end (not faststart)", duration);
        }
        if (video == null) {
            return Verdict.notReady("no video track", duration);
        }
        if (!VIDEO_CODECS.contains(video)) {
            return Verdict.notReady("video is " + video, duration);
        }
        // No audio at all is fine: a silent film plays. Audio the set cannot
        // decode is not, because the picture would run without it.
        if (audio != null && !AUDIO_CODECS.contains(audio)) {
            return Verdict.notReady("audio is " + audio, duration);
        }
        return Verdict.ready(duration);
    }

    // -- inside the index ------------------------------------------------------

    /** A stretch of the file: a box's payload, from {@code start} up to {@code end}. */
    private record Span(long start, long end) {

        long length() {
            return end - start;
        }
    }

    private record Node(int type, Span span) {
    }

    private record Track(int handler, String codec) {
    }

    /** The boxes directly inside a stretch of the file, read header by header; a malformed tail is dropped. */
    private static List<Node> children(Blocks channel, Span container) throws IOException {
        List<Node> boxes = new ArrayList<>();
        long position = container.start();
        while (position + 8 <= container.end() && boxes.size() < WALK_LIMIT) {
            ByteBuffer header = readAt(channel, position, (int) Math.min(16, container.end() - position));
            if (header.remaining() < 8) {
                break;
            }
            long size = Integer.toUnsignedLong(header.getInt(0));
            int type = header.getInt(4);
            long headerLength = 8;
            if (size == 1) {
                if (header.remaining() < 16) {
                    break;
                }
                size = header.getLong(8);
                headerLength = 16;
            } else if (size == 0) {
                size = container.end() - position;
            }
            if (size < headerLength || size > container.end() - position) {
                break;
            }
            boxes.add(new Node(type, new Span(position + headerLength, position + size)));
            position += size;
        }
        return boxes;
    }

    /** Whether the walk stopped at an index whose box claims more than the file holds. */
    private static boolean truncatedIndex(Blocks channel, List<Node> top) throws IOException {
        Span last = top.getLast().span();
        ByteBuffer header = readAt(channel, last.end(), 8);
        return header.remaining() == 8 && header.getInt(4) == MOOV;
    }

    /** The first box of a type inside a stretch; the walk stops there rather than listing the rest. */
    private static Optional<Node> child(Blocks channel, Span container, int type) throws IOException {
        long position = container.start();
        for (int walked = 0; walked < WALK_LIMIT && position + 8 <= container.end(); walked++) {
            ByteBuffer header = readAt(channel, position, (int) Math.min(16, container.end() - position));
            if (header.remaining() < 8) {
                break;
            }
            long size = Integer.toUnsignedLong(header.getInt(0));
            long headerLength = 8;
            if (size == 1) {
                if (header.remaining() < 16) {
                    break;
                }
                size = header.getLong(8);
                headerLength = 16;
            } else if (size == 0) {
                size = container.end() - position;
            }
            if (size < headerLength || size > container.end() - position) {
                break;
            }
            if (header.getInt(4) == type) {
                return Optional.of(new Node(type, new Span(position + headerLength, position + size)));
            }
            position += size;
        }
        return Optional.empty();
    }

    private static Track readTrack(Blocks channel, Span track) throws IOException {
        Optional<Node> media = child(channel, track, MDIA);
        if (media.isEmpty()) {
            return new Track(0, null);
        }
        Optional<Node> handlerBox = child(channel, media.get().span(), HDLR);
        // Version and flags, a reserved word, then the handler type.
        ByteBuffer handlerPayload = handlerBox.isPresent() ? read(channel, handlerBox.get().span(), 12) : null;
        int handler = handlerPayload != null && handlerPayload.remaining() >= 12 ? handlerPayload.getInt(8) : 0;
        Optional<Node> descriptions = child(channel, media.get().span(), MINF)
                .flatMap(information -> childQuietly(channel, information.span(), STBL))
                .flatMap(table -> childQuietly(channel, table.span(), STSD));
        String codec = descriptions.isPresent()
                ? sampleEntryCodec(read(channel, descriptions.get().span(), MAX_SAMPLE_DESCRIPTION_BYTES))
                : null;
        return new Track(handler, codec);
    }

    private static Optional<Node> childQuietly(Blocks channel, Span container, int type) {
        try {
            return child(channel, container, type);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * The four-character format of the first sample entry — and, for MPEG-4
     * audio, which MPEG-4 audio: {@code mp4a} covers MP3 as well as AAC, and
     * only the elementary-stream descriptor inside the entry tells them apart.
     * A plain {@code mp4a} is answered only for AAC, or when the descriptor is
     * missing or unreadable and AAC — by far the common case — is the best guess.
     */
    static String sampleEntryCodec(ByteBuffer descriptions) {
        // Version and flags, the entry count, then the first entry's size and format.
        if (descriptions.remaining() < 16) {
            return null;
        }
        String format = fourcc(descriptions.getInt(12));
        if (!format.equals("mp4a")) {
            return format;
        }
        int entryEnd = (int) Math.min(descriptions.remaining(), 8 + Integer.toUnsignedLong(descriptions.getInt(8)));
        int entryStart = 16;
        if (entryEnd < entryStart + 28) {
            return format;
        }
        // An audio sample entry: six reserved bytes, the data reference index,
        // then the QuickTime sound version, which decides how long it is.
        int soundVersion = descriptions.getShort(entryStart + 8) & 0xFFFF;
        int boxesStart = entryStart + 28 + (soundVersion == 1 ? 16 : soundVersion == 2 ? 36 : 0);
        int position = boxesStart;
        while (position + 8 <= entryEnd) {
            long size = Integer.toUnsignedLong(descriptions.getInt(position));
            if (size < 8 || position + size > entryEnd) {
                break;
            }
            if (descriptions.getInt(position + 4) == ESDS) {
                return audioObjectCodec(descriptions.duplicate()
                        .position(position + 12).limit((int) (position + size)).slice());
            }
            position += (int) size;
        }
        return format;
    }

    /** Reads the object type out of an ES descriptor; see ISO/IEC 14496-1, 7.2.6.5 and 7.2.6.6. */
    private static String audioObjectCodec(ByteBuffer descriptor) {
        try {
            if ((descriptor.get() & 0xFF) != ES_DESCRIPTOR_TAG) {
                return "mp4a";
            }
            descriptorLength(descriptor);
            descriptor.getShort(); // ES_ID
            int flags = descriptor.get() & 0xFF;
            if ((flags & 0x80) != 0) {
                descriptor.getShort(); // the stream this one depends on
            }
            if ((flags & 0x40) != 0) {
                descriptor.position(descriptor.position() + (descriptor.get() & 0xFF)); // a URL
            }
            if ((flags & 0x20) != 0) {
                descriptor.getShort(); // the OCR stream
            }
            if ((descriptor.get() & 0xFF) != DECODER_CONFIG_TAG) {
                return "mp4a";
            }
            descriptorLength(descriptor);
            int objectType = descriptor.get() & 0xFF;
            if (AAC_OBJECT_TYPES.contains(objectType)) {
                return "mp4a";
            }
            if (objectType == 0x69 || objectType == 0x6B) {
                return "mp3";
            }
            return String.format("mp4a object type 0x%02x", objectType);
        } catch (RuntimeException e) {
            return "mp4a";
        }
    }

    /** A descriptor's size: up to four bytes, seven bits each, the high bit meaning "more follows". */
    private static int descriptorLength(ByteBuffer descriptor) {
        int length = 0;
        for (int i = 0; i < 4; i++) {
            int next = descriptor.get() & 0xFF;
            length = length << 7 | next & 0x7F;
            if ((next & 0x80) == 0) {
                break;
            }
        }
        return length;
    }

    /** At most {@code limit} bytes from the start of a span. */
    private static ByteBuffer read(Blocks channel, Span span, int limit) throws IOException {
        return readAt(channel, span.start(), (int) Math.min(limit, span.length()));
    }

    private static Optional<Duration> movieDuration(ByteBuffer payload) {
        if (payload.remaining() < 20) {
            return Optional.empty();
        }
        int version = payload.get(0) & 0xFF;
        long timescale;
        long duration;
        if (version == 1) {
            if (payload.remaining() < 32) {
                return Optional.empty();
            }
            timescale = Integer.toUnsignedLong(payload.getInt(20));
            duration = payload.getLong(24);
        } else {
            timescale = Integer.toUnsignedLong(payload.getInt(12));
            duration = Integer.toUnsignedLong(payload.getInt(16));
            if (duration == 0xFFFFFFFFL) {
                return Optional.empty();
            }
        }
        if (timescale <= 0 || duration <= 0) {
            return Optional.empty();
        }
        return Optional.of(Duration.ofMillis((long) ((double) duration / timescale * 1000)));
    }

    private static ByteBuffer readAt(Blocks channel, long position, int length) throws IOException {
        return channel.read(position, length);
    }

    /**
     * The file read in blocks, each block fetched once. On a network share a
     * read costs a round trip whatever its size, and the boxes the verdict
     * needs lie close together — a track's handler and sample description sit
     * in its first few hundred bytes — so most headers come out of a block
     * already fetched.
     */
    private static final class Blocks {

        private static final int BLOCK_SIZE = 64 * 1024;

        private final FileChannel channel;
        private final long size;
        private final Map<Long, ByteBuffer> blocks = new HashMap<>();

        Blocks(FileChannel channel) throws IOException {
            this.channel = channel;
            this.size = channel.size();
        }

        long size() {
            return size;
        }

        /** Up to {@code length} bytes at {@code position}; fewer at the end of the file. */
        ByteBuffer read(long position, int length) throws IOException {
            int wanted = (int) Math.max(0, Math.min(length, size - position));
            ByteBuffer result = ByteBuffer.allocate(wanted);
            long at = position;
            while (result.hasRemaining()) {
                long index = at / BLOCK_SIZE;
                ByteBuffer block = block(index);
                int offset = (int) (at - index * BLOCK_SIZE);
                if (offset >= block.limit()) {
                    break;
                }
                int count = Math.min(result.remaining(), block.limit() - offset);
                result.put(block.duplicate().position(offset).limit(offset + count));
                at += count;
            }
            result.flip();
            return result;
        }

        private ByteBuffer block(long index) throws IOException {
            ByteBuffer cached = blocks.get(index);
            if (cached != null) {
                return cached;
            }
            long start = index * BLOCK_SIZE;
            ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(BLOCK_SIZE, size - start));
            long at = start;
            while (buffer.hasRemaining()) {
                int read = channel.read(buffer, at);
                if (read < 0) {
                    break;
                }
                at += read;
            }
            buffer.flip();
            blocks.put(index, buffer);
            return buffer;
        }
    }

    private static int fourcc(String code) {
        return ByteBuffer.wrap(code.getBytes(StandardCharsets.US_ASCII)).getInt();
    }

    private static String fourcc(int code) {
        byte[] bytes = ByteBuffer.allocate(4).putInt(code).array();
        return new String(bytes, StandardCharsets.US_ASCII).trim();
    }
}
