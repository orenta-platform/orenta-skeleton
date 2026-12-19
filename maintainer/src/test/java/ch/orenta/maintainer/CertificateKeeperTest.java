package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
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

    @Test
    void aCrashBetweenTheTwoRenamesIsCompletedAtTheNextStart() throws Exception {
        CertificateKeeper keeper = keeper((method, url, body) -> {
            throw new java.io.IOException("acme down");
        });
        // the new crt is in place, the new key still waits as .key.new
        Files.writeString(certs.resolve("wartung.example.ch.crt"), CERT);
        Files.writeString(certs.resolve("wartung.example.ch.key"), "old");
        Files.writeString(certs.resolve("wartung.example.ch.key.new"), "new");
        keeper.maybeRenew(MaintenanceTest.good(), "x");
        assertEquals("new", Files.readString(certs.resolve("wartung.example.ch.key")));
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.key.new")));
        // a crash before the first rename: both .new files go, the old pair stays
        Files.writeString(certs.resolve("wartung.example.ch.key.new"), "x");
        Files.writeString(certs.resolve("wartung.example.ch.crt.new"), "y");
        keeper.maybeRenew(MaintenanceTest.good(), "x");
        assertEquals("new", Files.readString(certs.resolve("wartung.example.ch.key")));
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.key.new")));
        assertFalse(Files.exists(certs.resolve("wartung.example.ch.crt.new")));
    }
}
