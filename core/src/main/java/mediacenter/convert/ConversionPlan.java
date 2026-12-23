package mediacenter.convert;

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
 *       carried too when it is all AAC and re-encoded when it is not.</li>
 *   <li>{@link Kind#TRANSCODE}: the video is something else and is re-encoded
 *       on the graphics chip (QuickSync).</li>
 *   <li>{@link Kind#TOLERANT}: the fallback for a source the first attempt
 *       choked on — errors are skipped rather than fatal and the encode is done
 *       in software, which accepts what the hardware path refuses.</li>
 * </ul>
 *
 * <p>Every audio track is kept, so a film with two languages keeps both.
 *
 * <p>Pure: this decides and spells out the command; running it is someone
 * else's business.
 */
public record ConversionPlan(Kind kind, boolean copyAudio, boolean hevc) {

    public enum Kind { REMUX, TRANSCODE, TOLERANT }

    /** The playlist of the live stream, in the conversion's working folder. */
    public static final String LIVE_PLAYLIST = "index.m3u8";

    /** The finished file, in the conversion's working folder. */
    public static final String LIVE_OUTPUT = "output.mp4";

    /** How long one segment of the live stream runs. */
    public static final int SEGMENT_SECONDS = 6;

    /** Where ffmpeg reports how far it has got, in the conversion's working folder. */
    public static final String LIVE_PROGRESS = "progress.txt";

    /** The least that turns a file with these streams into a television's MP4. */
    public static ConversionPlan forSource(MediaProbe probe) {
        boolean copyAudio = probe.audioIsTvCodec();
        if (probe.videoIsTvCodec()) {
            return new ConversionPlan(Kind.REMUX, copyAudio, probe.videoCodec().orElse("").equals("hevc"));
        }
        return new ConversionPlan(Kind.TRANSCODE, copyAudio, false);
    }

    /** What to try when this plan's command failed. */
    public ConversionPlan tolerant() {
        return new ConversionPlan(Kind.TOLERANT, false, false);
    }

    /** The complete ffmpeg command line for one output file. */
    public List<String> command(Path ffmpeg, Path source, Path output) {
        List<String> command = input(ffmpeg, List.of("-i", source.toString()));
        command.addAll(streams(false));
        command.addAll(List.of("-movflags", "+faststart", "-f", "mp4", output.toString()));
        return command;
    }

    /**
     * One encode with two results, run in a working folder of its own: an HLS
     * stream a television can play while the encode is still going
     * ({@value #LIVE_PLAYLIST} and its segments, with the video and the first
     * audio track), and the finished file with every track
     * ({@value #LIVE_OUTPUT}). Each text subtitle track is written beside them
     * as WebVTT, under the names given.
     *
     * @param subtitleOutputs for each text subtitle track to keep, its
     *                        position among the subtitle tracks and the file
     *                        name to write it to
     */
    public List<String> liveCommand(Path ffmpeg, Path source, List<SubtitleOutput> subtitleOutputs) {
        return live(input(ffmpeg, List.of("-i", source.toString())), subtitleOutputs);
    }

    /**
     * The live command for a film in parts, read one after another as one
     * film: {@code partsList} is ffmpeg's concat list, as {@link #partsList}
     * writes it.
     */
    public List<String> joiningLiveCommand(Path ffmpeg, Path partsList, List<SubtitleOutput> subtitleOutputs) {
        return live(input(ffmpeg, List.of("-f", "concat", "-safe", "0", "-i", partsList.toString())), subtitleOutputs);
    }

    /** ffmpeg's concat list of a film's parts, in their order. */
    public static String partsList(List<Path> parts) {
        StringBuilder list = new StringBuilder("ffconcat version 1.0\n");
        for (Path part : parts) {
            // Quoted, a quote in the name closed, escaped and opened again.
            list.append("file '").append(part.toAbsolutePath().toString().replace("'", "'\\''")).append("'\n");
        }
        return list.toString();
    }

    private List<String> live(List<String> command, List<SubtitleOutput> subtitleOutputs) {
        command.addAll(List.of("-progress", LIVE_PROGRESS));
        command.addAll(streams(true));
        command.addAll(List.of("-f", "tee",
                // The quotes are tee's own, escaped so its option parser keeps
                // the colons in the stream selection.
                "[f=hls:select=\\'v:0,a:0\\':hls_time=" + SEGMENT_SECONDS + ":hls_playlist_type=event:hls_segment_type=fmp4"
                        + ":hls_fmp4_init_filename=init.mp4:hls_segment_filename=seg%05d.m4s]" + LIVE_PLAYLIST
                        + "|[f=mp4:movflags=+faststart]" + LIVE_OUTPUT));
        for (SubtitleOutput subtitle : subtitleOutputs) {
            command.addAll(List.of("-map", "0:s:" + subtitle.index(), "-c:s", "webvtt", subtitle.fileName()));
        }
        return command;
    }

    /** A subtitle track to write as WebVTT, and the file to write it to. */
    public record SubtitleOutput(int index, String fileName) {
    }

    private List<String> input(Path ffmpeg, List<String> source) {
        List<String> command = new ArrayList<>();
        command.add(ffmpeg.toString());
        command.addAll(List.of("-hide_banner", "-nostdin", "-y"));
        if (kind == Kind.TOLERANT) {
            command.addAll(List.of("-err_detect", "ignore_err", "-fflags", "+genpts+discardcorrupt"));
        } else {
            command.addAll(List.of("-fflags", "+genpts"));
        }
        command.addAll(source);
        return command;
    }

    /**
     * The first video stream and every audio track, and what to do with each.
     *
     * @param tee whether the output is ffmpeg's tee muxer, which cannot tell
     *            the encoders that its outputs want codec headers up front
     */
    private List<String> streams(boolean tee) {
        List<String> arguments = new ArrayList<>(List.of("-map", "0:v:0", "-map", "0:a?"));
        switch (kind) {
            case REMUX -> {
                // The MP4 sample-entry name, always: a stream copied out of
                // MPEG-TS (.mts, .m2ts) keeps that container's tag, which an
                // MP4 refuses. hvc1 is the name televisions and Apple players
                // expect for HEVC.
                arguments.addAll(List.of("-c:v", "copy", "-tag:v", hevc ? "hvc1" : "avc1"));
            }
            case TRANSCODE -> arguments.addAll(List.of(
                    "-vf", "format=nv12", "-c:v", "h264_qsv", "-preset", "medium", "-global_quality", "22"));
            case TOLERANT -> arguments.addAll(List.of(
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "21", "-pix_fmt", "yuv420p"));
        }
        if (tee && kind != Kind.REMUX) {
            // A keyframe at every segment boundary, so the stream's segments
            // are as short as asked and playing starts sooner.
            arguments.addAll(List.of("-force_key_frames", "expr:gte(t,n_forced*" + SEGMENT_SECONDS + ")"));
            if (kind == Kind.TRANSCODE) {
                arguments.addAll(List.of("-forced_idr", "1"));
            }
            arguments.addAll(List.of("-flags:v", "+global_header"));
        }
        if (copyAudio) {
            arguments.addAll(List.of("-c:a", "copy"));
        } else {
            arguments.addAll(List.of("-c:a", "aac", "-b:a", "160k", "-ac", "2"));
            if (tee) {
                arguments.addAll(List.of("-flags:a", "+global_header"));
            }
        }
        return arguments;
    }

    /** One line for a person: what will happen to the picture and the sound. */
    public String describe(MediaProbe probe) {
        String video = probe.videoCodec().orElse("no video");
        String picture = switch (kind) {
            case REMUX -> "remux: video " + video + " copied";
            case TRANSCODE -> "transcode: video " + video + " -> h264 (QuickSync)";
            case TOLERANT -> "tolerant transcode: video " + video + " -> h264 (software)";
        };
        List<String> audio = probe.audioCodecs();
        String sound;
        if (audio.isEmpty()) {
            sound = "no audio";
        } else if (audio.size() == 1) {
            sound = copyAudio ? "audio " + audio.getFirst() + " copied" : "audio " + audio.getFirst() + " -> aac";
        } else {
            sound = audio.size() + " audio tracks (" + String.join(", ", audio) + ")"
                    + (copyAudio ? " copied" : " -> aac");
        }
        return picture + ", " + sound;
    }
}
