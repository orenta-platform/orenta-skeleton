package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.orenta.signature.SshSignatureVerifier;
import ch.orenta.signature.TrustAnchors;
import ch.orenta.signature.TrustedKey;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Fixtures in src/test/resources/manifest are signed with a throwaway key (private part not kept). */
class ManifestStoreTest {

    @TempDir
    Path dir;

    private Path config;
    private Path state;
    private ManifestStore store;
    private SshSignatureVerifier verifier;

    @BeforeEach
    void setUp() throws Exception {
        TrustedKey key = TrustedKey.parse("test_main", new String(fixture("main.pub")));
        config = Files.createDirectories(dir.resolve("config"));
        state = dir.resolve("state");
        verifier = new SshSignatureVerifier(TrustAnchors.of(List.of(key)));
        store = new ManifestStore(verifier,
                config.resolve("infra-manifest.json"), config.resolve("infra-manifest.json.sig"), state);
    }

    @Test
    void acceptsSignedManifestAndKeepsIt() throws Exception {
        place("v1.json", "v1.json.sig");
        ManifestStore.Result first = store.load();
        assertEquals(1, first.manifest().orElseThrow().version());
        assertEquals("config", first.source());
        assertTrue(Files.exists(state.resolve(ManifestStore.STATE_FILE)));

        Files.delete(config.resolve("infra-manifest.json"));
        ManifestStore.Result second = store.load();
        assertEquals(1, second.manifest().orElseThrow().version());
        assertEquals("state", second.source());
    }

    @Test
    void doesNothingWithoutValidManifest() throws Exception {
        assertTrue(store.load().manifest().isEmpty());
        place("v1.json", "v2.json.sig");
        ManifestStore.Result r = store.load();
        assertTrue(r.manifest().isEmpty());
        assertTrue(r.note().contains("rejected"));
    }

    @Test
    void rejectsSignatureForOtherNamespace() throws Exception {
        place("v1-package.json", "v1-package.json.sig");
        assertTrue(store.load().note().contains("namespace"));
    }

    @Test
    void neverGoesBackToAnOlderVersion() throws Exception {
        place("v2.json", "v2.json.sig");
        assertEquals(2, store.load().manifest().orElseThrow().version());
        place("v1.json", "v1.json.sig");
        ManifestStore.Result r = store.load();
        assertEquals(2, r.manifest().orElseThrow().version());
        assertTrue(r.note().contains("lower"));
    }

    @Test
    void rejectsSameVersionWithOtherContent() throws Exception {
        place("v1.json", "v1.json.sig");
        store.load();
        place("v1-other.json", "v1-other.json.sig");
        ManifestStore.Result r = store.load();
        assertEquals("postgres", r.manifest().orElseThrow().targets().get(0).name());
        assertTrue(r.note().contains("same version"));
    }

    @Test
    void rejectsEmptyDigestEvenWhenSigned() throws Exception {
        place("v1.json", "v1.json.sig");
        store.load();
        place("v3-empty-digest.json", "v3-empty-digest.json.sig");
        ManifestStore.Result r = store.load();
        assertEquals(1, r.manifest().orElseThrow().version());
        assertTrue(r.note().contains("digest"));
    }

    @Test
    void ignoresDamagedStateFile() throws Exception {
        Files.createDirectories(state);
        Files.writeString(state.resolve(ManifestStore.STATE_FILE), "{\"manifest\":\"AAAA\",\"signature\":\"x\"}");
        place("v1.json", "v1.json.sig");
        assertEquals(1, store.load().manifest().orElseThrow().version());
    }

    private Journal journal;

    private ManifestStore journaled() {
        journal = new Journal(dir.resolve("shared"), "a");
        return new ManifestStore(verifier, config.resolve("infra-manifest.json"),
                config.resolve("infra-manifest.json.sig"), state, journal);
    }

    private List<java.util.Map<String, Object>> lines() throws IOException {
        Path f = dir.resolve("shared").resolve(Journal.FILE);
        List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        if (Files.exists(f)) {
            for (String l : Files.readAllLines(f)) {
                out.add(Json.parseObject(l));
            }
        }
        return out;
    }

    private static String reason(java.util.Map<String, Object> line) {
        return String.valueOf(((java.util.Map<?, ?>) line.get("detail")).get("reason"));
    }

    @Test
    void journalsAcceptanceWithVersionsHashAndKey() throws Exception {
        ManifestStore s = journaled();
        place("v1.json", "v1.json.sig");
        ManifestStore.Result r = s.load();
        place("v2.json", "v2.json.sig");
        ManifestStore.Result r2 = s.load();
        List<java.util.Map<String, Object>> lines = lines();
        assertEquals(2, lines.size());
        java.util.Map<String, Object> second = lines.get(1);
        assertEquals("manifest accepted", second.get("what"));
        assertEquals("manifest", second.get("tool"));
        assertEquals("manifest 2", second.get("cause"));
        java.util.Map<?, ?> d = (java.util.Map<?, ?>) second.get("detail");
        assertEquals(1L, d.get("old_version"));
        assertEquals(2L, d.get("new_version"));
        assertEquals(r2.signer(), d.get("key"));
        assertEquals(sha256(fixture("v2.json")), d.get("sha256"));
        assertEquals(r.signer(), r2.signer());
    }

