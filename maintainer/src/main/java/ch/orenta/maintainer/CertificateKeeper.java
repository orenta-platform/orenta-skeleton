package ch.orenta.maintainer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Keeps the certificate of the maintenance port valid (E71). While Traefik is healthy and the certificate is due
 * (missing, older than {@code renew_days}, or less than {@code min_valid_days} left, or its answers to the five
 * questions of R46 differ from the manifest) the leader opens the certificate window:
 * it attaches itself to the network named in the manifest, writes a route on time for the challenge path into
 * Traefik's folder, answers the HTTP-01 challenge, stores key and certificate, and removes the route and detaches
 * again in every case. A failure waits six hours before the next try, so the ACME server is not pressed.
 * Keys are made here and stored with mode 0600; they never leave the maintainer.
 */
final class CertificateKeeper {

    static final String ROUTE_FILE = Manifest.OWN_PREFIX + "acme.yml";
    static final Duration BACKOFF = Duration.ofHours(6);
    static final String ANSWERS_SUFFIX = ".answers.json";

    /** Time Traefik needs to pick up the route file through its file provider before the CA is told to validate. */
    static final long ROUTE_SETTLE_MILLIS = 10_000;

    record Outcome(String state, String notAfter, String problem) {
    }

    interface ServerFactory {
        ChallengeServer open(int port) throws IOException;
    }

    private final Path dir;
    private final Map<String, Path> areas;
    private final NetworkWindows windows;
    private final ContainerEngine docker;
    private final String self;
    private final AcmeClient.Http http;
    private final ServerFactory servers;
    private final AcmeClient.Sleeper sleeper;
    private final Clock clock;
    private final Journal journal;
    private boolean notInFrameJournaled;

    CertificateKeeper(Path dir, Map<String, Path> areas, NetworkWindows windows, ContainerEngine docker, String self,
                      AcmeClient.Http http, ServerFactory servers, AcmeClient.Sleeper sleeper, Clock clock, Journal journal) {
        this.dir = dir;
        this.areas = Map.copyOf(areas);
        this.windows = windows;
        this.docker = docker;
        this.self = self;
        this.http = http;
        this.servers = servers;
        this.sleeper = sleeper;
        this.clock = clock;
        this.journal = journal;
    }

    /** The current certificate of the name, if there is a readable one. */
    Optional<X509Certificate> current(String name) {
        Path crt = dir.resolve(name + ".crt");
        if (!Files.isRegularFile(crt)) {
            return Optional.empty();
        }
        try {
            CertificateFactory f = CertificateFactory.getInstance("X.509");
            return Optional.of((X509Certificate) f.generateCertificate(new ByteArrayInputStream(Files.readAllBytes(crt))));
        } catch (IOException | GeneralSecurityException e) {
            return Optional.empty();
        }
    }

    boolean due(Manifest.Certificate c, Optional<X509Certificate> cert) {
        return dueReason(c, cert).isPresent();
    }

    /**
     * Why the certificate is due, or empty if nothing is to be done (R70, E68). The answers kept next to the
     * certificate are checked first against the frame (what, with whom), then the time (when).
     */
    Optional<String> dueReason(Manifest.Certificate c, Optional<X509Certificate> cert) {
        if (cert.isEmpty()) {
            return Optional.of("no certificate for " + c.name());
        }
        Optional<Map<String, Object>> answers = answers(c.name());
        if (answers.isEmpty()) {
            return Optional.of("answers file " + c.name() + ANSWERS_SUFFIX + " is missing or unreadable");
        }
        if (!sha256(dir.resolve(c.name() + ".crt")).equals(answers.get().get("crt_sha256"))) {
            return Optional.of("answers file " + c.name() + ANSWERS_SUFFIX + " does not belong to the current certificate");
        }
        if (!c.name().equals(answers.get().get("was"))) {
            return Optional.of("name changed: certificate was made for " + answers.get().get("was") + ", frame says " + c.name());
        }
        if (!c.acmeDirectory().equals(answers.get().get("mit_wem"))) {
            return Optional.of("acme_directory changed: certificate was issued through " + answers.get().get("mit_wem")
                    + ", frame says " + c.acmeDirectory());
        }
        Instant now = clock.instant();
        Instant notBefore = cert.get().getNotBefore().toInstant();
        Instant notAfter = cert.get().getNotAfter().toInstant();
        if (!now.isBefore(notBefore.plus(Duration.ofDays(c.renewDays())))) {
            return Optional.of("older than renew_days " + c.renewDays());
        }
        if (now.plus(Duration.ofDays(c.minValidDays())).isAfter(notAfter)) {
            return Optional.of("less than min_valid_days " + c.minValidDays() + " left");
        }
        return Optional.empty();
    }

