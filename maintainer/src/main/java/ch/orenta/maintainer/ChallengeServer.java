package ch.orenta.maintainer;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Answers the HTTP-01 challenge while a certificate is issued, and nothing else: only GET on
 * {@code /.well-known/acme-challenge/<token>} for tokens published right now. It runs only for the minutes of the
 * certificate window (E71); outside it the maintainer listens on no port.
 */
final class ChallengeServer implements AutoCloseable, AcmeClient.Publisher {

    static final String PREFIX = "/.well-known/acme-challenge/";

    private final Map<String, String> tokens = new ConcurrentHashMap<>();
    private final HttpServer server;

    ChallengeServer(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 8);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String answer = null;
                if ("GET".equals(exchange.getRequestMethod()) && path.startsWith(PREFIX)) {
                    answer = tokens.get(path.substring(PREFIX.length()));
                }
                byte[] body = (answer == null ? "" : answer).getBytes(StandardCharsets.US_ASCII);
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                exchange.sendResponseHeaders(answer == null ? 404 : 200, answer == null ? -1 : body.length);
                if (answer != null) {
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                }
            }
        });
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void publish(String token, String keyAuthorization) {
        tokens.put(token, keyAuthorization);
    }

    @Override
    public void close() {
        tokens.clear();
        server.stop(0);
    }
}
