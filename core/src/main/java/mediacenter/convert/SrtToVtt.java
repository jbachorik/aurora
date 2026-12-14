package mediacenter.convert;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Turns SubRip subtitles into WebVTT, the only kind a browser's video element
 * shows.
 *
 * <p>The two formats differ in a header line and in the decimal mark of the
 * timestamps, so this is a rewrite of the timing lines and nothing else. The
 * harder half is the text encoding: WebVTT must be UTF-8, while subtitle files
 * from the wild are as often in a Windows code page. A file that is valid
 * UTF-8 is taken as such; one that is not is read in the fallback code page.
 */
public final class SrtToVtt {

    /** {@code 00:01:02,345 --> 00:01:05,000}, tolerating a one-digit hour and stray spaces. */
    private static final Pattern TIMING = Pattern.compile(
            "(\\d{1,2}:\\d{2}:\\d{2})[,.](\\d{3})\\s*-->\\s*(\\d{1,2}:\\d{2}:\\d{2})[,.](\\d{3})");

    private SrtToVtt() {
    }

    public static String convert(byte[] srt, Charset fallback) {
        return convert(decode(srt, fallback));
    }

    public static String convert(String srt) {
        StringBuilder vtt = new StringBuilder("WEBVTT\n\n");
        String text = srt.startsWith("﻿") ? srt.substring(1) : srt;
        for (String line : text.split("\\r?\\n|\\r", -1)) {
            vtt.append(TIMING.matcher(line).replaceAll("$1.$2 --> $3.$4")).append('\n');
        }
        // One trailing newline, however the source ended.
        return vtt.toString().stripTrailing() + "\n";
    }

    public static String decode(byte[] bytes, Charset fallback) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, fallback);
        }
    }
}
