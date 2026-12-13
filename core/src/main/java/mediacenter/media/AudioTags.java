package mediacenter.media;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a music file says about itself: title, artist, album and genre, from
 * an MP3's ID3v2 tag or a FLAC file's Vorbis comments. Only the file's first
 * bytes are read; anything missing or unreadable is simply empty.
 */
public final class AudioTags {

    /** The tags; any may be missing. */
    public record Tags(Optional<String> title, Optional<String> artist, Optional<String> album,
            Optional<String> genre) {

        public static final Tags NONE = new Tags(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
    }

    /** Enough for the tags, pictures embedded in them aside. */
    private static final int HEADER_BYTES = 256 * 1024;

    /** ID3v1 genres numbered "(17)" or "17" in ID3v2's genre frame. */
    private static final String[] GENRES = {"Blues", "Classic Rock", "Country", "Dance", "Disco", "Funk", "Grunge",
        "Hip-Hop", "Jazz", "Metal", "New Age", "Oldies", "Other", "Pop", "R&B", "Rap", "Reggae", "Rock", "Techno",
        "Industrial", "Alternative", "Ska", "Death Metal", "Pranks", "Soundtrack", "Euro-Techno", "Ambient",
        "Trip-Hop", "Vocal", "Jazz+Funk", "Fusion", "Trance", "Classical", "Instrumental", "Acid", "House", "Game",
        "Sound Clip", "Gospel", "Noise", "Alternative Rock", "Bass", "Soul", "Punk", "Space", "Meditative",
        "Instrumental Pop", "Instrumental Rock", "Ethnic", "Gothic", "Darkwave", "Techno-Industrial", "Electronic",
        "Pop-Folk", "Eurodance", "Dream", "Southern Rock", "Comedy", "Cult", "Gangsta", "Top 40", "Christian Rap",
        "Pop/Funk", "Jungle", "Native American", "Cabaret", "New Wave", "Psychedelic", "Rave", "Showtunes",
        "Trailer", "Lo-Fi", "Tribal", "Acid Punk", "Acid Jazz", "Polka", "Retro", "Musical", "Rock & Roll",
        "Hard Rock"};

    private static final Pattern NUMBERED_GENRE = Pattern.compile("^\\(?(\\d{1,3})\\)?(.*)$");

    private AudioTags() {
    }

    public static Tags read(Path file) {
        String name = file.getFileName() == null ? "" : file.getFileName().toString();
        String extension = VideoFiles.extensionOf(name).toLowerCase(Locale.ROOT);
        if (!extension.equals("mp3") && !extension.equals("flac")) {
            return Tags.NONE;
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] header = in.readNBytes(HEADER_BYTES);
            return extension.equals("mp3") ? id3(header) : flac(header);
        } catch (IOException | RuntimeException e) {
            return Tags.NONE;
        }
    }

    // -- ID3v2 ----------------------------------------------------------------------

    static Tags id3(byte[] data) {
        if (data.length < 10 || data[0] != 'I' || data[1] != 'D' || data[2] != '3') {
            return Tags.NONE;
        }
        int version = data[3];
        if (version < 2 || version > 4) {
            return Tags.NONE;
        }
        int flags = data[5] & 0xFF;
        int size = synchsafe(data, 6);
        int end = Math.min(data.length, 10 + size);
        int position = 10;
        if ((flags & 0x40) != 0 && version >= 3 && position + 4 <= end) {
            // An extended header, skipped.
            int extended = version == 4 ? synchsafe(data, position) : bigEndian(data, position) + 4;
            position += Math.max(0, extended);
        }
        String title = null;
        String artist = null;
        String album = null;
        String genre = null;
        int idLength = version == 2 ? 3 : 4;
        int headerLength = version == 2 ? 6 : 10;
        while (position + headerLength <= end) {
            String id = new String(data, position, idLength, StandardCharsets.ISO_8859_1);
            if (id.charAt(0) == 0) {
                break;
            }
            int frameSize = version == 2 ? ((data[position + 3] & 0xFF) << 16) | ((data[position + 4] & 0xFF) << 8)
                    | (data[position + 5] & 0xFF)
                    : version == 4 ? synchsafe(data, position + 4) : bigEndian(data, position + 4);
            int body = position + headerLength;
            if (frameSize <= 0 || body + frameSize > end) {
                break;
            }
            switch (id) {
                case "TIT2", "TT2" -> title = text(data, body, frameSize);
                case "TPE1", "TP1" -> artist = text(data, body, frameSize);
                case "TALB", "TAL" -> album = text(data, body, frameSize);
                case "TCON", "TCO" -> genre = genre(text(data, body, frameSize));
                default -> { }
            }
            position = body + frameSize;
        }
        return new Tags(present(title), present(artist), present(album), present(genre));
    }

