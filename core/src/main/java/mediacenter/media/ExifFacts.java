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
 * What a photograph's camera wrote into the JPEG's EXIF header: when it was
 * taken (the time taken, else when digitized, else the camera's plain date,
 * all local time without a zone), and where, from its GPS directory.
 */
public final class ExifFacts {

    /** Where on Earth, in degrees: north and east positive. */
    public record Position(double latitude, double longitude) {
    }

    /** What the header told; either may be missing. */
    public record Facts(Optional<LocalDateTime> taken, Optional<Position> position) {

        public static final Facts NONE = new Facts(Optional.empty(), Optional.empty());
    }

    /** Enough for the APP1 segment; the pixels beyond it are of no interest. */
    private static final int HEADER_BYTES = 64 * 1024;

    private static final int DATE_TIME = 0x0132;
    private static final int EXIF_POINTER = 0x8769;
    private static final int DATE_TIME_ORIGINAL = 0x9003;
    private static final int DATE_TIME_DIGITIZED = 0x9004;

    private static final int GPS_POINTER = 0x8825;
    private static final int GPS_LATITUDE_REF = 0x0001;
    private static final int GPS_LATITUDE = 0x0002;
    private static final int GPS_LONGITUDE_REF = 0x0003;
    private static final int GPS_LONGITUDE = 0x0004;

    private static final int TYPE_ASCII = 2;
    private static final int TYPE_LONG = 4;
    private static final int TYPE_RATIONAL = 5;

    private static final DateTimeFormatter EXIF = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss");

    private ExifFacts() {
    }

    /** When and where the photograph was taken, as far as a JPEG's camera said. */
    public static Facts read(Path photo) {
        String name = photo.getFileName() == null ? "" : photo.getFileName().toString();
        String extension = VideoFiles.extensionOf(name);
        if (!extension.equals("jpg") && !extension.equals("jpeg")) {
            return Facts.NONE;
        }
        try (InputStream in = Files.newInputStream(photo)) {
            byte[] header = in.readNBytes(HEADER_BYTES);
            return new Facts(takenIn(header), positionIn(header));
        } catch (IOException | RuntimeException e) {
            return Facts.NONE;
        }
    }

    /** When the photograph was taken, if it is a JPEG whose camera said. */
    public static Optional<LocalDateTime> taken(Path photo) {
        return read(photo).taken();
    }

    /** Reads where the photograph was taken out of a JPEG's first bytes. */
    static Optional<Position> positionIn(byte[] header) {
        int exif = ExifOrientation.exifSegmentStart(header);
        if (exif < 0 || exif + 14 > header.length) {
            return Optional.empty();
        }
        int tiff = exif + 6;
        char byteOrder = (char) header[tiff];
        if (byteOrder != 'M' && byteOrder != 'I') {
            return Optional.empty();
        }
        ByteBuffer buffer = ByteBuffer.wrap(header)
                .order(byteOrder == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        Optional<Integer> gps = value(buffer, header, tiff, buffer.getInt(tiff + 4), GPS_POINTER, TYPE_LONG);
        if (gps.isEmpty()) {
            return Optional.empty();
        }
        Optional<Double> latitude = degrees(buffer, header, tiff, gps.get(), GPS_LATITUDE);
        Optional<Double> longitude = degrees(buffer, header, tiff, gps.get(), GPS_LONGITUDE);
        if (latitude.isEmpty() || longitude.isEmpty()) {
            return Optional.empty();
        }
        char north = reference(buffer, header, tiff, gps.get(), GPS_LATITUDE_REF);
        char east = reference(buffer, header, tiff, gps.get(), GPS_LONGITUDE_REF);
        double lat = north == 'S' ? -latitude.get() : latitude.get();
        double lon = east == 'W' ? -longitude.get() : longitude.get();
        // A phone without a fix writes zeros: the Gulf of Guinea is no place for holiday photographs.
        if (Math.abs(lat) > 90 || Math.abs(lon) > 180 || (lat == 0 && lon == 0)) {
            return Optional.empty();
        }
        return Optional.of(new Position(lat, lon));
    }

    /** Degrees, minutes and seconds, three rationals stored away from the entry. */
    private static Optional<Double> degrees(ByteBuffer buffer, byte[] header, int tiff, int offset, int tag) {
        return entry(buffer, header, tiff, offset, tag).flatMap(entry -> {
            if ((buffer.getShort(entry + 2) & 0xFFFF) != TYPE_RATIONAL || buffer.getInt(entry + 4) != 3) {
                return Optional.empty();
            }
            long start = (long) tiff + buffer.getInt(entry + 8);
            if (start < 0 || start + 24 > header.length) {
                return Optional.empty();
            }
            double total = 0;
            double unit = 1;
            for (int i = 0; i < 3; i++) {
                long numerator = buffer.getInt((int) start + i * 8) & 0xFFFFFFFFL;
                long denominator = buffer.getInt((int) start + i * 8 + 4) & 0xFFFFFFFFL;
                if (denominator != 0) {
                    total += (double) numerator / denominator / unit;
                }
                unit *= 60;
            }
            return Optional.of(total);
        });
    }

    /** N, S, E or W, held in the entry itself. */
    private static char reference(ByteBuffer buffer, byte[] header, int tiff, int offset, int tag) {
        return entry(buffer, header, tiff, offset, tag)
                .filter(entry -> (buffer.getShort(entry + 2) & 0xFFFF) == TYPE_ASCII)
                .map(entry -> (char) header[entry + 8])
                .orElse(' ');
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
