package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigWriterTest {

    @TempDir
    Path dir;

    private static String manifest(String files) {
        return """
                {"manifest":"orenta-infra","version":9,"targets":[],"files":%s}
                """.formatted(files);
    }

    @Test
    void writesOnlyOrentaFilesAndRemovesWhatIsNoLongerListed() throws Exception {
        Path traefik = Files.createDirectory(dir.resolve("traefik"));
        Files.writeString(traefik.resolve("dynamic.yml"), "foreign: true\n");
        Files.writeString(traefik.resolve("orenta-old.yml"), "old: true\n");
        Journal journal = new Journal(Files.createDirectory(dir.resolve("shared")), "a");
        ConfigWriter w = new ConfigWriter(Map.of("traefik", traefik), journal);

        Manifest m = Manifest.parse(manifest("[{\"area\":\"traefik\",\"name\":\"orenta-dev.yml\",\"content\":\"http: {}\\n\"}]"));
        ConfigWriter.Outcome first = w.reconcile(m, "SHA256:x");
        assertNull(first.problem());
        assertEquals(List.of("traefik/orenta-dev.yml"), first.written());
        assertEquals(List.of("traefik/orenta-old.yml"), first.removed());
        assertEquals("http: {}\n", Files.readString(traefik.resolve("orenta-dev.yml")));
        assertTrue(Files.exists(traefik.resolve("dynamic.yml")), "files of others stay");
        assertFalse(Files.exists(traefik.resolve(".orenta-dev.yml.tmp")));

        ConfigWriter.Outcome second = w.reconcile(m, "SHA256:x");
        assertFalse(second.changed(), "unchanged content is not written again");
        String log = Files.readString(dir.resolve("shared").resolve("journal.jsonl"));
        assertEquals(2L, log.lines().count(), "one journal line per write and per removal");
    }

    @Test
    void areaWithoutFolderIsAProblem() {
        ConfigWriter w = new ConfigWriter(Map.of(), null);
        Manifest m = Manifest.parse(manifest("[{\"area\":\"traefik\",\"name\":\"orenta-dev.yml\",\"content\":\"x\"}]"));
        assertNotNull(w.reconcile(m, "SHA256:x").problem());
    }

    @Test
    void namesAndAreasAreChecked() {
        for (String bad : List.of(
                "[{\"area\":\"traefik\",\"name\":\"dynamic.yml\",\"content\":\"x\"}]",
                "[{\"area\":\"traefik\",\"name\":\"orenta-../x.yml\",\"content\":\"x\"}]",
                "[{\"area\":\"../etc\",\"name\":\"orenta-x.yml\",\"content\":\"x\"}]",
                "[{\"area\":\"traefik\",\"name\":\"orenta-x.yml\"}]",
                "[{\"area\":\"traefik\",\"name\":\"orenta-x.yml\",\"content\":\"a\"},{\"area\":\"traefik\",\"name\":\"orenta-x.yml\",\"content\":\"b\"}]")) {
            assertThrows(IllegalArgumentException.class, () -> Manifest.parse(manifest(bad)), bad);
        }
    }
}
