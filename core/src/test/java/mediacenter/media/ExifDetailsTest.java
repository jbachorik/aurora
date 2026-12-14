package mediacenter.media;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

class ExifDetailsTest {

    /** A JPEG's first bytes with an EXIF block: the camera's names, then an Exif directory of the exposure. */
    private static byte[] jpeg() {
        ByteBuffer tiff = ByteBuffer.allocate(512);
        tiff.put("MM".getBytes(StandardCharsets.US_ASCII)).putShort((short) 42).putInt(8);
        int data = 200;
        // The main directory: make, model, orientation, the Exif pointer.
        tiff.position(8);
        tiff.putShort((short) 4);
        data = ascii(tiff, 0x010F, "NIKON CORPORATION", data);
        data = ascii(tiff, 0x0110, "NIKON Z 6_2", data);
        tiff.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) 6).putShort((short) 0);
        int exifAt = 100;
        tiff.putShort((short) 0x8769).putShort((short) 4).putInt(1).putInt(exifAt);
        tiff.putInt(0);
        // The Exif directory.
        tiff.position(exifAt);
        tiff.putShort((short) 7);
        data = rational(tiff, 0x829A, 1, 640, data);
        data = rational(tiff, 0x829D, 63, 10, data);
        tiff.putShort((short) 0x8827).putShort((short) 3).putInt(1).putShort((short) 100).putShort((short) 0);
        tiff.putShort((short) 0x9209).putShort((short) 3).putInt(1).putShort((short) 16).putShort((short) 0);
        data = rational(tiff, 0x920A, 220, 1, data);
        tiff.putShort((short) 0xA002).putShort((short) 4).putInt(1).putInt(3936);
        tiff.putShort((short) 0xA003).putShort((short) 4).putInt(1).putInt(2624);
        tiff.putInt(0);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1});
        int length = 2 + 6 + tiff.capacity();
        out.write(length >> 8);
        out.write(length);
        out.writeBytes("Exif\0\0".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(tiff.array());
        out.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xDA, 0, 2});
        return out.toByteArray();
    }

    private static int ascii(ByteBuffer tiff, int tag, String text, int data) {
        byte[] bytes = (text + "\0").getBytes(StandardCharsets.US_ASCII);
        tiff.putShort((short) tag).putShort((short) 2).putInt(bytes.length).putInt(data);
        tiff.put(data, bytes);
        return data + bytes.length + 1;
    }

    private static int rational(ByteBuffer tiff, int tag, int numerator, int denominator, int data) {
        tiff.putShort((short) tag).putShort((short) 5).putInt(1).putInt(data);
        tiff.putInt(data, numerator).putInt(data + 4, denominator);
        return data + 8;
    }

    @Test
    void readsWhatTheCameraWrote() {
        Map<String, String> facts = new LinkedHashMap<>();
        ExifDetails.in(jpeg()).forEach(fact -> facts.put(fact.name(), fact.value()));
        assertEquals("NIKON Z 6_2", facts.get("Camera"));
        assertEquals("1/640 s  ·  f/6.3  ·  ISO 100", facts.get("Exposure"));
        assertEquals("220 mm", facts.get("Focal length"));
        assertEquals("did not fire", facts.get("Flash"));
        assertEquals("3936 × 2624  ·  10.3 MP", facts.get("Size"));
        assertEquals("90° clockwise", facts.get("Turned by EXIF"));
        assertEquals(List.of("Camera", "Exposure", "Focal length", "Flash", "Size", "Turned by EXIF"),
                List.copyOf(facts.keySet()));
    }

    @Test
    void saysNothingOfWhatIsNotThere() {
        assertEquals(List.of(), ExifDetails.in(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xDA, 0, 2}));
        assertEquals(List.of(), ExifDetails.in(new byte[0]));
        byte[] cut = jpeg();
        assertEquals(List.of(), ExifDetails.in(java.util.Arrays.copyOf(cut, 40)).stream()
                .filter(fact -> fact.name().equals("Exposure")).toList());
    }

    @Test
    void namesAndTimes() {
        assertEquals(Optional.of("Apple iPhone 12"), ExifDetails.cameraName(Optional.of("Apple"), Optional.of("iPhone 12")));
        assertEquals(Optional.of("Canon EOS 5D"), ExifDetails.cameraName(Optional.of("Canon"), Optional.of("Canon EOS 5D")));
        assertEquals(Optional.of("HUAWEI"), ExifDetails.cameraName(Optional.of("HUAWEI"), Optional.empty()));
        assertEquals("1/250 s", ExifDetails.shutter(0.004));
        assertEquals("2.5 s", ExifDetails.shutter(2.5));
        assertEquals("1 s", ExifDetails.shutter(1));
    }
}
