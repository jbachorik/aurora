package mediacenter.server;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;

import mediacenter.media.ExifOrientation;

/**
 * Makes a photograph small enough for the television: the right way up, no
 * larger than its screen, as a JPEG. Java reads what it can; ffmpeg reads the
 * rest, as a telephone's HEIC. The original is only read.
 */
final class PhotoResizer {

    private static final Logger LOG = Logger.getLogger(PhotoResizer.class.getName());

    /** Good enough on a television, a fraction of the original's size. */
    static final float QUALITY = 0.85f;

    /**
     * Photographs decoded at once: a camera's picture takes a hundred
     * megabytes while it is, and a slideshow asks for a few ahead.
     */
    private static final int AT_ONCE = 3;

    private static final Duration FFMPEG_TIMEOUT = Duration.ofSeconds(60);

    /**
     * Whether this is the native executable, whose Java imaging is not
     * whole (AWT's toolkit is missing): there ffmpeg does it all.
     */
    static final boolean NATIVE = System.getProperty("org.graalvm.nativeimage.imagecode") != null;

    private final Supplier<Optional<Path>> ffmpeg;
    private final Semaphore decoding = new Semaphore(AT_ONCE);

    PhotoResizer(Supplier<Optional<Path>> ffmpeg) {
        this.ffmpeg = ffmpeg;
    }

    /** The photograph as a JPEG fitting within the size, or empty when it cannot be read. */
    Optional<byte[]> resize(Path photo, int maxWidth, int maxHeight) {
        return resize(photo, maxWidth, maxHeight, 0);
    }

