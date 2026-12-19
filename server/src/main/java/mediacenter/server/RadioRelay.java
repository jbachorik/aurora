package mediacenter.server;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * A station's sound, passed on to the page as it comes, with what the
 * station says is playing taken out of it and kept for the page to show.
 *
 * <p>Stations are asked for that with {@code Icy-MetaData: 1}: those that
 * have it then put a short block of text, {@code StreamTitle='…';}, into
 * the sound every so many bytes, as {@code icy-metaint} says. A player would
 * hear it as noise, so it is taken out here. A playlist (.pls or .m3u) is
 * opened for the first stream it names. The request is plain HTTP/1.0 over
 * a socket, as the oldest stations answer {@code ICY 200 OK}, which no HTTP
 * client takes; addresses with {@code https} are checked as a browser does.
 */
final class RadioRelay {

    /** How long a station may take to answer, and to send more. */
    static final Duration WAIT = Duration.ofSeconds(15);
    /** How long a title is shown after the station last said it: a station that stops saying, stops. */
    static final Duration TITLE_KEPT = Duration.ofMinutes(15);

    private static final int MOST_REDIRECTS = 5;
    private static final int MOST_PLAYLISTS = 2;
    private static final int LONGEST_PLAYLIST = 64 * 1024;
    private static final int LONGEST_HEADER_LINE = 8 * 1024;
    private static final Pattern STREAM_TITLE = Pattern.compile("StreamTitle='(.*?)';", Pattern.DOTALL);
    private static final Pattern PLAYLIST_ADDRESS = Pattern.compile("(?im)^(?:File\\d+=)?\\s*(https?://\\S+)\\s*$");

    /** What a station said was playing, and when. */
    private record Said(String title, Instant at) {
    }

    /** A station's answer: its headers, by lower-case name, and the sound after them. */
    record Answer(Map<String, String> headers, InputStream body, Socket socket) implements AutoCloseable {

