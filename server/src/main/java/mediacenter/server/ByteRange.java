package mediacenter.server;

import java.util.Optional;

/**
 * One contiguous part of a file, as an HTTP {@code Range} header asks for it.
 *
 * <p>A television plays a film by asking for parts of it: the index first,
 * then wherever the viewer seeks to. Only the single-range forms exist in
 * practice — {@code bytes=100-199}, {@code bytes=100-} and {@code bytes=-500}
 * — and only those are understood. Anything else is treated as no range at
 * all, which the standard permits and which sends the whole file.
 *
 * @param start the first byte, counted from zero
 * @param end   the last byte, inclusive
 */
record ByteRange(long start, long end) {

    long length() {
        return end - start + 1;
    }

    /** What a {@code Range} header means for a file of a given size. */
    sealed interface Request {

        /** No usable range was asked for: send everything. */
        record Whole() implements Request {
        }

        /** Send this part, with a 206. */
        record Part(ByteRange range) implements Request {
        }

        /** The range starts past the end of the file: answer 416. */
        record Unsatisfiable() implements Request {
        }
    }

    static Request parse(String header, long size) {
        Optional<ByteRange> range = parseSingle(header, size);
        if (range == null) {
            return new Request.Unsatisfiable();
        }
        return range.<Request>map(Request.Part::new).orElseGet(Request.Whole::new);
    }

    /** Empty for "no range", {@code null} for "a range that cannot be satisfied". */
    private static Optional<ByteRange> parseSingle(String header, long size) {
        if (header == null) {
            return Optional.empty();
        }
        String value = header.trim();
        if (!value.regionMatches(true, 0, "bytes=", 0, 6) || value.indexOf(',') >= 0) {
            return Optional.empty();
        }
        String spec = value.substring(6).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return Optional.empty();
        }
        String first = spec.substring(0, dash).trim();
        String last = spec.substring(dash + 1).trim();
        try {
            if (first.isEmpty()) {
                // "-500": the final five hundred bytes.
                if (last.isEmpty()) {
                    return Optional.empty();
                }
                long suffix = Long.parseLong(last);
                if (suffix <= 0 || size == 0) {
                    return null;
                }
                return Optional.of(new ByteRange(Math.max(0, size - suffix), size - 1));
            }
            long start = Long.parseLong(first);
            if (start < 0) {
                return Optional.empty();
            }
            if (start >= size) {
                return null;
            }
            long end = last.isEmpty() ? size - 1 : Math.min(Long.parseLong(last), size - 1);
            if (end < start) {
                return Optional.empty();
            }
            return Optional.of(new ByteRange(start, end));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
