package mediacenter.ingest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * How a file is turned into what a television plays — an MP4 with its index in
 * front, H.264 or HEVC video and AAC audio — doing as little as that takes.
 *
 * <ul>
 *   <li>{@link Kind#REMUX}: the video is already H.264 or HEVC, so it is
 *       carried over untouched and only the container changes; the audio is
 *       carried too when it is AAC and re-encoded when it is not.</li>
 *   <li>{@link Kind#TRANSCODE}: the video is something else and is re-encoded
 *       on the graphics chip (QuickSync).</li>
 *   <li>{@link Kind#TOLERANT}: the fallback for a source the first attempt
 *       choked on — errors are skipped rather than fatal and the encode is done
 *       in software, which accepts what the hardware path refuses.</li>
 * </ul>
 *
 * <p>Pure: this decides and spells out the command; running it is
 * {@link Converter}'s business.
 */
record ConversionPlan(Kind kind, boolean copyAudio, boolean hevc) {

    enum Kind { REMUX, TRANSCODE, TOLERANT }

    /** The least that turns a file with these streams into a television's MP4. */
    static ConversionPlan forSource(MediaProbe probe) {
        boolean copyAudio = probe.audioCodec().isPresent() && probe.audioIsTvCodec();
        if (probe.videoIsTvCodec()) {
            return new ConversionPlan(Kind.REMUX, copyAudio, probe.videoCodec().orElse("").equals("hevc"));
        }
        return new ConversionPlan(Kind.TRANSCODE, copyAudio, false);
    }

    /** What to try when this plan's command failed. */
    ConversionPlan tolerant() {
        return new ConversionPlan(Kind.TOLERANT, false, false);
    }

    /** The complete ffmpeg command line. */
    List<String> command(Path ffmpeg, Path source, Path output) {
        List<String> command = new ArrayList<>();
        command.add(ffmpeg.toString());
        command.addAll(List.of("-hide_banner", "-nostdin", "-y"));
        if (kind == Kind.TOLERANT) {
            command.addAll(List.of("-err_detect", "ignore_err", "-fflags", "+genpts+discardcorrupt"));
        } else {
            command.addAll(List.of("-fflags", "+genpts"));
        }
        command.addAll(List.of("-i", source.toString()));
        // The first video stream, and the first audio stream if there is one.
        command.addAll(List.of("-map", "0:v:0", "-map", "0:a:0?"));
        switch (kind) {
            case REMUX -> {
                command.addAll(List.of("-c:v", "copy"));
                if (hevc) {
                    // The sample-entry name televisions and Apple players expect for HEVC.
                    command.addAll(List.of("-tag:v", "hvc1"));
                }
            }
            case TRANSCODE -> command.addAll(List.of(
                    "-vf", "format=nv12", "-c:v", "h264_qsv", "-preset", "medium", "-global_quality", "22"));
            case TOLERANT -> command.addAll(List.of(
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "21", "-pix_fmt", "yuv420p"));
        }
        if (copyAudio) {
            command.addAll(List.of("-c:a", "copy"));
        } else {
            command.addAll(List.of("-c:a", "aac", "-b:a", "160k", "-ac", "2"));
        }
        command.addAll(List.of("-movflags", "+faststart", "-f", "mp4", output.toString()));
        return command;
    }

    /** One line for a person: what will happen to the picture and the sound. */
    String describe(MediaProbe probe) {
        String video = probe.videoCodec().orElse("no video");
        String audio = probe.audioCodec().orElse("no audio");
        String picture = switch (kind) {
            case REMUX -> "remux: video " + video + " copied";
            case TRANSCODE -> "transcode: video " + video + " -> h264 (QuickSync)";
            case TOLERANT -> "tolerant transcode: video " + video + " -> h264 (software)";
        };
        String sound = probe.audioCodec().isEmpty()
                ? "no audio"
                : copyAudio ? "audio " + audio + " copied" : "audio " + audio + " -> aac";
        return picture + ", " + sound;
    }
}