    /**
     * The photograph as a JPEG fitting within the size, or empty when it cannot be read.
     *
     * @param turn degrees clockwise it is turned besides what its EXIF says: 0, 90, 180 or 270
     */
    Optional<byte[]> resize(Path photo, int maxWidth, int maxHeight, int turn) {
        try {
            decoding.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        try {
            Optional<byte[]> made = NATIVE
                    || PhotoFormats.THROUGH_FFMPEG.contains(PhotoFormats.extension(photo.toString()))
                    ? Optional.empty()
                    : withJava(photo, maxWidth, maxHeight, turn);
            return made.isPresent() ? made : withFfmpeg(photo, maxWidth, maxHeight, turn);
        } finally {
            decoding.release();
        }
    }

    private static Optional<byte[]> withJava(Path photo, int maxWidth, int maxHeight, int turn) {
        try (ImageInputStream input = ImageIO.createImageInputStream(photo.toFile())) {
            if (input == null) {
                return Optional.empty();
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                return Optional.empty();
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int degrees = (ExifOrientation.degreesFor(photo) + turn) % 360;
                boolean sideways = degrees == 90 || degrees == 270;
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                // Fitted as it will stand, after turning.
                int fitWidth = sideways ? maxHeight : maxWidth;
                int fitHeight = sideways ? maxWidth : maxHeight;
                ImageReadParam param = reader.getDefaultReadParam();
                // Every n-th pixel only, where the picture is n times the
                // screen or more: far quicker, and still at least the screen.
                int step = Math.max(1, Math.min(width / fitWidth, height / fitHeight));
                if (step > 1) {
                    param.setSourceSubsampling(step, step, 0, 0);
                }
                BufferedImage read = reader.read(0, param);
                return Optional.of(jpeg(fitted(read, degrees, maxWidth, maxHeight)));
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            LOG.log(Level.FINE, e, () -> "Java could not read " + photo);
            return Optional.empty();
        }
    }

    /** The picture turned upright and scaled down to fit, on white where it was see-through. */
    static BufferedImage fitted(BufferedImage source, int degrees, int maxWidth, int maxHeight) {
        boolean sideways = degrees == 90 || degrees == 270;
        int uprightWidth = sideways ? source.getHeight() : source.getWidth();
        int uprightHeight = sideways ? source.getWidth() : source.getHeight();
        double scale = Math.min(1.0, Math.min((double) maxWidth / uprightWidth, (double) maxHeight / uprightHeight));
        int width = Math.max(1, (int) Math.round(uprightWidth * scale));
        int height = Math.max(1, (int) Math.round(uprightHeight * scale));
        BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, width, height);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            AffineTransform transform = new AffineTransform();
            transform.translate(width / 2.0, height / 2.0);
            transform.rotate(Math.toRadians(degrees));
            transform.scale(scale, scale);
            transform.translate(-source.getWidth() / 2.0, -source.getHeight() / 2.0);
            graphics.drawImage(source, transform, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    static byte[] jpeg(BufferedImage image) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(QUALITY);
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    /** The filter turning a picture clockwise by so many degrees, followed by a comma; nothing for none. */
    static String turning(int degrees) {
        return switch (degrees) {
            case 90 -> "transpose=clock,";
            case 180 -> "hflip,vflip,";
            case 270 -> "transpose=cclock,";
            default -> "";
        };
    }

    /** Whether grids can be made: ffmpeg is there. */
    boolean makesGrids() {
        return ffmpeg.get().isPresent();
    }

    /** How big each copy is in a grid of four. */
    static final int GRID_CELL = 400;

    /**
     * Four copies of a picture, given as a JPEG, in a 2x2 grid: each turned
     * clockwise by its number of degrees, left to right, top to bottom.
     * Made by ffmpeg, which the native executable has where Java imaging is
     * missing; empty without it.
     */
    Optional<byte[]> grid(byte[] jpeg, List<Integer> turns) {
        Optional<Path> tool = ffmpeg.get();
        if (tool.isEmpty() || turns.size() != 4) {
            return Optional.empty();
        }
        StringBuilder graph = new StringBuilder("[0]split=4[i0][i1][i2][i3];");
        for (int i = 0; i < 4; i++) {
            graph.append(String.format(Locale.ROOT,
                    "[i%d]%sscale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:(ow-iw)/2:(oh-ih)/2[t%d];",
                    i, turning(turns.get(i)), GRID_CELL, GRID_CELL, GRID_CELL, GRID_CELL, i));
        }
        graph.append("[t0][t1][t2][t3]xstack=inputs=4:layout=0_0|w0_0|0_h0|w0_h0");
        return run(List.of(tool.get().toString(), "-v", "error", "-f", "image2pipe", "-vcodec", "mjpeg",
                "-i", "pipe:0", "-frames:v", "1", "-filter_complex", graph.toString(), "-q:v", "3",
                "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1"), jpeg, "a grid of four");
    }

    private Optional<byte[]> withFfmpeg(Path photo, int maxWidth, int maxHeight, int turn) {
        Optional<Path> tool = ffmpeg.get();
        if (tool.isEmpty()) {
            return Optional.empty();
        }
        String scale = turning(turn) + String.format(Locale.ROOT,
                // Only ever smaller, as the Java way: a small picture keeps its size.
                "scale=w='min(iw,%d)':h='min(ih,%d)':force_original_aspect_ratio=decrease:force_divisible_by=2",
                maxWidth, maxHeight);
        List<String> arguments = new ArrayList<>(List.of(tool.get().toString(), "-v", "error", "-nostdin"));
        if (ExifOrientation.isJpeg(photo)) {
            // Read whole, as one picture: left to itself ffmpeg reads a JPEG as a stream, cut at the markers of
            // the pictures inside it (a thumbnail, a phone's HDR gain map), and the photograph's last rows,
            // cut off, come out green.
            arguments.addAll(List.of("-f", "image2"));
        }
        // A filter graph, not -vf: a HEIF photograph's tiles are put together (and turned upright) by a graph
        // of ffmpeg's own, which takes no simple filter after it; unlabelled, this one follows it, and any
        // other picture.
        arguments.addAll(List.of("-i", photo.toString(), "-frames:v", "1", "-filter_complex", scale, "-q:v", "3",
                "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1"));
        return run(arguments, null, photo.toString());
    }

    /** What ffmpeg writes, given what it reads (nothing when null); empty when it fails. */
    private static Optional<byte[]> run(List<String> arguments, byte[] input, String what) {
        ProcessBuilder command = new ProcessBuilder(arguments).redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process;
        try {
            process = command.start();
        } catch (IOException e) {
            return Optional.empty();
        }
        Thread.ofVirtual().start(() -> {
            try (var stdin = process.getOutputStream()) {
                if (input != null) {
                    stdin.write(input);
                }
            } catch (IOException ignored) {
                // ffmpeg stopped reading: its exit says how it went.
            }
        });
        CompletableFuture<byte[]> output = CompletableFuture.supplyAsync(() -> {
            try (InputStream stream = process.getInputStream()) {
                return stream.readAllBytes();
            } catch (IOException e) {
                return new byte[0];
            }
        }, runnable -> Thread.ofVirtual().start(runnable));
        try {
            if (!process.waitFor(FFMPEG_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return Optional.empty();
            }
            byte[] picture = output.get(5, TimeUnit.SECONDS);
            if (process.exitValue() != 0 || picture.length == 0) {
                LOG.info(() -> "ffmpeg could not make " + what);
                return Optional.empty();
            }
            return Optional.of(picture);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            process.destroyForcibly();
            return Optional.empty();
        }
    }
}
