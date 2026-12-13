package mediacenter.scrape;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;


/**
 * Fetches a scraped title's poster — but never over artwork already there,
 * whoever put it there: a cover the user chose beats a scraped one. Series
 * and films share this, because a poster is a poster.
 *
 * <p>Ordinarily written as {@code poster.jpg} (or {@code .png}, after the
 * source) into the title's own folder, which is the first name
 * {@link ArtworkResolver} looks for — so a downloaded poster appears on the
 * shelf with no further wiring. A film sharing its folder with others — a
 * trilogy nobody split apart — instead gets its poster beside its own video,
 * named after it, which {@link ArtworkResolver#resolveForFile} already knows
 * to look for.
 */
final class PosterDownloader {

    private static final Logger LOG = Logger.getLogger(PosterDownloader.class.getName());

    private final ScrapeLocations locations;

    PosterDownloader() {
        this(ScrapeLocations.besideMedia());
    }

    PosterDownloader(ScrapeLocations locations) {
        this.locations = locations;
    }

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** Downloads the poster into the folder unless it already shows a cover. */
    void downloadIfMissing(Path folder, String posterUrl) {
        locations.posterTarget(folder, extensionOf(posterUrl)).ifPresent(target -> download(target, posterUrl));
    }

    /** Downloads one video's own poster unless it already has a sidecar image. */
    void downloadIfMissingForVideo(Path videoFile, String posterUrl) {
        locations.videoPosterTarget(videoFile, extensionOf(posterUrl)).ifPresent(target -> download(target, posterUrl));
    }

    private static String extensionOf(String posterUrl) {
        return posterUrl.toLowerCase(Locale.ROOT).endsWith(".png") ? "png" : "jpg";
    }

    private void download(Path target, String posterUrl) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(posterUrl))
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200 || response.body().length == 0) {
                LOG.log(Level.INFO, () -> "Poster download answered HTTP " + response.statusCode()
                        + " for " + posterUrl);
                return;
            }
            Files.write(target, response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            // The metadata is already saved; a poster that would not download
            // is retried the day the user deletes the metadata file, and the
            // tile falls back to its generated placeholder meanwhile.
            LOG.log(Level.INFO, e, () -> "Could not download the poster for " + target);
        }
    }
}