        Optional<String> header(String name) {
            return Optional.ofNullable(headers.get(name));
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private final Clock clock;
    private final Map<String, Said> said = new ConcurrentHashMap<>();

    RadioRelay(Clock clock) {
        this.clock = clock;
    }

    /** What the station says is playing now; empty where it says nothing, or has not lately. */
    Optional<String> playing(String stationId) {
        Said last = said.get(stationId);
        if (last == null || last.at().plus(TITLE_KEPT).isBefore(clock.instant())) {
            return Optional.empty();
        }
        return Optional.of(last.title());
    }

    /**
     * Connects to the station, opening a playlist for the stream it names.
     *
     * @throws IOException where the station cannot be reached or does not answer with sound
     */
    Answer open(String address) throws IOException {
        String at = address;
        for (int playlists = 0; ; playlists++) {
            Answer answer = connect(at);
            String type = answer.header("content-type").orElse("").toLowerCase(Locale.ROOT);
            String path = URI.create(at).getPath() == null ? "" : URI.create(at).getPath().toLowerCase(Locale.ROOT);
            boolean playlist = type.contains("scpls") || type.contains("mpegurl") || type.startsWith("text/")
                    || path.endsWith(".pls") || path.endsWith(".m3u");
            if (!playlist) {
                return answer;
            }
            String text;
            try (answer) {
                text = new String(answer.body().readNBytes(LONGEST_PLAYLIST), StandardCharsets.UTF_8);
            }
            if (text.contains("#EXT-X-")) {
                throw new IOException("The station streams in HLS parts, which are not passed on");
            }
            Matcher first = PLAYLIST_ADDRESS.matcher(text);
            if (playlists >= MOST_PLAYLISTS || !first.find()) {
                throw new IOException("The station's playlist names no stream");
            }
            at = first.group(1);
        }
    }

    /**
     * Passes the station's sound on as it comes, what it says is playing taken
     * out, until the page stops listening or the station stops sending.
     */
    void relay(String stationId, Answer answer, OutputStream page) throws IOException {
        int every = answer.header("icy-metaint").flatMap(RadioRelay::number).orElse(0);
        InputStream sound = answer.body();
        byte[] buffer = new byte[16 * 1024];
        if (every <= 0) {
            sound.transferTo(page);
            return;
        }
        while (true) {
            int left = every;
            while (left > 0) {
                int read = sound.read(buffer, 0, Math.min(buffer.length, left));
                if (read < 0) {
                    return;
                }
                page.write(buffer, 0, read);
                left -= read;
            }
            page.flush();
            int length = sound.read();
            if (length < 0) {
                return;
            }
            byte[] text = sound.readNBytes(length * 16);
            if (text.length < length * 16) {
                return;
            }
            title(text).ifPresent(title -> said.put(stationId, new Said(title, clock.instant())));
        }
    }

    /** The title in a block of what is playing; none where it is empty. */
    static Optional<String> title(byte[] block) {
        Matcher matcher = STREAM_TITLE.matcher(decoded(block));
        if (!matcher.find()) {
            return Optional.empty();
        }
        String title = matcher.group(1).replace('\0', ' ').strip();
        return title.isEmpty() || title.equals("-") ? Optional.empty() : Optional.of(title);
    }

    /** Most stations write UTF-8; the rest Latin-1, which any bytes read as. */
    private static String decoded(byte[] block) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(block)).toString();
        } catch (CharacterCodingException e) {
            return new String(block, StandardCharsets.ISO_8859_1);
        }
    }

    private static Answer connect(String address) throws IOException {
        URI uri = URI.create(address);
        for (int redirects = 0; ; redirects++) {
            Answer answer = request(uri);
            int status = status(answer);
            if (status >= 300 && status < 400 && answer.header("location").isPresent()) {
                answer.close();
                if (redirects >= MOST_REDIRECTS) {
                    throw new IOException("The station sends its listeners round in circles");
                }
                uri = uri.resolve(answer.header("location").get());
                continue;
            }
            if (status != 200) {
                answer.close();
                throw new IOException("The station answered " + status);
            }
            return answer;
        }
    }

    private static int status(Answer answer) {
        return answer.header(":status").flatMap(RadioRelay::number).orElse(0);
    }

    private static Answer request(URI uri) throws IOException {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https") || uri.getHost() == null) {
            throw new IOException("Not a station's address: " + uri);
        }
        boolean secure = scheme.equals("https");
        int port = uri.getPort() > 0 ? uri.getPort() : secure ? 443 : 80;
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(uri.getHost(), port), (int) WAIT.toMillis());
            socket.setSoTimeout((int) WAIT.toMillis());
            if (secure) {
                SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(socket, uri.getHost(), port, true);
                SSLParameters parameters = tls.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                socket = tls;
            }
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
            String host = uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + path + query + " HTTP/1.0\r\nHost: " + host
                    + "\r\nUser-Agent: Aurora media center\r\nIcy-MetaData: 1\r\nAccept: */*\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = new BufferedInputStream(socket.getInputStream());
            Map<String, String> headers = new LinkedHashMap<>();
            String statusLine = line(in);
            // "HTTP/1.1 200 OK", or the oldest stations' "ICY 200 OK".
            String[] parts = statusLine.split(" ", 3);
            if (parts.length < 2 || !(parts[0].startsWith("HTTP/") || parts[0].equals("ICY"))) {
                throw new IOException("The station did not answer as a station does");
            }
            headers.put(":status", parts[1]);
            for (String header = line(in); !header.isEmpty(); header = line(in)) {
                int colon = header.indexOf(':');
                if (colon > 0) {
                    headers.putIfAbsent(header.substring(0, colon).strip().toLowerCase(Locale.ROOT),
                            header.substring(colon + 1).strip());
                }
            }
            return new Answer(headers, in, socket);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
        }
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int next = in.read();
            if (next < 0) {
                throw new EOFException("The station stopped answering");
            }
            if (next == '\n') {
                break;
            }
            if (next != '\r') {
                line.write(next);
            }
            if (line.size() > LONGEST_HEADER_LINE) {
                throw new IOException("The station's answer does not end");
            }
        }
        return line.toString(StandardCharsets.ISO_8859_1);
    }

    private static Optional<Integer> number(String text) {
        try {
            return Optional.of(Integer.parseInt(text.strip()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
