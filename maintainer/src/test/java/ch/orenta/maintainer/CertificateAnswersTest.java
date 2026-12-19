package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** R70: a certificate holds its answers to the five questions; a different answer is the reason to fetch it again. */
class CertificateAnswersTest {

    private static final String NAME = "wartung.example.ch";

    @TempDir
    Path dir;

    private final ManagerTest.FakeEngine docker = new ManagerTest.FakeEngine();
    private final MaintenanceTest.MutableClock clock = new MaintenanceTest.MutableClock();
    private Path certs;
    private Path traefik;
    private Path shared;
    private NetworkWindows windows;
    private Journal journal;

    @SuppressWarnings("unchecked")
    private CertificateKeeper keeper(AcmeClient.Http http) throws Exception {
        docker.put("infra-maintainer-a", Map.of(), "running");
        docker.put("infra-maintainer-b", Map.of(), "running");
        docker.put("landingzone-traefik-1", Map.of(), "running");
        ((Map<String, Object>) docker.containers.get("landingzone-traefik-1").get("State")).put("Running", true);
        Files.createDirectories(certs = dir.resolve("certs"));
        Files.createDirectories(traefik = dir.resolve("traefik"));
        Files.createDirectories(shared = dir.resolve("shared"));
        journal = new Journal(shared, "a");
        windows = new NetworkWindows(docker, shared, "infra-maintainer-a",
                List.of("infra-maintainer-a", "infra-maintainer-b"), journal, clock);
        return newKeeper(http);
    }

    /** A new instance over the same folder, as after a restart. */
    private CertificateKeeper newKeeper(AcmeClient.Http http) {
        return new CertificateKeeper(certs, Map.of("traefik", traefik), windows, docker, "infra-maintainer-a", http,
                port -> new ChallengeServer(0), ms -> { }, clock, journal);
    }

    private AcmeClient.Http fakeAcme() {
        AcmeClientTest.FakeAcme acme = new AcmeClientTest.FakeAcme();
        return (method, url, body) -> {
            AcmeClient.Response r = acme.send(method, url, body);
            return url.endsWith("cert/1") ? new AcmeClient.Response(r.status(), r.headers(), CertificateKeeperTest.CERT) : r;
        };
    }

    private static final AcmeClient.Http DOWN = (method, url, body) -> {
        throw new java.io.IOException("acme down");
    };

    private static Manifest with(String certificateFields) {
        String cert = MaintenanceTest.CERT.replace("\"route_area\"", certificateFields + "\"route_area\"");
        return MaintenanceTest.manifest("{\"networks\":" + MaintenanceTest.NETWORKS + ",\"certificate\":" + cert + "}");
    }

    private long connects() {
        return docker.calls.stream().filter(c -> c.startsWith("connect")).count();
    }

    private List<Map<String, Object>> journalLines() throws Exception {
        List<Map<String, Object>> lines = new ArrayList<>();
        Path f = shared.resolve(Journal.FILE);
        if (Files.exists(f)) {
            for (String l : Files.readAllLines(f)) {
                lines.add(Json.parseObject(l));
            }
        }
        return lines;
    }

    private List<Map<String, Object>> journalLines(String what) throws Exception {
        return journalLines().stream().filter(l -> what.equals(l.get("what"))).toList();
    }

    /** Issues a certificate for the good manifest, so that certificate and answers are in the folder. */
    private CertificateKeeper issued() throws Exception {
        CertificateKeeper keeper = keeper(fakeAcme());
        CertificateKeeper.Outcome o = keeper.maybeRenew(MaintenanceTest.good(), "SHA256:x");
        assertEquals("renewed", o.state(), String.valueOf(o.problem()));
        return keeper;
    }

