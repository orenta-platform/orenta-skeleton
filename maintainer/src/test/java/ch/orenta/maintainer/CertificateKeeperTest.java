package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CertificateKeeperTest {

    @TempDir
    Path dir;

    /** A self-signed test certificate for wartung.example.ch (no secret: its key was thrown away). */
    static final String CERT = """
            -----BEGIN CERTIFICATE-----
            MIIBjjCCATWgAwIBAgIUYqfGw02Y9pTuiIJoqq/xXJ4uOREwCgYIKoZIzj0EAwIw
            HTEbMBkGA1UEAwwSd2FydHVuZy5leGFtcGxlLmNoMB4XDTI2MTIxOTEyMjMyMVoX
            DTM2MTIxNjEyMjMyMVowHTEbMBkGA1UEAwwSd2FydHVuZy5leGFtcGxlLmNoMFkw
            EwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEbyADtYwrEwHk9A76LF7oTkS3qYNXRDdD
            Tr+zCIk5AYgJZnM9f46SQMOfbxiRAo8YsHzTt+wS5+VsmarLdLaf36NTMFEwHQYD
            VR0OBBYEFMXKzyNGzAoxqpPwOWZYLRVMNOj5MB8GA1UdIwQYMBaAFMXKzyNGzAox
            qpPwOWZYLRVMNOj5MA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDRwAwRAIg
            Xl40qL+LHdw/Nd0+u00BKqLevPkY9+mIWB5hn9mptskCIFGPn8Aaezr+pJ6UtVFZ
            pN10l0xQznw60gGCvG16Jrg4
            -----END CERTIFICATE-----
            """;

    private final ManagerTest.FakeEngine docker = new ManagerTest.FakeEngine();
    private final MaintenanceTest.MutableClock clock = new MaintenanceTest.MutableClock();
    private Path certs;
    private Path traefik;
    private Path shared;
    private NetworkWindows windows;

    @SuppressWarnings("unchecked")
    private CertificateKeeper keeper(AcmeClient.Http http) throws Exception {
        docker.put("infra-maintainer-a", Map.of(), "running");
        docker.put("infra-maintainer-b", Map.of(), "running");
        docker.put("landingzone-traefik-1", Map.of(), "running");
        ((Map<String, Object>) docker.containers.get("landingzone-traefik-1").get("State")).put("Running", true);
        certs = Files.createDirectory(dir.resolve("certs"));
        traefik = Files.createDirectory(dir.resolve("traefik"));
        shared = Files.createDirectory(dir.resolve("shared"));
        windows = new NetworkWindows(docker, shared, "infra-maintainer-a",
                List.of("infra-maintainer-a", "infra-maintainer-b"), null, clock);
        return new CertificateKeeper(certs, Map.of("traefik", traefik), windows, docker, "infra-maintainer-a", http,
                port -> new ChallengeServer(0), ms -> { }, clock, null);
    }

    @Test
    void aFailedIssueCleansUpAndWaitsSixHours() throws Exception {
        CertificateKeeper keeper = keeper((method, url, body) -> {
            throw new java.io.IOException("acme down");
        });
        Manifest m = MaintenanceTest.good();
        CertificateKeeper.Outcome o = keeper.maybeRenew(m, "x");
        assertEquals("failed", o.state());
        assertFalse(Files.exists(traefik.resolve(CertificateKeeper.ROUTE_FILE)), "route removed");
        assertTrue(windows.attached("infra-maintainer-a").isEmpty(), "network detached");
        assertTrue(windows.open().isEmpty(), "window closed");
        assertTrue(Files.isRegularFile(certs.resolve("last-failure")));
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.key")));

        long connects = docker.calls.stream().filter(c -> c.startsWith("connect")).count();
        clock.now = clock.now.plus(Duration.ofHours(5));
        assertEquals("waiting", keeper.maybeRenew(m, "x").state());
        assertEquals(connects, docker.calls.stream().filter(c -> c.startsWith("connect")).count(), "no new attempt");
        clock.now = clock.now.plus(Duration.ofHours(1)).plusSeconds(1);
        assertEquals("failed", keeper.maybeRenew(m, "x").state(), "after six hours it tries again");
        assertEquals(connects + 1, docker.calls.stream().filter(c -> c.startsWith("connect")).count());
    }

    @Test
    void aSuccessfulRenewalStoresKeyAndCertificateWithMode0600() throws Exception {
        AcmeClientTest.FakeAcme acme = new AcmeClientTest.FakeAcme();
        CertificateKeeper keeper = keeper((method, url, body) -> {
            AcmeClient.Response r = acme.send(method, url, body);
            return url.endsWith("cert/1") ? new AcmeClient.Response(r.status(), r.headers(), CERT) : r;
        });
        CertificateKeeper.Outcome o = keeper.maybeRenew(MaintenanceTest.good(), "x");
        assertEquals("renewed", o.state(), String.valueOf(o.problem()));
        for (String f : List.of("wartung.example.ch.key", "wartung.example.ch.crt", "account.key", "account.pub")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(certs.resolve(f))), f);
        }
        assertTrue(keeper.current("wartung.example.ch").isPresent());
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.key.new")));
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.crt.new")));
        assertFalse(Files.exists(certs.resolve("last-failure")));
        assertFalse(Files.exists(traefik.resolve(CertificateKeeper.ROUTE_FILE)));
        assertTrue(windows.attached("infra-maintainer-a").isEmpty());
    }

    private static final byte[] OID_CN = {0x06, 0x03, 0x55, 0x04, 0x03};
    private static final byte[] ALGORITHM = Csr.seq(
            new byte[] {0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02});

    /** A self-signed certificate for the key, built by hand at run time; no key is kept anywhere. */
    static String selfSigned(KeyPair key) throws Exception {
        return selfSigned(key, "261219120000Z", "361216120000Z");
    }

    /** The same with a validity of our own choosing (UTCTime strings). */
    static String selfSigned(KeyPair key, String notBefore, String notAfter) throws Exception {
        byte[] name = Csr.seq(Csr.set(Csr.seq(OID_CN, Csr.tlv(0x0c, "wartung.example.ch".getBytes(StandardCharsets.UTF_8)))));
        byte[] validity = Csr.seq(Csr.tlv(0x17, notBefore.getBytes(StandardCharsets.US_ASCII)),
                Csr.tlv(0x17, notAfter.getBytes(StandardCharsets.US_ASCII)));
        byte[] tbs = Csr.seq(Csr.tlv(0xa0, new byte[] {0x02, 0x01, 0x02}), new byte[] {0x02, 0x01, 0x01}, ALGORITHM, name,
                validity, name, key.getPublic().getEncoded());
        byte[] sig = Jws.es256Der(key.getPrivate(), tbs);
        byte[] bits = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bits, 1, sig.length);
        return CertificateKeeper.pem("CERTIFICATE", Csr.seq(tbs, ALGORITHM, Csr.tlv(0x03, bits)));
    }

    private static String keyPem(KeyPair k) {
        return CertificateKeeper.pem("PRIVATE KEY", k.getPrivate().getEncoded());
    }

    private CertificateKeeper failing() throws Exception {
        return keeper((method, url, body) -> {
            throw new java.io.IOException("acme down");
        });
    }

    @Test
    void aLoneNewKeyThatFitsTheCurrentCertificateIsPromoted() throws Exception {
        CertificateKeeper keeper = failing();
        KeyPair fresh = Jws.newKey();
        Files.writeString(certs.resolve("wartung.example.ch.crt"), selfSigned(fresh));
        Files.writeString(certs.resolve("wartung.example.ch.key"), "old");
        Files.writeString(certs.resolve("wartung.example.ch.key.new"), keyPem(fresh));
        keeper.maybeRenew(MaintenanceTest.good(), "x");
        assertEquals(keyPem(fresh), Files.readString(certs.resolve("wartung.example.ch.key")));
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.key.new")));
    }

    @Test
    void aLoneNewKeyThatDoesNotFitTheCurrentCertificateIsDropped() throws Exception {
        CertificateKeeper keeper = failing();
        KeyPair old = Jws.newKey();
        Files.writeString(certs.resolve("wartung.example.ch.crt"), selfSigned(old));
        Files.writeString(certs.resolve("wartung.example.ch.key"), keyPem(old));
        Files.writeString(certs.resolve("wartung.example.ch.key.new"), keyPem(Jws.newKey()));
        keeper.maybeRenew(MaintenanceTest.good(), "x");
        assertEquals(keyPem(old), Files.readString(certs.resolve("wartung.example.ch.key")));
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.key.new")));
        Files.writeString(certs.resolve("wartung.example.ch.key.new"), "not a key");
        Files.writeString(certs.resolve("wartung.example.ch.crt.new"), "y");
        keeper.maybeRenew(MaintenanceTest.good(), "x");
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.key.new")), "both .new files go");
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.crt.new")));
        assertEquals(keyPem(old), Files.readString(certs.resolve("wartung.example.ch.key")));
    }

    @Test
    void aFailureWhileStagingLeavesNoNewFilesAndTheOldPair() throws Exception {
        AcmeClientTest.FakeAcme acme = new AcmeClientTest.FakeAcme();
        CertificateKeeper keeper = keeper((method, url, body) -> {
            AcmeClient.Response r = acme.send(method, url, body);
            // not ASCII: writing the staged crt fails after the file was created
            return url.endsWith("cert/1") ? new AcmeClient.Response(r.status(), r.headers(), "\u00e4") : r;
        });
        Files.writeString(certs.resolve("wartung.example.ch.key"), "old key");
        Files.writeString(certs.resolve("wartung.example.ch.crt"), "old crt");
        CertificateKeeper.Outcome o = keeper.maybeRenew(MaintenanceTest.good(), "x");
        assertEquals("failed", o.state());
        try (var files = Files.list(certs)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".new")));
        }
        assertEquals("old key", Files.readString(certs.resolve("wartung.example.ch.key")));
        assertEquals("old crt", Files.readString(certs.resolve("wartung.example.ch.crt")));
    }
}
