package mediacenter.media;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ExifFactsTest {

    /**
     * The first bytes of a JPEG whose EXIF header holds the date taken in its
     * EXIF directory, and optionally the camera's plain date in the first.
     */
    private static byte[] jpeg(String original, String plain, ByteOrder order) {
        ByteBuffer tiff = ByteBuffer.allocate(128).order(order);
        tiff.put(order == ByteOrder.LITTLE_ENDIAN ? new byte[] {'I', 'I'} : new byte[] {'M', 'M'});
        tiff.putShort((short) 42).putInt(8);
        int firstEntries = plain == null ? 1 : 2;
        int exifIfd = 8 + 2 + 12 * firstEntries + 4;
        int plainAt = exifIfd + 2 + 12 + 4;
        int originalAt = plainAt + 20;
        tiff.putShort((short) firstEntries);
        if (plain != null) {
            tiff.putShort((short) 0x0132).putShort((short) 2).putInt(20).putInt(plainAt);
        }
        tiff.putShort((short) 0x8769).putShort((short) 4).putInt(1).putInt(exifIfd);
        tiff.putInt(0);
        tiff.putShort((short) (original == null ? 0 : 1));
        if (original != null) {
            tiff.putShort((short) 0x9003).putShort((short) 2).putInt(20).putInt(originalAt);
        } else {
            tiff.put(new byte[12]);
        }
        tiff.putInt(0);
        tiff.position(plainAt);
        tiff.put(((plain == null ? "" : plain) + "\0").getBytes(StandardCharsets.US_ASCII));
        tiff.position(originalAt);
        tiff.put(((original == null ? "" : original) + "\0").getBytes(StandardCharsets.US_ASCII));
        byte[] body = new byte[originalAt + 20];
        tiff.position(0);
        tiff.get(body);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(0xFF);
        bytes.write(0xD8);
        bytes.write(0xFF);
        bytes.write(0xE1);
        int length = 2 + 6 + body.length;
        bytes.write(length >> 8);
        bytes.write(length & 0xFF);
        bytes.writeBytes("Exif\0\0".getBytes(StandardCharsets.US_ASCII));
        bytes.writeBytes(body);
        bytes.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xDA});
        return bytes.toByteArray();
    }

    @Test
    @DisplayName("the date taken is read from the EXIF directory, in either byte order")
    void dateTaken() {
        LocalDateTime taken = LocalDateTime.of(2019, 7, 14, 16, 30, 5);
        assertEquals(Optional.of(taken), ExifFacts.takenIn(jpeg("2019:07:14 16:30:05", null, ByteOrder.LITTLE_ENDIAN)));
        assertEquals(Optional.of(taken), ExifFacts.takenIn(jpeg("2019:07:14 16:30:05", null, ByteOrder.BIG_ENDIAN)));
    }

    @Test
    @DisplayName("the date taken comes before the camera's plain date, which stands in where it is missing")
    void plainDate() {
        assertEquals(Optional.of(LocalDateTime.of(2019, 7, 14, 16, 30, 5)),
                ExifFacts.takenIn(jpeg("2019:07:14 16:30:05", "2020:01:01 00:00:00", ByteOrder.LITTLE_ENDIAN)));
        assertEquals(Optional.of(LocalDateTime.of(2020, 1, 1, 0, 0, 0)),
                ExifFacts.takenIn(jpeg(null, "2020:01:01 00:00:00", ByteOrder.LITTLE_ENDIAN)));
    }

    @Test
    @DisplayName("no header, an unset clock or nonsense give no date")
    void noDate() {
        assertEquals(Optional.empty(), ExifFacts.takenIn(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xDA}));
        assertEquals(Optional.empty(), ExifFacts.takenIn(jpeg("0000:00:00 00:00:00", null, ByteOrder.BIG_ENDIAN)));
        assertEquals(Optional.empty(), ExifFacts.takenIn(new byte[] {1, 2, 3}));
    }

    /** The first bytes of a JPEG whose EXIF header holds only a GPS position. */
    private static byte[] withPosition(char north, int[] latitude, char east, int[] longitude) {
        ByteBuffer tiff = ByteBuffer.allocate(160).order(ByteOrder.BIG_ENDIAN);
        tiff.put(new byte[] {'M', 'M'}).putShort((short) 42).putInt(8);
        int gps = 8 + 2 + 12 + 4;
        int values = gps + 2 + 4 * 12 + 4;
        tiff.putShort((short) 1);
        tiff.putShort((short) 0x8825).putShort((short) 4).putInt(1).putInt(gps);
        tiff.putInt(0);
        tiff.putShort((short) 4);
        tiff.putShort((short) 1).putShort((short) 2).putInt(2).put((byte) north).put(new byte[3]);
        tiff.putShort((short) 2).putShort((short) 5).putInt(3).putInt(values);
        tiff.putShort((short) 3).putShort((short) 2).putInt(2).put((byte) east).put(new byte[3]);
        tiff.putShort((short) 4).putShort((short) 5).putInt(3).putInt(values + 24);
        tiff.putInt(0);
        for (int[] angle : new int[][] {latitude, longitude}) {
            tiff.putInt(angle[0]).putInt(1).putInt(angle[1]).putInt(1).putInt(angle[2] * 100).putInt(100);
        }
        byte[] body = new byte[tiff.position()];
        tiff.position(0);
        tiff.get(body);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1});
        int length = 2 + 6 + body.length;
        bytes.write(length >> 8);
        bytes.write(length & 0xFF);
        bytes.writeBytes("Exif\0\0".getBytes(StandardCharsets.US_ASCII));
        bytes.writeBytes(body);
        return bytes.toByteArray();
    }

    @Test
    @DisplayName("the GPS position is read as degrees, south and west negative, a zero fix ignored")
    void position() {
        ExifFacts.Position nice = ExifFacts.positionIn(withPosition('N', new int[] {43, 42, 12}, 'E', new int[] {7, 15, 36}))
                .orElseThrow();
        assertEquals(43.70333, nice.latitude(), 1e-4);
        assertEquals(7.26, nice.longitude(), 1e-4);
        ExifFacts.Position rio = ExifFacts.positionIn(withPosition('S', new int[] {22, 54, 0}, 'W', new int[] {43, 12, 0}))
                .orElseThrow();
        assertEquals(-22.9, rio.latitude(), 1e-4);
        assertEquals(-43.2, rio.longitude(), 1e-4);
        assertEquals(Optional.empty(), ExifFacts.positionIn(withPosition('N', new int[] {0, 0, 0}, 'E', new int[] {0, 0, 0})));
        assertEquals(Optional.empty(), ExifFacts.positionIn(jpeg("2019:07:14 16:30:05", null, ByteOrder.BIG_ENDIAN)));
    }
}