    @Test
    void journalsRejectionWithReasonOnceNotEveryRound() throws Exception {
        ManifestStore s = journaled();
        place("v2.json", "v2.json.sig");
        s.load();
        place("v1.json", "v1.json.sig");
        for (int i = 0; i < 5; i++) {
            s.load();
        }
        List<java.util.Map<String, Object>> lines = lines();
        assertEquals(2, lines.size(), "accepted once, rejected once, five rounds");
        assertEquals("manifest rejected", lines.get(1).get("what"));
        assertTrue(reason(lines.get(1)).contains("older version"), reason(lines.get(1)));
        place("v1.json", "v2.json.sig");
        s.load();
        List<java.util.Map<String, Object>> after = lines();
        assertEquals(3, after.size());
        assertEquals("manifest rejected", after.get(2).get("what"));
        assertTrue(reason(after.get(2)).length() > 0, "invalid signature has a reason");
        assertEquals("manifest 2", after.get(2).get("cause"), "the manifest in force stays the cause");
    }

    @Test
    void journalsSameVersionWithOtherContentAsRejected() throws Exception {
        ManifestStore s = journaled();
        place("v1.json", "v1.json.sig");
        s.load();
        place("v1-other.json", "v1-other.json.sig");
        s.load();
        s.load();
        List<java.util.Map<String, Object>> lines = lines();
        assertEquals(2, lines.size());
        assertTrue(reason(lines.get(1)).contains("same version 1 with other content"), reason(lines.get(1)));
    }

    @Test
    void unchangedWritesOneLineAfterTheStartNotOnePerRound() throws Exception {
        place("v1.json", "v1.json.sig");
        journaled().load();
        assertEquals(1, lines().size());
        ManifestStore restarted = journaled();
        for (int i = 0; i < 10; i++) {
            restarted.load();
        }
        List<java.util.Map<String, Object>> lines = lines();
        assertEquals(2, lines.size(), "one line for the first round after the restart");
        assertEquals("manifest unchanged", lines.get(1).get("what"));
    }

    @Test
    void aFailedJournalWriteIsTriedAgainAtTheNextRound() throws Exception {
        ManifestStore s = journaled();
        Path file = dir.resolve("shared").resolve(Journal.FILE);
        Files.createDirectories(file); // appending to a directory fails
        place("v1.json", "v1.json.sig");
        assertEquals(1L, s.load().manifest().orElseThrow().version(), "the manifest is taken although the journal fails");
        Files.delete(file);
        s.load();
        List<java.util.Map<String, Object>> lines = lines();
        assertEquals(1, lines.size(), "the line that failed is written when the journal works again");
    }

    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void manifestRules() {
        assertThrows(IllegalArgumentException.class, () -> Manifest.parse(
                "{\"manifest\":\"orenta-infra\",\"version\":1,\"targets\":[{\"name\":\"a\",\"mode\":\"observe\"},"
                        + "{\"name\":\"a\",\"mode\":\"observe\"}]}"));
        assertThrows(IllegalArgumentException.class, () -> Manifest.parse(
                "{\"manifest\":\"orenta-infra\",\"version\":1,\"targets\":[{\"name\":\"a\",\"mode\":\"delete\"}]}"));
        assertThrows(IllegalArgumentException.class, () -> Manifest.parse(
                "{\"manifest\":\"orenta-infra\",\"version\":1,\"targets\":[{\"name\":\"a\",\"mode\":\"update\","
                        + "\"image\":\"traefik\",\"digest\":\"sha256:" + "a".repeat(64) + "\"}]}"));
        assertThrows(IllegalArgumentException.class, () -> Manifest.parse(
                "{\"manifest\":\"orenta-infra\",\"version\":1,\"targets\":[{\"name\":\"a\",\"mode\":\"observe\","
                        + "\"config\":\"/x.yaml\",\"config_sha256\":\"\"}]}"));
        assertThrows(IllegalArgumentException.class, () -> Manifest.parse(
                "{\"manifest\":\"other\",\"version\":1,\"targets\":[]}"));
        assertThrows(IllegalArgumentException.class, () -> Manifest.parse(
                "{\"manifest\":\"orenta-infra\",\"version\":0,\"targets\":[]}"));
    }

    private void place(String manifest, String sig) throws IOException {
        Files.write(config.resolve("infra-manifest.json"), fixture(manifest));
        Files.write(config.resolve("infra-manifest.json.sig"), fixture(sig));
    }

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = ManifestStoreTest.class.getResourceAsStream("/manifest/" + name)) {
            if (in == null) {
                throw new IOException("missing fixture " + name);
            }
            return in.readAllBytes();
        }
    }
}
