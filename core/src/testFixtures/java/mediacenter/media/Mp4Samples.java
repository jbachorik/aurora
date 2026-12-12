package mediacenter.media;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Builds the few bytes of an MP4 that the header readers look at — a container
 * with the right boxes in the right order and no media in it at all — so tests
 * never need a real video file.
 */
public final class Mp4Samples {

    private Mp4Samples() {
    }

    /** A complete file: index first when {@code faststart}, media first otherwise. */
    public static byte[] movie(String videoCodec, String audioCodec, int seconds, boolean faststart) {
        byte[] type = box("ftyp", "isom".getBytes(StandardCharsets.US_ASCII), new byte[4]);
        byte[] index = audioCodec == null
                ? box("moov", movieHeader(seconds), track("vide", videoCodec))
                : box("moov", movieHeader(seconds), track("vide", videoCodec), track("soun", audioCodec));
        byte[] media = box("mdat", new byte[64]);
        return faststart ? join(type, index, media) : join(type, media, index);
    }

    public static byte[] box(String type, byte[]... payloads) {
        byte[] payload = join(payloads);
        ByteBuffer buffer = ByteBuffer.allocate(8 + payload.length);
        buffer.putInt(8 + payload.length);
        buffer.put(type.getBytes(StandardCharsets.US_ASCII));
        buffer.put(payload);
        return buffer.array();
    }

    private static byte[] movieHeader(int seconds) {
        ByteBuffer payload = ByteBuffer.allocate(20);
        payload.putInt(0);              // version 0, no flags
        payload.putInt(0);              // created
        payload.putInt(0);              // modified
        payload.putInt(1000);           // timescale: milliseconds
        payload.putInt(seconds * 1000); // duration
        return box("mvhd", payload.array());
    }

    private static byte[] track(String handler, String codec) {
        ByteBuffer handlerPayload = ByteBuffer.allocate(12);
        handlerPayload.putInt(0); // version and flags
        handlerPayload.putInt(0); // reserved
        handlerPayload.put(handler.getBytes(StandardCharsets.US_ASCII));

        ByteBuffer description = ByteBuffer.allocate(16);
        description.putInt(0);  // version and flags
        description.putInt(1);  // one sample entry
        description.putInt(8);  // that entry's size
        description.put(codec.getBytes(StandardCharsets.US_ASCII));

        return box("trak",
                box("mdia",
                        box("hdlr", handlerPayload.array()),
                        box("minf", box("stbl", box("stsd", description.array())))));
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