    @Test
    void issuingWritesTheAnswersWithThePairAndNothingStaysStaged() throws Exception {
        CertificateKeeper keeper = issued();
        Map<String, Object> a = keeper.answers(NAME).orElseThrow();
        assertEquals(NAME, a.get("was"));
        assertEquals("https://acme.example/dir", a.get("mit_wem"));
        Map<?, ?> where = (Map<?, ?>) a.get("wo");
        assertEquals(certs.toString(), where.get("ablage"));
        assertEquals("traefik", where.get("route_area"));
        Map<?, ?> when = (Map<?, ?>) a.get("wann");
        var cert = keeper.current(NAME).orElseThrow();
        assertEquals(cert.getNotBefore().toInstant().toString(), when.get("not_before"));
        assertEquals(cert.getNotAfter().toInstant().toString(), when.get("not_after"));
        Map<?, ?> by = (Map<?, ?>) a.get("wodurch");
        assertEquals(10L, by.get("manifest_version"));
        assertEquals("infra-maintainer", by.get("werkzeug"));
        assertEquals(Main.VERSION, by.get("werkzeug_version"));
        assertEquals(CertificateKeeper.sha256(certs.resolve(NAME + ".crt")), a.get("crt_sha256"));
        try (var files = Files.list(certs)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".new")));
        }
        assertTrue(Files.isRegularFile(certs.resolve(NAME + ".key")));
        assertEquals(1, journalLines("certificate due").size());
    }

    @Test
    void theSameFrameFetchesNothingAgainAlsoAfterARestart() throws Exception {
        CertificateKeeper first = issued();
        long before = connects();
        assertEquals("valid", first.maybeRenew(MaintenanceTest.good(), "SHA256:x").state());
        CertificateKeeper restarted = newKeeper(DOWN);
        assertEquals("valid", restarted.maybeRenew(MaintenanceTest.good(), "SHA256:x").state());
        assertEquals(before, connects(), "no window opened");
        assertEquals(1, journalLines("certificate due").size(), "no new reason, no new line (E68)");
    }

    @Test
    void aChangedAcmeDirectoryMakesTheCertificateDueWithAReason() throws Exception {
        CertificateKeeper keeper = issued();
        Manifest other = MaintenanceTest.manifest("{\"networks\":" + MaintenanceTest.NETWORKS + ",\"certificate\":"
                + MaintenanceTest.CERT.replace("https://acme.example/dir", "https://acme.other/dir") + "}");
        Manifest.Certificate c = other.maintenance().certificate();
        Optional<String> reason = keeper.dueReason(c, keeper.current(NAME));
        assertTrue(keeper.due(c, keeper.current(NAME)));
        assertTrue(reason.orElseThrow().contains("acme_directory changed"), reason.toString());
        newKeeper(DOWN).maybeRenew(other, "SHA256:x");
        List<Map<String, Object>> due = journalLines("certificate due");
        assertEquals(2, due.size());
        assertTrue(String.valueOf(((Map<?, ?>) due.get(1).get("detail")).get("reason")).contains("acme_directory changed"));
    }

    @Test
    void aChangedNameMakesTheCertificateDue() throws Exception {
        CertificateKeeper keeper = issued();
        Manifest other = MaintenanceTest.manifest("{\"networks\":" + MaintenanceTest.NETWORKS + ",\"certificate\":"
                + MaintenanceTest.CERT.replace(NAME, "wartung2.example.ch") + "}");
        Manifest.Certificate c = other.maintenance().certificate();
        assertTrue(keeper.due(c, keeper.current("wartung2.example.ch")), "no certificate for the new name");
        // a certificate and answers that were moved to the new name still say what they were made for
        Files.copy(certs.resolve(NAME + ".crt"), certs.resolve("wartung2.example.ch.crt"));
        Files.copy(certs.resolve(NAME + CertificateKeeper.ANSWERS_SUFFIX), certs.resolve("wartung2.example.ch.answers.json"));
        Optional<String> reason = keeper.dueReason(c, keeper.current("wartung2.example.ch"));
        assertTrue(reason.orElseThrow().contains("name changed"), reason.toString());
    }

    @Test
    void aMissingAnswersFileMakesAnExistingCertificateDue() throws Exception {
        CertificateKeeper keeper = issued();
        Files.delete(certs.resolve(NAME + CertificateKeeper.ANSWERS_SUFFIX));
        Manifest.Certificate c = MaintenanceTest.good().maintenance().certificate();
        assertTrue(keeper.due(c, keeper.current(NAME)));
        assertTrue(keeper.dueReason(c, keeper.current(NAME)).orElseThrow().contains("answers file"));
        // the replaced certificate is not revoked; the journal names both issuers
        CertificateKeeper.Outcome o = keeper.maybeRenew(MaintenanceTest.good(), "SHA256:x");
        assertEquals("renewed", o.state(), String.valueOf(o.problem()));
        Map<String, Object> replaced = journalLines("certificate replaced").get(0);
        Map<?, ?> detail = (Map<?, ?>) replaced.get("detail");
        assertEquals(Boolean.TRUE, detail.get("not_revoked"));
        assertTrue(detail.get("old_issuer").toString().contains("wartung.example.ch"));
        assertTrue(detail.get("new_issuer").toString().contains("wartung.example.ch"));
        assertTrue(Files.isRegularFile(certs.resolve(NAME + CertificateKeeper.ANSWERS_SUFFIX)));
    }

    @Test
    void minValidDaysComesFromTheManifest() throws Exception {
        CertificateKeeper keeper = keeper(DOWN);
        String cert = CertificateKeeperTest.selfSigned(Jws.newKey(), "261219120000Z", "270118120000Z");
        Files.writeString(certs.resolve(NAME + ".crt"), cert);
        Files.writeString(certs.resolve(NAME + CertificateKeeper.ANSWERS_SUFFIX), Json.write(Map.of(
                "was", NAME, "mit_wem", "https://acme.example/dir",
                "crt_sha256", CertificateKeeper.sha256(certs.resolve(NAME + ".crt")))));
        clock.now = Instant.parse("2027-01-08T12:00:00Z");
        Manifest.Certificate seven = with("\"renew_days\":60,").maintenance().certificate();
        Manifest.Certificate fourteen = with("\"renew_days\":60,\"min_valid_days\":14,").maintenance().certificate();
        assertEquals(7, seven.minValidDays(), "schema default");
        assertEquals(14, fourteen.minValidDays());
        assertFalse(keeper.due(seven, keeper.current(NAME)), "ten days left, seven asked");
        Optional<String> reason = keeper.dueReason(fourteen, keeper.current(NAME));
        assertTrue(reason.orElseThrow().contains("min_valid_days 14"), reason.toString());
        clock.now = clock.now.plus(Duration.ofDays(4));
        assertTrue(keeper.due(seven, keeper.current(NAME)), "six days left, seven asked");
    }

    @Test
    void theParserChecksTheRangeOfMinValidDays() {
        for (String bad : List.of("0", "61", "-1", "\"7\"")) {
            assertThrows(IllegalArgumentException.class, () -> with("\"min_valid_days\":" + bad + ","), bad);
        }
        assertEquals(1, with("\"min_valid_days\":1,").maintenance().certificate().minValidDays());
        assertEquals(60, with("\"min_valid_days\":60,").maintenance().certificate().minValidDays());
    }

    @Test
    void aCertificateNoLongerInTheFrameIsReportedAndNothingIsDeleted() throws Exception {
        CertificateKeeper keeper = issued();
        Manifest without = MaintenanceTest.manifest("{\"networks\":" + MaintenanceTest.NETWORKS + "}");
        // a route on time and a window that a crash left behind
        Files.writeString(traefik.resolve(CertificateKeeper.ROUTE_FILE), "http: {}\n");
        windows.open(without, "SHA256:x", "certificate", "left over");
        assertEquals(1, windows.open().size());

        CertificateKeeper.Outcome o = keeper.withdraw(without, "SHA256:x");
        assertEquals("not in frame", o.state());
        assertFalse(Files.exists(traefik.resolve(CertificateKeeper.ROUTE_FILE)), "route on time removed");
        assertTrue(windows.open().isEmpty(), "certificate window closed");
        assertTrue(windows.attached("infra-maintainer-a").isEmpty());
        for (String f : CertificateKeeper.files(NAME)) {
            if (f.startsWith("account") || f.startsWith(NAME)) {
                assertTrue(Files.exists(certs.resolve(f)), f + " is kept");
            }
        }
        assertEquals("not in frame", keeper.withdraw(without, "SHA256:x").state());
        assertEquals(1, journalLines("certificate not in frame").size(), "once in the journal");
    }

    @Test
    void withoutCertificateInTheFolderNothingIsReported() throws Exception {
        CertificateKeeper keeper = keeper(DOWN);
        Manifest without = MaintenanceTest.manifest("{\"networks\":" + MaintenanceTest.NETWORKS + "}");
        assertEquals("none", keeper.withdraw(without, "SHA256:x").state());
        assertTrue(journalLines().isEmpty());
    }

    @Test
    void answersOfAnotherCertificateCountAsMissing() throws Exception {
        CertificateKeeper keeper = issued();
        Manifest.Certificate c = MaintenanceTest.good().maintenance().certificate();
        assertFalse(keeper.due(c, keeper.current(NAME)));
        Files.writeString(certs.resolve(NAME + ".crt"), CertificateKeeperTest.selfSigned(Jws.newKey()));
        Optional<String> reason = keeper.dueReason(c, keeper.current(NAME));
        assertTrue(reason.orElseThrow().contains("does not belong"), reason.toString());
    }

    /** What a renewal has staged: new key, new crt, answers made for that crt. */
    private record Renewal(String key, String crt, String answers) {
    }

    private Renewal newRenewal() throws Exception {
        var pair = Jws.newKey();
        String crt = CertificateKeeperTest.selfSigned(pair, "261219120100Z", "361216120000Z");
        String answers = Json.write(Map.of("was", NAME, "mit_wem", "https://acme.example/dir",
                "crt_sha256", java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(crt.getBytes(java.nio.charset.StandardCharsets.US_ASCII)))));
        return new Renewal(CertificateKeeper.pem("PRIVATE KEY", pair.getPrivate().getEncoded()), crt, answers);
    }

    /** The folder as it is after the old renewal; returns the old files' state. */
    private CertificateKeeper withOldSet() throws Exception {
        CertificateKeeper keeper = issued();
        return keeper;
    }

    private void assertConsistentOrDue(CertificateKeeper keeper, Renewal r, boolean expectNew) throws Exception {
        Manifest m = MaintenanceTest.good();
        CertificateKeeper.Outcome o = keeper.maybeRenew(m, "SHA256:x");
        try (var files = Files.list(certs)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".new")), "nothing stays staged");
        }
        if (expectNew) {
            assertEquals("valid", o.state(), String.valueOf(o.problem()));
            assertEquals(r.key(), Files.readString(certs.resolve(NAME + ".key")));
            assertEquals(r.crt(), Files.readString(certs.resolve(NAME + ".crt")));
            assertEquals(CertificateKeeper.sha256(certs.resolve(NAME + ".crt")), keeper.answers(NAME).orElseThrow().get("crt_sha256"));
        } else {
            assertEquals("failed", o.state(), "a mismatch is fetched again, with a reason");
            assertTrue(journalLines("certificate due").stream().anyMatch(l ->
                    String.valueOf(((Map<?, ?>) l.get("detail")).get("reason")).contains("does not belong")));
        }
    }

    @Test
    void crashAfterPromotingTheCrtLeavesKeyCrtAndAnswersTogether() throws Exception {
        CertificateKeeper keeper = withOldSet();
        Renewal r = newRenewal();
        Files.writeString(certs.resolve(NAME + ".crt"), r.crt());
        Files.writeString(certs.resolve(NAME + ".key.new"), r.key());
        Files.writeString(certs.resolve(NAME + ".answers.json.new"), r.answers());
        assertConsistentOrDue(newKeeper(DOWN), r, true);
    }

    @Test
    void crashAfterPromotingTheAnswersLeavesKeyCrtAndAnswersTogether() throws Exception {
        CertificateKeeper keeper = withOldSet();
        Renewal r = newRenewal();
        Files.writeString(certs.resolve(NAME + ".crt"), r.crt());
        Files.writeString(certs.resolve(NAME + ".answers.json"), r.answers());
        Files.writeString(certs.resolve(NAME + ".key.new"), r.key());
        assertConsistentOrDue(newKeeper(DOWN), r, true);
    }

    @Test
    void crashBeforePromotingTheKeyWithOldAnswersFetchesAgainWithAReason() throws Exception {
        CertificateKeeper keeper = withOldSet();
        Renewal r = newRenewal();
        // the answers staged were lost or never matched: the crt is new, the answers are the old ones
        Files.writeString(certs.resolve(NAME + ".crt"), r.crt());
        Files.writeString(certs.resolve(NAME + ".key.new"), r.key());
        Files.writeString(certs.resolve(NAME + ".answers.json.new"), "{\"crt_sha256\":\"other\"}");
        assertConsistentOrDue(newKeeper(DOWN), r, false);
        assertEquals(r.key(), Files.readString(certs.resolve(NAME + ".key")), "the key that fits the crt is promoted anyway");
    }

    @Test
    void answersStagedForACrtThatWasNeverPromotedAreDropped() throws Exception {
        CertificateKeeper keeper = withOldSet();
        Renewal r = newRenewal();
        String oldCrt = Files.readString(certs.resolve(NAME + ".crt"));
        Files.writeString(certs.resolve(NAME + ".crt.new"), r.crt());
        Files.writeString(certs.resolve(NAME + ".key.new"), r.key());
        Files.writeString(certs.resolve(NAME + ".answers.json.new"), r.answers());
        CertificateKeeper.Outcome o = newKeeper(DOWN).maybeRenew(MaintenanceTest.good(), "SHA256:x");
        assertEquals("valid", o.state());
        assertEquals(oldCrt, Files.readString(certs.resolve(NAME + ".crt")));
        try (var files = Files.list(certs)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".new")));
        }
    }

    @Test
    void theVersionComesFromTheBuildResourceAndIsUnknownWithout() throws Exception {
        assertEquals("1.2.3", Main.parseVersion(new java.io.ByteArrayInputStream("version=1.2.3\n".getBytes())));
        assertEquals("unknown", Main.parseVersion(null));
        assertEquals("unknown", Main.parseVersion(new java.io.ByteArrayInputStream("version=${project.version}".getBytes())));
        assertEquals("unknown", Main.parseVersion(new java.io.ByteArrayInputStream("other=1".getBytes())));
        assertFalse(Main.VERSION.isBlank());
    }

    @Test
    void theNotInFrameLineIsWrittenAgainAfterTheCertificateWasBackInTheFrame() throws Exception {
        CertificateKeeper keeper = issued();
        Manifest without = MaintenanceTest.manifest("{\"networks\":" + MaintenanceTest.NETWORKS + "}");
        keeper.withdraw(without, "SHA256:x");
        keeper.withdraw(without, "SHA256:x");
        assertEquals(1, journalLines("certificate not in frame").size());
        assertEquals("valid", keeper.maybeRenew(MaintenanceTest.good(), "SHA256:x").state());
        keeper.withdraw(without, "SHA256:x");
        assertEquals(2, journalLines("certificate not in frame").size());
    }
}
