package mediacenter.server;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import mediacenter.media.PhotoFiles;

/**
 * The photographs the server shows: those Java reads itself, and those a
 * camera or a telephone writes that only ffmpeg reads.
 */
final class PhotoFormats {

    /** Read by ffmpeg, not by Java's own image reading. */
    static final Set<String> THROUGH_FFMPEG = Set.of("heic", "heif", "webp", "avif", "tif", "tiff");

    static final Set<String> EXTENSIONS;

    static {
        Set<String> all = new HashSet<>(PhotoFiles.PHOTO_EXTENSIONS);
        all.addAll(THROUGH_FFMPEG);
        EXTENSIONS = Set.copyOf(all);
    }

    private PhotoFormats() {
    }

    static boolean isPhotoFileName(String name) {
        return EXTENSIONS.contains(extension(name));
    }

    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
