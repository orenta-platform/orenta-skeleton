package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MaintenanceTest {

    @TempDir
    Path dir;

    static final String TARGETS = "[{\"name\":\"landingzone-traefik-1\",\"mode\":\"observe\"}]";
    static final String NETWORKS = "[{\"purpose\":\"certificate\",\"network\":\"gateway\",\"max_minutes\":10},"
            + "{\"purpose\":\"port\",\"network\":\"backend\",\"ipv4_address\":\"10.9.0.13\",\"max_minutes\":60}]";
    static final String CERT = "{\"name\":\"wartung.example.ch\",\"acme_directory\":\"https://acme.example/dir\","
            + "\"route_area\":\"traefik\",\"traefik_target\":\"landingzone-traefik-1\"}";

    static Manifest manifest(String maintenance) {
        return Manifest.parse("{\"manifest\":\"orenta-infra\",\"version\":10,\"targets\":" + TARGETS
                + ",\"maintenance\":" + maintenance + "}");
    }

    static Manifest good() {
        return manifest("{\"networks\":" + NETWORKS + ",\"certificate\":" + CERT + "}");
    }

    @Test
    void parsesTheMaintenanceFrame() {
        Manifest m = good();
        assertEquals(2, m.maintenance().networks().size());
        assertEquals("10.9.0.13", m.maintenance().window("port").orElseThrow().ipv4());
        Manifest.Certificate c = m.maintenance().certificate();
        assertEquals("wartung.example.ch", c.name());
        assertEquals(30, c.renewDays());
        assertEquals(8402, c.challengePort());
        assertEquals("web", c.httpEntryPoint());
        assertEquals("websecure", c.httpsEntryPoint());
        assertTrue(Manifest.parse("{\"manifest\":\"orenta-infra\",\"version\":1,\"targets\":[]}")
                .maintenance().networks().isEmpty(), "no section means no window");
    }

    @Test
    void refusesWhatTheFrameDoesNotAllow() {
        for (String bad : List.of(
                "{\"networks\":[{\"purpose\":\"shell\",\"network\":\"gateway\",\"max_minutes\":5}]}",
                "{\"networks\":[{\"purpose\":\"certificate\",\"network\":\"gateway\",\"max_minutes\":31}]}",
                "{\"networks\":[{\"purpose\":\"port\",\"network\":\"backend\",\"max_minutes\":241}]}",
                "{\"networks\":[{\"purpose\":\"port\",\"network\":\"backend\",\"ipv4_address\":\"300.1.1.1\",\"max_minutes\":5}]}",
                "{\"networks\":[{\"purpose\":\"port\",\"network\":\"a\",\"max_minutes\":5},{\"purpose\":\"port\",\"network\":\"b\",\"max_minutes\":5}]}",
                "{\"certificate\":" + CERT + "}",
                "{\"networks\":" + NETWORKS + ",\"certificate\":" + CERT.replace("https://acme", "http://acme") + "}",
                "{\"networks\":" + NETWORKS + ",\"certificate\":" + CERT.replace("landingzone-traefik-1", "other") + "}",
                "{\"networks\":" + NETWORKS + ",\"certificate\":" + CERT.replace("wartung.example.ch", "Bad_Name") + "}",
                "{\"networks\":" + NETWORKS + ",\"certificate\":" + CERT.replace("wartung.example.ch", "Wartung.example.ch") + "}")) {
            assertThrows(IllegalArgumentException.class, () -> manifest(bad), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> Manifest.parse(
                "{\"manifest\":\"orenta-infra\",\"version\":1,\"targets\":[],\"files\":[{\"area\":\"traefik\","
                        + "\"name\":\"orenta-maint-acme.yml\",\"content\":\"x\"}]}"), "own file names are refused");
    }

    @Test
    void reconcileLeavesTheMaintainersOwnFiles() throws Exception {
        Path traefik = Files.createDirectory(dir.resolve("traefik"));
        Files.writeString(traefik.resolve("orenta-maint-acme.yml"), "route on time\n");
        ConfigWriter w = new ConfigWriter(Map.of("traefik", traefik), null);
        ConfigWriter.Outcome o = w.reconcile(Manifest.parse("{\"manifest\":\"orenta-infra\",\"version\":1,\"targets\":[]}"), "x");
        assertNull(o.problem());
        assertTrue(Files.exists(traefik.resolve("orenta-maint-acme.yml")));
    }

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-19T12:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void windowsAttachDetachAndTheSweepEnforcesTheDeadline() throws Exception {
        ManagerTest.FakeEngine docker = new ManagerTest.FakeEngine();
        docker.put("infra-maintainer-a", Map.of(), "running");
        docker.put("infra-maintainer-b", Map.of(), "running");
        MutableClock clock = new MutableClock();
        Path shared = Files.createDirectory(dir.resolve("shared"));
        Journal journal = new Journal(shared, "a");
        List<String> pair = List.of("infra-maintainer-a", "infra-maintainer-b");
        NetworkWindows a = new NetworkWindows(docker, shared, "infra-maintainer-a", pair, journal, clock);
        NetworkWindows b = new NetworkWindows(docker, shared, "infra-maintainer-b", pair, journal, clock);
        Manifest m = good();

        Instant until = a.open(m, "SHA256:x", "port", "test");
        assertEquals(clock.now.plusSeconds(3600), until);
        assertEquals(List.of("backend"), a.attached("infra-maintainer-a"));
        assertTrue(docker.calls.contains("connect backend"));
        assertTrue(b.sweep(m, "SHA256:x").isEmpty(), "an open window within its deadline stays");

        clock.now = clock.now.plusSeconds(3601);
        List<String> alarms = b.sweep(m, "SHA256:x");
        assertEquals(1, alarms.size(), "the partner detaches after the deadline");
        assertTrue(a.attached("infra-maintainer-a").isEmpty());
        assertTrue(a.open().isEmpty());

        docker.connect("gateway", "infra-maintainer-b", Map.of());
        assertEquals(1, a.sweep(m, "SHA256:x").size(), "attached without a window is detached");
        assertTrue(a.attached("infra-maintainer-b").isEmpty());

        a.open(m, "SHA256:x", "certificate", "test");
        a.close(m, "SHA256:x", "certificate", "test");
        assertTrue(a.attached("infra-maintainer-a").isEmpty());
        assertTrue(a.open().isEmpty());
        assertThrows(java.io.IOException.class, () -> a.open(Manifest.parse(
                "{\"manifest\":\"orenta-infra\",\"version\":1,\"targets\":[]}"), "x", "port", "no frame"));
        long lines = Files.readString(shared.resolve("journal.jsonl")).lines().count();
        assertEquals(5L, lines, "attach, two detaches by the sweep, attach and detach are journaled");
    }

    @Test
    void jwsSignatureVerifiesAndThumbprintIsStable() throws Exception {
        KeyPair k = Jws.newKey();
        String jws = Jws.sign(k, null, "nonce1", "https://acme.example/new-acct", Map.of("termsOfServiceAgreed", true));
        Map<String, Object> body = Json.parseObject(jws);
        byte[] raw = java.util.Base64.getUrlDecoder().decode((String) body.get("signature"));
        assertEquals(64, raw.length);
        byte[] r = java.util.Arrays.copyOfRange(raw, 0, 32);
        byte[] s = java.util.Arrays.copyOfRange(raw, 32, 64);
        byte[] der = Csr.seq(Csr.tlv(0x02, new BigInteger(1, r).toByteArray()), Csr.tlv(0x02, new BigInteger(1, s).toByteArray()));
        Signature v = Signature.getInstance("SHA256withECDSA");
        v.initVerify(k.getPublic());
        v.update((body.get("protected") + "." + body.get("payload")).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        assertTrue(v.verify(der));
        assertEquals(Jws.thumbprint((java.security.interfaces.ECPublicKey) k.getPublic()),
                Jws.thumbprint((java.security.interfaces.ECPublicKey) k.getPublic()));
        assertEquals(43, Jws.thumbprint((java.security.interfaces.ECPublicKey) k.getPublic()).length());
    }

    @Test
    void routeOnTimePointsOnlyTheChallengePathToThisMaintainer() {
        CertificateKeeper keeper = new CertificateKeeper(dir, Map.of(), null, null, "infra-maintainer-a", null, null,
                ms -> { }, Clock.systemUTC(), null);
        String route = keeper.route(good().maintenance().certificate());
        assertTrue(route.contains("Host(`wartung.example.ch`) && PathPrefix(`/.well-known/acme-challenge/`)"));
        assertTrue(route.contains("http://infra-maintainer-a:8402"));
        assertTrue(route.contains("entryPoints: [web]"));
        assertTrue(route.contains("entryPoints: [websecure]"));
        assertFalse(route.contains("certResolver"), "Traefik makes no certificate itself");
    }

    @Test
    void certificateIsDueWhenMissingOldOrShort() throws Exception {
        CertificateKeeper keeper = new CertificateKeeper(dir, Map.of(), null, new ManagerTest.FakeEngine(), "x", null, null, ms -> { },
                Clock.fixed(Instant.parse("2026-12-19T12:00:00Z"), ZoneOffset.UTC), null);
        Manifest.Certificate c = good().maintenance().certificate();
        assertTrue(keeper.due(c, java.util.Optional.empty()));
        assertEquals("waiting", keeper.maybeRenew(good(), "x").state(),
                "without a running Traefik nothing is tried");
    }

    @Test
    void challengeServerAnswersOnlyPublishedTokens() throws Exception {
        try (ChallengeServer s = new ChallengeServer(0)) {
            s.publish("tokentokentokentoken", "tokentokentokentoken.thumb");
            java.net.http.HttpClient c = java.net.http.HttpClient.newBuilder().proxy(java.net.ProxySelector.of(null)).build();
            String base = "http://127.0.0.1:" + s.port() + ChallengeServer.PREFIX;
            var ok = c.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "tokentokentokentoken")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode());
            assertEquals("tokentokentokentoken.thumb", ok.body());
            var no = c.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "other")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(404, no.statusCode());
        }
    }

    private static final List<String> PAIR = List.of("infra-maintainer-a", "infra-maintainer-b");

    private ManagerTest.FakeEngine pairEngine() {
        ManagerTest.FakeEngine docker = new ManagerTest.FakeEngine();
        docker.put("infra-maintainer-a", Map.of(), "running");
        docker.put("infra-maintainer-b", Map.of(), "running");
        return docker;
    }

    @Test
    void aFailingConnectLeavesNoEntryAndKeepsTheOriginalException() throws Exception {
        ManagerTest.FakeEngine fake = pairEngine();
        int[] calls = new int[1];
        ContainerEngine failing = (ContainerEngine) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ContainerEngine.class}, (proxy, method, args) -> {
                    if (method.getName().equals("connect")) {
                        throw new java.io.IOException("connect refused");
                    }
                    try {
                        return method.invoke(fake, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    } finally {
                        calls[0]++;
                    }
                });
        Path shared = Files.createDirectory(dir.resolve("shared"));
        NetworkWindows a = new NetworkWindows(failing, shared, "infra-maintainer-a", PAIR, null, new MutableClock());
        java.io.IOException e = assertThrows(java.io.IOException.class, () -> a.open(good(), "x", "port", "test"));
        assertEquals("connect refused", e.getMessage());
        assertTrue(a.open().isEmpty(), "no entry stays behind");
        assertTrue(Files.isRegularFile(shared.resolve(NetworkWindows.LOCK_FILE)));
    }

    @Test
    void aWindowSurvivesTheSweepOfTheOtherInstanceBeforeItsNetworkIsAttached() throws Exception {
        ManagerTest.FakeEngine docker = pairEngine();
        MutableClock clock = new MutableClock();
        Path shared = Files.createDirectory(dir.resolve("shared"));
        NetworkWindows a = new NetworkWindows(docker, shared, "infra-maintainer-a", PAIR, null, clock);
        NetworkWindows b = new NetworkWindows(docker, shared, "infra-maintainer-b", PAIR, null, clock);
        Manifest m = good();
        a.open(m, "x", "port", "test");
        docker.disconnect("backend", "infra-maintainer-a"); // the entry is written, the network not yet attached
        assertTrue(b.sweep(m, "x").isEmpty());
        assertEquals(1, a.open().size(), "the entry of a stays");
        assertEquals(1, b.open().size());
        clock.now = clock.now.plusSeconds(3601);
        assertTrue(b.sweep(m, "x").isEmpty(), "an expired entry of a detached maintainer is only removed");
        assertTrue(a.open().isEmpty());
    }

    @Test
    void aManifestChangeInTheMiddleOfAWindowLeadsToDetachAtTheNextSweep() throws Exception {
        ManagerTest.FakeEngine docker = pairEngine();
        MutableClock clock = new MutableClock();
        Path shared = Files.createDirectory(dir.resolve("shared"));
        NetworkWindows a = new NetworkWindows(docker, shared, "infra-maintainer-a", PAIR, null, clock);
        NetworkWindows b = new NetworkWindows(docker, shared, "infra-maintainer-b", PAIR, null, clock);
        a.open(good(), "x", "port", "test");
        Manifest without = manifest("{\"networks\":[{\"purpose\":\"certificate\",\"network\":\"gateway\",\"max_minutes\":10}]}");
        List<String> alarms = b.sweep(without, "x");
        assertEquals(1, alarms.size(), alarms.toString());
        assertTrue(a.attached("infra-maintainer-a").isEmpty(), "not attached for good");
        assertTrue(a.open().isEmpty());
    }

    @Test
    void closeDetachesByTheEntryEvenIfTheManifestForgotThePurpose() throws Exception {
        ManagerTest.FakeEngine docker = pairEngine();
        Path shared = Files.createDirectory(dir.resolve("shared"));
        Journal journal = new Journal(shared, "a");
        NetworkWindows a = new NetworkWindows(docker, shared, "infra-maintainer-a", PAIR, journal, new MutableClock());
        a.open(good(), "x", "port", "test");
        Manifest without = manifest("{\"networks\":[{\"purpose\":\"certificate\",\"network\":\"gateway\",\"max_minutes\":10}]}");
        a.close(without, "x", "port", "done");
        assertTrue(a.attached("infra-maintainer-a").isEmpty());
        assertTrue(a.open().isEmpty());
        assertTrue(Files.readString(shared.resolve("journal.jsonl")).contains("no longer in the manifest"));
    }

    @Test
    void twoInstancesChangingTheSameFileLoseNoEntry() throws Exception {
        ManagerTest.FakeEngine docker = pairEngine();
        Path shared = Files.createDirectory(dir.resolve("shared"));
        MutableClock clock = new MutableClock();
        NetworkWindows a = new NetworkWindows(docker, shared, "infra-maintainer-a", PAIR, null, clock);
        NetworkWindows b = new NetworkWindows(docker, shared, "infra-maintainer-b", PAIR, null, clock);
        Manifest m = good();
        Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < 50; i++) {
                    b.open(m, "x", "port", "b");
                    b.close(m, "x", "port", "b");
                }
                b.open(m, "x", "port", "b");
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });
        t.start();
        for (int i = 0; i < 50; i++) {
            a.open(m, "x", "certificate", "a");
            a.close(m, "x", "certificate", "a");
        }
        a.open(m, "x", "certificate", "a");
        t.join();
        assertEquals(2, a.open().size(), "both last entries are there");
        try (var files = Files.list(shared)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }
    }
}
