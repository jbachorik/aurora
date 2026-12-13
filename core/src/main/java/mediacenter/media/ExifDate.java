package mediacenter.media;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * When a photograph was taken, as its camera wrote it into the JPEG's EXIF
 * header: the time it was taken, else when it was digitized, else the
 * camera's plain date. A camera writes local time, without a zone.
 */
public final class ExifDate {

    /** Enough for the APP1 segment; the pixels beyond it are of no interest. */
    private static final int HEADER_BYTES = 64 * 1024;

    private static final int DATE_TIME = 0x0132;
    private static final int EXIF_POINTER = 0x8769;
    private static final int DATE_TIME_ORIGINAL = 0x9003;
    private static final int DATE_TIME_DIGITIZED = 0x9004;

    private static final int TYPE_ASCII = 2;
    private static final int TYPE_LONG = 4;

    private static final DateTimeFormatter EXIF = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss");

    private ExifDate() {
    }

    /** When the photograph was taken, if it is a JPEG whose camera said. */
    public static Optional<LocalDateTime> taken(Path photo) {
        String name = photo.getFileName() == null ? "" : photo.getFileName().toString();
        String extension = VideoFiles.extensionOf(name);
        if (!extension.equals("jpg") && !extension.equals("jpeg")) {
            return Optional.empty();
        }
        try (InputStream in = Files.newInputStream(photo)) {
            return takenIn(in.readNBytes(HEADER_BYTES));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** Reads the date out of a JPEG's first bytes. Every offset is checked: a header may be corrupt. */
    static Optional<LocalDateTime> takenIn(byte[] header) {
        int exif = ExifOrientation.exifSegmentStart(header);
        if (exif < 0) {
            return Optional.empty();
        }
        int tiff = exif + 6;
        if (tiff + 8 > header.length) {
            return Optional.empty();
        }
        char byteOrder = (char) header[tiff];
        if (byteOrder != 'M' && byteOrder != 'I') {
            return Optional.empty();
        }
        ByteBuffer buffer = ByteBuffer.wrap(header)
                .order(byteOrder == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        int first = buffer.getInt(tiff + 4);
        Optional<LocalDateTime> plain = text(buffer, header, tiff, first, DATE_TIME);
        Optional<Integer> exifIfd = value(buffer, header, tiff, first, EXIF_POINTER, TYPE_LONG);
        if (exifIfd.isPresent()) {
            Optional<LocalDateTime> original = text(buffer, header, tiff, exifIfd.get(), DATE_TIME_ORIGINAL)
                    .or(() -> text(buffer, header, tiff, exifIfd.get(), DATE_TIME_DIGITIZED));
            if (original.isPresent()) {
                return original;
            }
        }
        return plain;
    }

    /** The entry for a tag in the directory at an offset from the TIFF header, as its position. */
    private static Optional<Integer> entry(ByteBuffer buffer, byte[] header, int tiff, int offset, int tag) {
        if (offset < 8 || (long) tiff + offset + 2 > header.length) {
            return Optional.empty();
        }
        int ifd = tiff + offset;
        int entries = buffer.getShort(ifd) & 0xFFFF;
        for (int i = 0; i < entries; i++) {
            int entry = ifd + 2 + i * 12;
            if (entry + 12 > header.length) {
                return Optional.empty();
            }
            if ((buffer.getShort(entry) & 0xFFFF) == tag) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    private static Optional<Integer> value(ByteBuffer buffer, byte[] header, int tiff, int offset, int tag, int type) {
        return entry(buffer, header, tiff, offset, tag)
                .filter(entry -> (buffer.getShort(entry + 2) & 0xFFFF) == type)
                .map(entry -> buffer.getInt(entry + 8));
    }

    private static Optional<LocalDateTime> text(ByteBuffer buffer, byte[] header, int tiff, int offset, int tag) {
        return entry(buffer, header, tiff, offset, tag).flatMap(entry -> {
            if ((buffer.getShort(entry + 2) & 0xFFFF) != TYPE_ASCII) {
                return Optional.empty();
            }
            int count = buffer.getInt(entry + 4);
            // Twenty bytes never fit in the entry itself: the value lies elsewhere.
            long start = (long) tiff + buffer.getInt(entry + 8);
            if (count < 19 || start < 0 || start + 19 > header.length) {
                return Optional.empty();
            }
            String date = new String(header, (int) start, 19, StandardCharsets.US_ASCII);
            try {
                return Optional.of(LocalDateTime.parse(date, EXIF));
            } catch (DateTimeParseException e) {
                // "0000:00:00 00:00:00" and blanks: a camera whose clock was never set.
                return Optional.empty();
            }
        });
    }
}