    /** The answers the certificate holds (R70), if the file is there and readable. */
    Optional<Map<String, Object>> answers(String name) {
        try {
            Path f = dir.resolve(name + ANSWERS_SUFFIX);
            return Files.isRegularFile(f) ? Optional.of(Json.parseObject(Files.readString(f))) : Optional.empty();
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static byte[] sha256Bytes(byte[] bytes) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** SHA-256 of a file in hex, or an empty string if it cannot be read. */
    static String sha256(Path file) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(file)));
        } catch (IOException | GeneralSecurityException e) {
            return "";
        }
    }

    private String answersJson(Manifest manifest, Manifest.Certificate c, X509Certificate fresh, String chain) {
        Map<String, Object> where = new LinkedHashMap<>();
        where.put("ablage", dir.toString());
        where.put("route_area", c.routeArea());
        Map<String, Object> when = new LinkedHashMap<>();
        when.put("not_before", fresh.getNotBefore().toInstant().toString());
        when.put("not_after", fresh.getNotAfter().toInstant().toString());
        Map<String, Object> by = new LinkedHashMap<>();
        by.put("manifest_version", manifest.version());
        by.put("werkzeug", "infra-maintainer");
        by.put("werkzeug_version", Main.VERSION);
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("was", c.name());
        a.put("mit_wem", c.acmeDirectory());
        a.put("wo", where);
        a.put("wann", when);
        a.put("wodurch", by);
        // ties the answers to the certificate they were made for, so that a crash cannot leave them next to another one
        a.put("crt_sha256", java.util.HexFormat.of().formatHex(sha256Bytes(chain.getBytes(StandardCharsets.US_ASCII))));
        return Json.writePretty(a);
    }

    Outcome maybeRenew(Manifest manifest, String actor) {
        Manifest.Certificate c = manifest.maintenance().certificate();
        if (c == null) {
            return new Outcome("none", null, null);
        }
        notInFrameJournaled = false;
        completePending(c.name());
        Optional<X509Certificate> cert = current(c.name());
        String notAfter = cert.map(x -> x.getNotAfter().toInstant().toString()).orElse(null);
        Optional<String> reason = dueReason(c, cert);
        if (reason.isEmpty()) {
            return new Outcome("valid", notAfter, null);
        }
        Optional<Instant> failed = lastFailure();
        if (failed.isPresent() && clock.instant().isBefore(failed.get().plus(BACKOFF))) {
            return new Outcome("waiting", notAfter, "last attempt failed at " + failed.get() + "; next try after six hours");
        }
        if (!traefikHealthy(c.traefikTarget())) {
            return new Outcome("waiting", notAfter, "Traefik is not healthy; the certificate is renewed only while it is");
        }
        Path area = areas.get(c.routeArea());
        if (area == null || !Files.isDirectory(area)) {
            return new Outcome("failed", notAfter, "no folder mounted for route area '" + c.routeArea() + "'");
        }
        journal(manifest, actor, "certificate due", c.name(), Map.of("reason", reason.get()));
        try {
            String chain = renew(manifest, actor, c, area);
            X509Certificate fresh = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(chain.getBytes(StandardCharsets.US_ASCII)));
            String until = fresh.getNotAfter().toInstant().toString();
            journal(manifest, actor, "certificate issued", c.name(), Map.of("not_after", until));
            if (cert.isPresent()) {
                // The old certificate is not revoked (R70): it is replaced, and the journal says by whom.
                journal(manifest, actor, "certificate replaced", c.name(), Map.of("not_revoked", true,
                        "old_issuer", cert.get().getIssuerX500Principal().getName(),
                        "new_issuer", fresh.getIssuerX500Principal().getName()));
            }
            Files.deleteIfExists(dir.resolve("last-failure"));
            return new Outcome("renewed", until, null);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            recordFailure();
            journal(manifest, actor, "certificate failed", c.name(), Map.of("problem", String.valueOf(e.getMessage())));
            return new Outcome("failed", notAfter, String.valueOf(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome("failed", notAfter, "interrupted");
        }
    }

    private String renew(Manifest manifest, String actor, Manifest.Certificate c, Path area)
            throws IOException, GeneralSecurityException, InterruptedException {
        Files.createDirectories(dir);
        KeyPair account = accountKey();
        KeyPair certKey = Jws.newKey();
        Path route = area.resolve(ROUTE_FILE);
        String reason = "certificate " + c.name();
        windows.open(manifest, actor, "certificate", reason);
        try (ChallengeServer server = servers.open(c.challengePort())) {
            ConfigWriter.write(route, route(c));
            journal(manifest, actor, "route on time written", c.routeArea() + "/" + ROUTE_FILE, Map.of("name", c.name()));
            sleeper.sleep(ROUTE_SETTLE_MILLIS);
            String chain = new AcmeClient(http, c.acmeDirectory(), sleeper).issue(account, certKey, c.name(), c.contact(), server);
            // Key and certificate must never fall apart as a pair. Both are written first as <name>.key.new and
            // <name>.crt.new (0600); only when both are complete are they renamed, atomically: the crt first, then
            // the key. A crash in between leaves the new crt and the key as .key.new; completePending() finishes
            // that rename at the next start, but only if the key fits the current crt. A failure while staging
            // or promoting removes the .new files that are left, unless the crt is already replaced: then the
            // .key.new stays, because it is the key that fits.
            Path key = dir.resolve(c.name() + ".key");
            Path crt = dir.resolve(c.name() + ".crt");
            Path keyNew = key.resolveSibling(key.getFileName() + ".new");
            Path crtNew = crt.resolveSibling(crt.getFileName() + ".new");
            // The answers file (R70) is the third member of the set: staged with the pair, promoted between crt
            // and key, so that a crash after the crt leaves the new answers and the key as .key.new.
            Path answers = dir.resolve(c.name() + ANSWERS_SUFFIX);
            Path answersNew = answers.resolveSibling(answers.getFileName() + ".new");
            X509Certificate fresh = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(chain.getBytes(StandardCharsets.US_ASCII)));
            boolean crtReplaced = false;
            try {
                stage(key, pem("PRIVATE KEY", certKey.getPrivate().getEncoded()));
                stage(crt, chain);
                stage(answers, answersJson(manifest, c, fresh, chain));
                promote(crtNew, crt);
                crtReplaced = true;
                promote(answersNew, answers);
                promote(keyNew, key);
            } catch (IOException | RuntimeException e) {
                List<Path> leftovers = crtReplaced ? List.of(answersNew) : List.of(keyNew, crtNew, answersNew);
                for (Path p : leftovers) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException again) {
                        e.addSuppressed(again);
                    }
                }
                throw e;
            }
            return chain;
        } finally {
            try {
                if (Files.deleteIfExists(route)) {
                    journal(manifest, actor, "route on time removed", c.routeArea() + "/" + ROUTE_FILE, Map.of("name", c.name()));
                }
            } finally {
                windows.close(manifest, actor, "certificate", reason);
            }
        }
    }

    /** The temporary route: both entry points, only the challenge path of the name, to this maintainer. */
    String route(Manifest.Certificate c) {
        String rule = "Host(`" + c.name() + "`) && PathPrefix(`" + ChallengeServer.PREFIX + "`)";
        return """
                # Route on time of the infra-maintainer for the certificate of the maintenance port (E71).
                # Exists only while the certificate is issued; removed afterwards. Do not edit.
                http:
                  routers:
                    orenta-maint-acme:
                      rule: "%1$s"
                      entryPoints: [%2$s]
                      priority: 10000
                      service: orenta-maint-acme
                    orenta-maint-acme-tls:
                      rule: "%1$s"
                      entryPoints: [%3$s]
                      priority: 10000
                      service: orenta-maint-acme
                      tls: {}
                  services:
                    orenta-maint-acme:
                      loadBalancer:
                        servers:
                          - url: "http://%4$s:%5$d"
                """.formatted(rule, c.httpEntryPoint(), c.httpsEntryPoint(), self, c.challengePort());
    }

    @SuppressWarnings("unchecked")
    private boolean traefikHealthy(String target) {
        try {
            Optional<Map<String, Object>> t = docker.inspect(target);
            if (t.isEmpty() || !(t.get().get("State") instanceof Map<?, ?> s)) {
                return false;
            }
            Map<String, Object> state = (Map<String, Object>) s;
            if (!Boolean.TRUE.equals(state.get("Running"))) {
                return false;
            }
            return !(state.get("Health") instanceof Map<?, ?> h) || !"unhealthy".equals(h.get("Status"));
        } catch (IOException e) {
            return false;
        }
    }

    private KeyPair accountKey() throws IOException, GeneralSecurityException {
        Path priv = dir.resolve("account.key");
        Path pub = dir.resolve("account.pub");
        if (Files.isRegularFile(priv) && Files.isRegularFile(pub)) {
            KeyFactory f = KeyFactory.getInstance("EC");
            return new KeyPair(f.generatePublic(new X509EncodedKeySpec(unpem(Files.readString(pub)))),
                    f.generatePrivate(new PKCS8EncodedKeySpec(unpem(Files.readString(priv)))));
        }
        KeyPair k = Jws.newKey();
        writeSecret(priv, pem("PRIVATE KEY", k.getPrivate().getEncoded()));
        writeSecret(pub, pem("PUBLIC KEY", k.getPublic().getEncoded()));
        return k;
    }

    private Optional<Instant> lastFailure() {
        try {
            Path f = dir.resolve("last-failure");
            return Files.isRegularFile(f) ? Optional.of(Instant.parse(Files.readString(f).strip())) : Optional.empty();
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Finishes or drops what a crash or failure left between the two renames of a renewal (see renew). A lone
     * {@code .key.new} is promoted only if it fits the public key of the current crt; otherwise it is dropped.
     */
    private void completePending(String name) {
        Path keyNew = dir.resolve(name + ".key.new");
        Path crtNew = dir.resolve(name + ".crt.new");
        try {
            completeAnswers(name);
            if (Files.exists(keyNew) && Files.exists(crtNew)) {
                Files.delete(keyNew);
                Files.delete(crtNew);
            } else if (Files.exists(keyNew)) {
                if (fits(keyNew, name)) {
                    promote(keyNew, dir.resolve(name + ".key"));
                } else {
                    Files.delete(keyNew);
                    Main.log("certificate", Map.of("problem", name + ".key.new does not fit the current certificate; dropped"));
                }
            } else {
                Files.deleteIfExists(crtNew);
            }
        } catch (IOException e) {
            Main.log("certificate", Map.of("problem", "pending files: " + e.getMessage()));
        }
    }

    /**
     * Staged answers are taken over only if they belong to the current crt (crash between the renames of a renewal);
     * otherwise they are dropped. Answers that do not fit the crt anyway make the certificate due (see dueReason).
     */
    private void completeAnswers(String name) throws IOException {
        Path staged = dir.resolve(name + ANSWERS_SUFFIX + ".new");
        if (!Files.exists(staged)) {
            return;
        }
        boolean fits;
        try {
            fits = sha256(dir.resolve(name + ".crt")).equals(Json.parseObject(Files.readString(staged)).get("crt_sha256"));
        } catch (RuntimeException e) {
            fits = false;
        }
        if (fits) {
            promote(staged, dir.resolve(name + ANSWERS_SUFFIX));
        } else {
            Files.delete(staged);
        }
    }

    /** Whether the private key in the file signs something the public key of the current crt verifies. */
    private boolean fits(Path keyFile, String name) {
        try {
            Optional<X509Certificate> cert = current(name);
            if (cert.isEmpty()) {
                return false;
            }
            PrivateKey key = KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(unpem(Files.readString(keyFile))));
            byte[] probe = "orenta key fit".getBytes(StandardCharsets.US_ASCII);
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(key);
            signer.update(probe);
            byte[] sig = signer.sign();
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(cert.get().getPublicKey());
            verifier.update(probe);
            return verifier.verify(sig);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    private void recordFailure() {
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve(".last-failure.tmp");
            Files.writeString(tmp, clock.instant().toString());
            move(tmp, dir.resolve("last-failure"));
        } catch (IOException ignored) {
            // the journal has the failure anyway
        }
    }

    static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(der) + "\n-----END " + type + "-----\n";
    }

    static byte[] unpem(String pem) {
        StringBuilder b = new StringBuilder();
        for (String line : pem.split("\n")) {
            if (!line.startsWith("-----")) {
                b.append(line.strip());
            }
        }
        return Base64.getDecoder().decode(b.toString());
    }

    /** Writes a file only the maintainer may read (0600), replacing it in one step. */
    static void writeSecret(Path file, String content) throws IOException {
        promote(stage(file, content), file);
    }

    /** Writes the content to {@code <file>.new} with mode 0600 and returns that path. */
    static Path stage(Path file, String content) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".new");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(tmp, content, StandardCharsets.US_ASCII);
        return tmp;
    }

    static void promote(Path staged, Path file) throws IOException {
        move(staged, file);
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void journal(Manifest m, String actor, String what, String target, Map<String, ?> detail) {
        if (journal == null) {
            return;
        }
        try {
            journal.append(new Journal.Entry(what, target, m.version(), actor, "certificate", detail));
        } catch (IOException e) {
            Main.log("journal", Map.of("problem", e.getMessage()));
        }
    }

    /**
     * The frame names no certificate any more (R70: taken back where the effect allows). A route on time and an open
     * certificate window of this maintainer are removed; key, certificate and answers stay, they cannot be taken back
     * and the owner decides about them. Returns "not in frame" if a certificate lies in the folder, else "none".
     * The journal gets one line per start.
     */
    Outcome withdraw(Manifest manifest, String actor) {
        List<String> names = new java.util.ArrayList<>();
        try (var list = Files.isDirectory(dir) ? Files.list(dir) : java.util.stream.Stream.<Path>empty()) {
            list.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".crt"))
                    .forEach(n -> names.add(n.substring(0, n.length() - 4)));
        } catch (IOException e) {
            return new Outcome("none", null, null);
        }
        if (names.isEmpty()) {
            return new Outcome("none", null, null);
        }
        java.util.Collections.sort(names);
        String name = names.get(0);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Path> area : areas.entrySet()) {
            try {
                if (Files.deleteIfExists(area.getValue().resolve(ROUTE_FILE))) {
                    detail.put("route_removed", area.getKey() + "/" + ROUTE_FILE);
                    journal(manifest, actor, "route on time removed", area.getKey() + "/" + ROUTE_FILE, Map.of("name", name));
                }
            } catch (IOException e) {
                return new Outcome("not in frame", null, "route on time not removed: " + e.getMessage());
            }
        }
        try {
            for (NetworkWindows.Window w : windows.open()) {
                if (w.purpose().equals("certificate") && w.container().equals(self)) {
                    windows.close(manifest, actor, "certificate", "certificate no longer in the frame");
                    detail.put("window_closed", w.network());
                    break;
                }
            }
        } catch (IOException e) {
            return new Outcome("not in frame", null, "certificate window not closed: " + e.getMessage());
        }
        detail.put("files_kept", files(name));
        if (!notInFrameJournaled) {
            notInFrameJournaled = true;
            journal(manifest, actor, "certificate not in frame", name, detail);
        }
        return new Outcome("not in frame", current(name).map(x -> x.getNotAfter().toInstant().toString()).orElse(null), null);
    }

    static List<String> files(String name) {
        return List.of(name + ".key", name + ".crt", name + ANSWERS_SUFFIX, "account.key", "account.pub");
    }
}