    private static int synchsafe(byte[] data, int at) {
        return ((data[at] & 0x7F) << 21) | ((data[at + 1] & 0x7F) << 14) | ((data[at + 2] & 0x7F) << 7)
                | (data[at + 3] & 0x7F);
    }

    private static int bigEndian(byte[] data, int at) {
        return ((data[at] & 0xFF) << 24) | ((data[at + 1] & 0xFF) << 16) | ((data[at + 2] & 0xFF) << 8)
                | (data[at + 3] & 0xFF);
    }

    /** A text frame: its first byte names the encoding; several values are split by a zero, the first kept. */
    private static String text(byte[] data, int at, int length) {
        if (length < 2) {
            return null;
        }
        int encoding = data[at];
        Charset charset = switch (encoding) {
            case 1 -> StandardCharsets.UTF_16;
            case 2 -> StandardCharsets.UTF_16BE;
            case 3 -> StandardCharsets.UTF_8;
            default -> StandardCharsets.ISO_8859_1;
        };
        String value = new String(data, at + 1, length - 1, charset);
        int zero = value.indexOf('\0');
        return zero >= 0 ? value.substring(0, zero) : value;
    }

    private static String genre(String value) {
        if (value == null) {
            return null;
        }
        Matcher numbered = NUMBERED_GENRE.matcher(value.strip());
        if (numbered.matches()) {
            String rest = numbered.group(2).strip();
            if (!rest.isEmpty()) {
                return rest;
            }
            int number = Integer.parseInt(numbered.group(1));
            return number < GENRES.length ? GENRES[number] : null;
        }
        return value;
    }

    // -- FLAC -----------------------------------------------------------------------

    static Tags flac(byte[] data) {
        if (data.length < 8 || data[0] != 'f' || data[1] != 'L' || data[2] != 'a' || data[3] != 'C') {
            return Tags.NONE;
        }
        int position = 4;
        while (position + 4 <= data.length) {
            int header = data[position] & 0xFF;
            boolean last = (header & 0x80) != 0;
            int type = header & 0x7F;
            int length = ((data[position + 1] & 0xFF) << 16) | ((data[position + 2] & 0xFF) << 8)
                    | (data[position + 3] & 0xFF);
            int body = position + 4;
            if (type == 4) {
                return vorbis(data, body, Math.min(data.length, body + length));
            }
            if (last) {
                break;
            }
            position = body + length;
        }
        return Tags.NONE;
    }

    private static Tags vorbis(byte[] data, int at, int end) {
        ByteBuffer buffer = ByteBuffer.wrap(data, 0, end).order(ByteOrder.LITTLE_ENDIAN);
        String title = null;
        String artist = null;
        String album = null;
        String genre = null;
        try {
            int vendor = buffer.getInt(at);
            int position = at + 4 + vendor;
            int count = buffer.getInt(position);
            position += 4;
            for (int i = 0; i < count && position + 4 <= end; i++) {
                int length = buffer.getInt(position);
                position += 4;
                if (length < 0 || position + length > end) {
                    break;
                }
                String comment = new String(data, position, length, StandardCharsets.UTF_8);
                position += length;
                int equals = comment.indexOf('=');
                if (equals <= 0) {
                    continue;
                }
                String key = comment.substring(0, equals).toUpperCase(Locale.ROOT);
                String value = comment.substring(equals + 1);
                switch (key) {
                    case "TITLE" -> title = title == null ? value : title;
                    case "ARTIST" -> artist = artist == null ? value : artist;
                    case "ALBUM" -> album = album == null ? value : album;
                    case "GENRE" -> genre = genre == null ? value : genre;
                    default -> { }
                }
            }
        } catch (IndexOutOfBoundsException e) {
            // A comment block cut short: what was read stands.
        }
        return new Tags(present(title), present(artist), present(album), present(genre));
    }

    private static Optional<String> present(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? Optional.empty() : Optional.of(stripped);
    }
}
