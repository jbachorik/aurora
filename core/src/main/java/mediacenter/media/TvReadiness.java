package mediacenter.media;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
 * front, so the verdict costs one short read and no external tool.
 */
public final class TvReadiness {

    private static final Logger LOG = Logger.getLogger(TvReadiness.class.getName());

    /** Containers a television is handed directly; the rest are never opened. */
    private static final Set<String> MP4_EXTENSIONS = Set.of("mp4", "m4v");

    /** Sample-entry codes for H.264 and HEVC, in both parameter-set flavours. */
    private static final Set<String> VIDEO_CODECS = Set.of("avc1", "avc3", "hvc1", "hev1");

    /** MPEG-4 audio, which in a video file is AAC. */
    private static final Set<String> AUDIO_CODECS = Set.of("mp4a");

    /**
     * An index larger than this is not read. A feature film's is a megabyte or
     * two; something claiming a hundred is damaged, and not worth the memory.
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
            return inspectMp4(channel);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.FINE, "Could not read the header of " + file, e);
            return Verdict.notReady("unreadable", Optional.empty());
        }
    }

    private static Verdict inspectMp4(FileChannel channel) throws IOException {
        long fileSize = channel.size();
        long position = 0;
        boolean sawMediaData = false;
        for (int walked = 0; walked < WALK_LIMIT && position + 8 <= fileSize; walked++) {
            ByteBuffer header = readAt(channel, position, 16);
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
                size = fileSize - position;
            }
            if (size < headerLength) {
                break;
            }
            if (walked == 0 && type != FTYP) {
                return Verdict.notReady("not an MP4", Optional.empty());
            }
            if (type == MOOV) {
                long payload = size - headerLength;
                if (payload > MAX_INDEX_BYTES || position + size > fileSize) {
                    return Verdict.notReady("damaged index", Optional.empty());
                }
                ByteBuffer index = readAt(channel, position + headerLength, (int) payload);
                return judge(index, sawMediaData);
            }
            if (type == MDAT) {
                sawMediaData = true;
            }
            position += size;
        }
        return Verdict.notReady("no index", Optional.empty());
    }

    private static Verdict judge(ByteBuffer index, boolean indexTrailsMedia) {
        Optional<Duration> duration = Optional.empty();
        String video = null;
        String audio = null;
        for (Box box : children(index)) {
            if (box.type() == MVHD) {
                duration = movieDuration(box.payload());
            } else if (box.type() == TRAK) {
                Track track = readTrack(box.payload());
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

    private record Box(int type, ByteBuffer payload) {
    }

    private record Track(int handler, String codec) {
    }

    /** The boxes directly inside a container box; a malformed tail is dropped. */
    private static List<Box> children(ByteBuffer container) {
        List<Box> boxes = new ArrayList<>();
        int position = container.position();
        int end = container.limit();
        while (position + 8 <= end && boxes.size() < WALK_LIMIT) {
            long size = Integer.toUnsignedLong(container.getInt(position));
            int type = container.getInt(position + 4);
            int headerLength = 8;
            if (size == 1) {
                if (position + 16 > end) {
                    break;
                }
                size = container.getLong(position + 8);
                headerLength = 16;
            } else if (size == 0) {
                size = end - position;
            }
            if (size < headerLength || position + size > end) {
                break;
            }
            ByteBuffer payload = container.duplicate();
            payload.position(position + headerLength).limit((int) (position + size));
            boxes.add(new Box(type, payload.slice()));
            position += (int) size;
        }
        return boxes;
    }

    private static Optional<Box> child(ByteBuffer container, int type) {
        for (Box box : children(container)) {
            if (box.type() == type) {
                return Optional.of(box);
            }
        }
        return Optional.empty();
    }

    private static Track readTrack(ByteBuffer track) {
        Optional<Box> media = child(track, MDIA);
        if (media.isEmpty()) {
            return new Track(0, null);
        }
        int handler = child(media.get().payload(), HDLR)
                .map(Box::payload)
                // Version and flags, a reserved word, then the handler type.
                .filter(payload -> payload.remaining() >= 12)
                .map(payload -> payload.getInt(8))
                .orElse(0);
        String codec = child(media.get().payload(), MINF)
                .flatMap(information -> child(information.payload(), STBL))
                .flatMap(table -> child(table.payload(), STSD))
                .map(Box::payload)
                // Version and flags, the entry count, then the first entry's
                // size and — what is wanted — its four-character format.
                .filter(payload -> payload.remaining() >= 16)
                .map(payload -> fourcc(payload.getInt(12)))
                .orElse(null);
        return new Track(handler, codec);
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

    private static ByteBuffer readAt(FileChannel channel, long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        long at = position;
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, at);
            if (read < 0) {
                break;
            }
            at += read;
        }
        buffer.flip();
        return buffer;
    }

    private static int fourcc(String code) {
        return ByteBuffer.wrap(code.getBytes(StandardCharsets.US_ASCII)).getInt();
    }

    private static String fourcc(int code) {
        byte[] bytes = ByteBuffer.allocate(4).putInt(code).array();
        return new String(bytes, StandardCharsets.US_ASCII).trim();
    }
}
