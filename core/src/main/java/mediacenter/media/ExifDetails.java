package mediacenter.media;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * What a JPEG's camera wrote about a photograph, said plainly, for showing
 * beside it: the camera and lens, the exposure, the size, where it was.
 * Only the header is read, and every offset is checked: a header may be
 * corrupt, and then less is said, never anything wrong.
 */
public final class ExifDetails {

    /** One line: what it is and what the camera said. */
    public record Fact(String name, String value) {
    }

    private static final int HEADER_BYTES = 128 * 1024;

    private static final int MAKE = 0x010F;
    private static final int MODEL = 0x0110;
    private static final int ORIENTATION = 0x0112;
    private static final int SOFTWARE = 0x0131;
    private static final int EXIF_POINTER = 0x8769;
    private static final int GPS_POINTER = 0x8825;
    private static final int EXPOSURE_TIME = 0x829A;
    private static final int F_NUMBER = 0x829D;
    private static final int ISO = 0x8827;
    private static final int FLASH = 0x9209;
    private static final int FOCAL_LENGTH = 0x920A;
    private static final int WIDTH = 0xA002;
    private static final int HEIGHT = 0xA003;
    private static final int FOCAL_LENGTH_35 = 0xA405;
    private static final int LENS_MAKE = 0xA433;
    private static final int LENS_MODEL = 0xA434;
    private static final int GPS_ALTITUDE_REF = 0x0005;
    private static final int GPS_ALTITUDE = 0x0006;

    private static final int TYPE_ASCII = 2;
    private static final int TYPE_SHORT = 3;
    private static final int TYPE_LONG = 4;
    private static final int TYPE_RATIONAL = 5;
    private static final int TYPE_SRATIONAL = 10;

    private ExifDetails() {
    }

