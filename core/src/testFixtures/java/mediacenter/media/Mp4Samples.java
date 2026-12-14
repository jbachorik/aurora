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

    /**
     * A faststart H.264 file whose MPEG-4 audio says, in its elementary-stream
     * descriptor, which MPEG-4 audio it is: 0x40 is AAC, 0x6B is MP3.
     */
    public static byte[] movieWithMpeg4Audio(int objectType, int seconds) {
        byte[] type = box("ftyp", "isom".getBytes(StandardCharsets.US_ASCII), new byte[4]);
        byte[] index = box("moov", movieHeader(seconds), track("vide", "avc1"),
                track("soun", "mp4a", join(new byte[28], elementaryStreamDescriptor(objectType))));
        return join(type, index, box("mdat", new byte[64]));
    }

    private static byte[] elementaryStreamDescriptor(int objectType) {
        byte[] decoderConfig = {0x04, 13, (byte) objectType, 0x15, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        ByteBuffer descriptor = ByteBuffer.allocate(5 + decoderConfig.length);
        descriptor.put((byte) 0x03).put((byte) (3 + decoderConfig.length));
        descriptor.putShort((short) 1).put((byte) 0); // ES_ID, no flags
        descriptor.put(decoderConfig);
        return box("esds", new byte[4], descriptor.array());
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
        return track(handler, codec, new byte[0]);
    }

    private static byte[] track(String handler, String codec, byte[] entryBody) {
        ByteBuffer handlerPayload = ByteBuffer.allocate(12);
        handlerPayload.putInt(0); // version and flags
        handlerPayload.putInt(0); // reserved
        handlerPayload.put(handler.getBytes(StandardCharsets.US_ASCII));

        ByteBuffer description = ByteBuffer.allocate(16 + entryBody.length);
        description.putInt(0);                     // version and flags
        description.putInt(1);                     // one sample entry
        description.putInt(8 + entryBody.length);  // that entry's size
        description.put(codec.getBytes(StandardCharsets.US_ASCII));
        description.put(entryBody);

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
