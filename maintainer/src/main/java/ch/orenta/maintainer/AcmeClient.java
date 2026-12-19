package ch.orenta.maintainer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A small ACME client (RFC 8555) for one certificate with the HTTP-01 challenge. The maintainer makes both keys
 * itself: the account key and the key of the certificate; only the public parts and signatures leave it. The
 * challenge is answered by {@link ChallengeServer}; this class only speaks to the ACME server.
 */
final class AcmeClient {

    /** HTTP towards the ACME server; a test replaces it. */
    interface Http {
        Response send(String method, String url, String joseBody) throws IOException;
    }

    record Response(int status, Map<String, String> headers, String body) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    interface Publisher {
        /** Makes {@code keyAuthorization} available at {@code /.well-known/acme-challenge/<token>}. */
        void publish(String token, String keyAuthorization);
    }

    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final Http http;
    private final String directoryUrl;
    private final Sleeper sleeper;
    private Map<String, Object> directory;
    private String nonce;

    AcmeClient(Http http, String directoryUrl, Sleeper sleeper) {
        this.http = http;
        this.directoryUrl = directoryUrl;
        this.sleeper = sleeper;
    }

    /** Runs the whole order and returns the certificate chain as PEM. */
    @SuppressWarnings("unchecked")
    String issue(KeyPair account, KeyPair certKey, String dnsName, String contact, Publisher publisher)
            throws IOException, GeneralSecurityException, InterruptedException {
        directory = Json.parseObject(expect(http.send("GET", directoryUrl, null), "directory", 200).body());

        Map<String, Object> newAccount = new LinkedHashMap<>();
        newAccount.put("termsOfServiceAgreed", true);
        if (contact != null) {
            newAccount.put("contact", List.of(contact));
        }
        Response acc = post(account, null, url("newAccount"), newAccount);
        expect(acc, "newAccount", 200, 201);
        String kid = acc.header("location");
        if (kid == null) {
            throw new IOException("newAccount: no account location");
        }

        Response order = expect(post(account, kid, url("newOrder"),
                Map.of("identifiers", List.of(Map.of("type", "dns", "value", dnsName)))), "newOrder", 201);
        String orderUrl = order.header("location");
        Map<String, Object> o = Json.parseObject(order.body());
        List<Object> authorizations = (List<Object>) o.get("authorizations");
        String finalizeUrl = String.valueOf(o.get("finalize"));

        for (Object authUrl : authorizations) {
            Map<String, Object> auth = Json.parseObject(expect(post(account, kid, (String) authUrl, null), "authorization", 200).body());
            if ("valid".equals(auth.get("status"))) {
                continue;
            }
            Map<String, Object> challenge = null;
            for (Object c : (List<Object>) auth.get("challenges")) {
                if (c instanceof Map<?, ?> m && "http-01".equals(m.get("type"))) {
                    challenge = (Map<String, Object>) m;
                }
            }
            if (challenge == null) {
                throw new IOException("authorization offers no http-01 challenge");
            }
            String token = String.valueOf(challenge.get("token"));
            if (!token.matches("[A-Za-z0-9_-]{16,128}")) {
                throw new IOException("challenge token has an unexpected form");
            }
            publisher.publish(token, token + "." + Jws.thumbprint((ECPublicKey) account.getPublic()));
            expect(post(account, kid, String.valueOf(challenge.get("url")), Map.of()), "challenge", 200);
            waitFor(account, kid, (String) authUrl, "authorization");
        }

        String csr = Jws.b64(Csr.build(certKey, dnsName));
        expect(post(account, kid, finalizeUrl, Map.of("csr", csr)), "finalize", 200);
        Map<String, Object> done = waitFor(account, kid, orderUrl, "order");
        Response cert = expect(post(account, kid, String.valueOf(done.get("certificate")), null), "certificate", 200);
        if (!cert.body().startsWith("-----BEGIN CERTIFICATE-----")) {
            throw new IOException("certificate: not PEM");
        }
        return cert.body();
    }

    /** Polls an authorization or order until it is valid; invalid or too long is an error. */
    private Map<String, Object> waitFor(KeyPair account, String kid, String url, String what)
            throws IOException, GeneralSecurityException, InterruptedException {
        for (int i = 0; i < 30; i++) {
            Map<String, Object> m = Json.parseObject(expect(post(account, kid, url, null), what, 200).body());
            Object status = m.get("status");
            if ("valid".equals(status)) {
                return m;
            }
            if ("invalid".equals(status)) {
                throw new IOException(what + " invalid: " + shorten(Json.write(m)));
            }
            sleeper.sleep(2_000);
        }
        throw new IOException(what + " not valid after 60 seconds");
    }

    private Response post(KeyPair account, String kid, String url, Map<String, ?> payload)
            throws IOException, GeneralSecurityException {
        for (int attempt = 0; attempt < 2; attempt++) {
            if (nonce == null) {
                Response r = http.send("HEAD", url("newNonce"), null);
                nonce = r.header("replay-nonce");
                if (nonce == null) {
                    throw new IOException("newNonce: no Replay-Nonce");
                }
            }
            Response r = http.send("POST", url, Jws.sign(account, kid, nonce, url, payload));
            nonce = r.header("replay-nonce");
            if (r.status() == 400 && r.body().contains("urn:ietf:params:acme:error:badNonce")) {
                continue;
            }
            return r;
        }
        throw new IOException("ACME server refused the nonce twice");
    }

    private String url(String name) throws IOException {
        Object u = directory.get(name);
        if (!(u instanceof String s) || !s.startsWith("https://")) {
            throw new IOException("directory has no https URL for " + name);
        }
        return s;
    }

    private static Response expect(Response r, String what, int... ok) throws IOException {
        for (int code : ok) {
            if (r.status() == code) {
                return r;
            }
        }
        throw new IOException(what + ": HTTP " + r.status() + " " + shorten(r.body()));
    }

    private static String shorten(String s) {
        String t = s == null ? "" : s.strip();
        return t.length() > 300 ? t.substring(0, 300) : t;
    }

    /**
     * The real HTTP over the JDK client; only to https URLs given by the directory. The image is FROM scratch and
     * has no CA files on purpose: the Native Image build embeds the TrustStore at build time, so the JDK client
     * still verifies the ACME server's certificate.
     */
    static Http jdkHttp() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        return (method, url, body) -> {
            if (!url.startsWith("https://")) {
                throw new IOException("ACME only over https");
            }
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "orenta-maintainer");
            switch (method) {
                case "GET" -> b.GET();
                case "HEAD" -> b.method("HEAD", HttpRequest.BodyPublishers.noBody());
                case "POST" -> b.header("Content-Type", "application/jose+json")
                        .POST(HttpRequest.BodyPublishers.ofString(body));
                default -> throw new IOException("method " + method);
            }
            try {
                HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
                Map<String, String> headers = new LinkedHashMap<>();
                r.headers().map().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), v.isEmpty() ? "" : v.get(0)));
                return new Response(r.statusCode(), headers, r.body() == null ? "" : r.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        };
    }
}