    /** What the photograph's camera said, in lines; none for a file that is not a JPEG or says nothing. */
    public static List<Fact> read(Path photo) {
        if (!ExifOrientation.isJpeg(photo)) {
            return List.of();
        }
        try (InputStream in = Files.newInputStream(photo)) {
            return in(in.readNBytes(HEADER_BYTES));
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    /** The lines out of a JPEG's first bytes. */
    static List<Fact> in(byte[] header) {
        int exif = ExifOrientation.exifSegmentStart(header);
        if (exif < 0 || exif + 14 > header.length) {
            return List.of();
        }
        int tiff = exif + 6;
        char order = (char) header[tiff];
        if (order != 'M' && order != 'I') {
            return List.of();
        }
        ByteBuffer buffer = ByteBuffer.wrap(header).order(order == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        Directory main = new Directory(buffer, header, tiff, buffer.getInt(tiff + 4));
        Directory camera = main.number(EXIF_POINTER).map(offset -> new Directory(buffer, header, tiff, offset.intValue()))
                .orElse(Directory.NONE);
        Directory gps = main.number(GPS_POINTER).map(offset -> new Directory(buffer, header, tiff, offset.intValue()))
                .orElse(Directory.NONE);

        List<Fact> facts = new ArrayList<>();
        Optional<String> make = main.text(MAKE);
        Optional<String> model = main.text(MODEL);
        cameraName(make, model).ifPresent(value -> facts.add(new Fact("Camera", value)));
        // A phone names its lens after itself: what the camera's line says already is left out.
        Optional<String> lens = camera.text(LENS_MODEL)
                .map(value -> model.filter(name -> startsWith(value, name) && value.length() > name.length())
                        .map(name -> value.substring(name.length()).strip())
                        .orElseGet(() -> camera.text(LENS_MAKE).filter(lensMake -> !startsWith(value, lensMake))
                                .map(lensMake -> lensMake + " " + value).orElse(value)));
        lens.ifPresent(value -> facts.add(new Fact("Lens", value)));

        List<String> exposure = new ArrayList<>();
        camera.fraction(EXPOSURE_TIME).filter(value -> value > 0).ifPresent(value -> exposure.add(shutter(value)));
        camera.fraction(F_NUMBER).filter(value -> value > 0)
                .ifPresent(value -> exposure.add("f/" + trimmed(value, 1)));
        camera.number(ISO).filter(value -> value > 0).ifPresent(value -> exposure.add("ISO " + value));
        if (!exposure.isEmpty()) {
            facts.add(new Fact("Exposure", String.join("  ·  ", exposure)));
        }
        Optional<Double> focal = camera.fraction(FOCAL_LENGTH).filter(value -> value > 0);
        Optional<Long> focal35 = camera.number(FOCAL_LENGTH_35).filter(value -> value > 0);
        if (focal.isPresent() || focal35.isPresent()) {
            String value = focal.map(length -> trimmed(length, 1) + " mm").orElse("");
            if (focal35.isPresent() && (focal.isEmpty() || Math.round(focal.get()) != focal35.get())) {
                value = value.isEmpty() ? focal35.get() + " mm (35 mm film)"
                        : value + " (" + focal35.get() + " mm on 35 mm film)";
            }
            facts.add(new Fact("Focal length", value));
        }
        camera.number(FLASH).ifPresent(value -> facts.add(new Fact("Flash", (value & 1) == 1 ? "fired" : "did not fire")));
        Optional<Long> width = camera.number(WIDTH).filter(value -> value > 0);
        Optional<Long> height = camera.number(HEIGHT).filter(value -> value > 0);
        if (width.isPresent() && height.isPresent()) {
            facts.add(new Fact("Size", width.get() + " × " + height.get() + String.format(Locale.ROOT, "  ·  %.1f MP",
                    width.get() * height.get() / 1_000_000.0)));
        }
        ExifFacts.positionIn(header).ifPresent(position -> facts.add(new Fact("Position",
                String.format(Locale.ROOT, "%.5f° %s, %.5f° %s", Math.abs(position.latitude()),
                        position.latitude() < 0 ? "S" : "N", Math.abs(position.longitude()),
                        position.longitude() < 0 ? "W" : "E"))));
        gps.fraction(GPS_ALTITUDE).ifPresent(altitude -> {
            boolean below = gps.number(GPS_ALTITUDE_REF).orElse(0L) == 1;
            facts.add(new Fact("Altitude", Math.round(below ? -altitude : altitude) + " m"));
        });
        main.number(ORIENTATION).filter(value -> value > 1 && value <= 8)
                .ifPresent(value -> facts.add(new Fact("Turned by EXIF", orientation(value.intValue()))));
        main.text(SOFTWARE).ifPresent(value -> facts.add(new Fact("Software", value)));
        return List.copyOf(facts);
    }

    /** "Apple iPhone 12" from "Apple" and "iPhone 12"; "NIKON D7000" from "NIKON CORPORATION" and "NIKON D7000". */
    static Optional<String> cameraName(Optional<String> make, Optional<String> model) {
        if (model.isEmpty()) {
            return make;
        }
        if (make.isEmpty()) {
            return model;
        }
        String brand = make.get().split("\\s+")[0];
        return Optional.of(startsWith(model.get(), brand) ? model.get() : make.get() + " " + model.get());
    }

    private static boolean startsWith(String text, String start) {
        return text.toLowerCase(Locale.ROOT).startsWith(start.toLowerCase(Locale.ROOT));
    }

    /** "1/250 s" for a short exposure, "2.5 s" for a long one. */
    static String shutter(double seconds) {
        if (seconds >= 0.3) {
            return trimmed(seconds, 1) + " s";
        }
        return "1/" + Math.round(1 / seconds) + " s";
    }

    private static String trimmed(double value, int decimals) {
        String text = String.format(Locale.ROOT, "%." + decimals + "f", value);
        return text.contains(".") ? text.replaceAll("0+$", "").replaceAll("\\.$", "") : text;
    }

    private static String orientation(int value) {
        return switch (value) {
            case 3 -> "180°";
            case 6 -> "90° clockwise";
            case 8 -> "90° counter-clockwise";
            default -> "mirrored";
        };
    }

    /** One directory of entries, read where they are asked for. */
    private static final class Directory {

        static final Directory NONE = new Directory(null, new byte[0], 0, 0);

        private final ByteBuffer buffer;
        private final byte[] header;
        private final int tiff;
        private final Map<Integer, Integer> entries = new HashMap<>();

        Directory(ByteBuffer buffer, byte[] header, int tiff, int offset) {
            this.buffer = buffer;
            this.header = header;
            this.tiff = tiff;
            if (buffer == null || offset < 8 || (long) tiff + offset + 2 > header.length) {
                return;
            }
            int start = tiff + offset;
            int count = buffer.getShort(start) & 0xFFFF;
            for (int i = 0; i < count; i++) {
                int entry = start + 2 + i * 12;
                if (entry + 12 > header.length) {
                    break;
                }
                entries.putIfAbsent(buffer.getShort(entry) & 0xFFFF, entry);
            }
        }

        private int type(int entry) {
            return buffer.getShort(entry + 2) & 0xFFFF;
        }

        /** Where a value lies: in the entry when it fits in four bytes, else at its offset; -1 if outside. */
        private int at(int entry, int bytes) {
            if (bytes <= 4) {
                return entry + 8;
            }
            long start = (long) tiff + (buffer.getInt(entry + 8) & 0xFFFFFFFFL);
            return start + bytes > header.length ? -1 : (int) start;
        }

        Optional<String> text(int tag) {
            Integer entry = entries.get(tag);
            if (entry == null || type(entry) != TYPE_ASCII) {
                return Optional.empty();
            }
            int count = buffer.getInt(entry + 4);
            if (count <= 0 || count > 256) {
                return Optional.empty();
            }
            int start = at(entry, count);
            if (start < 0) {
                return Optional.empty();
            }
            String value = new String(header, start, count, StandardCharsets.ISO_8859_1).replace("\0", " ").strip();
            return value.isEmpty() ? Optional.empty() : Optional.of(value.replaceAll("\\s+", " "));
        }

        Optional<Long> number(int tag) {
            Integer entry = entries.get(tag);
            if (entry == null) {
                return Optional.empty();
            }
            return switch (type(entry)) {
                case TYPE_SHORT -> Optional.of((long) (buffer.getShort(entry + 8) & 0xFFFF));
                case TYPE_LONG -> Optional.of(buffer.getInt(entry + 8) & 0xFFFFFFFFL);
                default -> Optional.empty();
            };
        }

        Optional<Double> fraction(int tag) {
            Integer entry = entries.get(tag);
            if (entry == null || (type(entry) != TYPE_RATIONAL && type(entry) != TYPE_SRATIONAL)) {
                return number(tag).map(Long::doubleValue);
            }
            int start = at(entry, 8);
            if (start < 0) {
                return Optional.empty();
            }
            boolean signed = type(entry) == TYPE_SRATIONAL;
            long numerator = signed ? buffer.getInt(start) : buffer.getInt(start) & 0xFFFFFFFFL;
            long denominator = signed ? buffer.getInt(start + 4) : buffer.getInt(start + 4) & 0xFFFFFFFFL;
            return denominator == 0 ? Optional.empty() : Optional.of((double) numerator / denominator);
        }
    }
}
