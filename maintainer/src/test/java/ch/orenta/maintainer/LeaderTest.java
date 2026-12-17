package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LeaderTest {

    @TempDir
    Path dir;

    /** Holds the lock in another process, like the other maintainer of the pair. */
    public static void main(String[] args) throws Exception {
        Leader other = new Leader(Path.of(args[0]), "b");
        System.out.println(other.tryLead() ? "leads" : "waits");
        System.out.flush();
        new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
        other.close();
    }

    @Test
    void onlyOneOfTwoProcessesLeadsAndTheOtherTakesOver() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process other = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                LeaderTest.class.getName(), dir.toString()).redirectErrorStream(true).start();
        try {
            String first = new BufferedReader(new InputStreamReader(other.getInputStream(), StandardCharsets.UTF_8))
                    .lines().filter(l -> l.equals("leads") || l.equals("waits")).findFirst().orElse("");
            assertEquals("leads", first);

            try (Leader a = new Leader(dir, "a")) {
                assertFalse(a.tryLead());
                other.getOutputStream().write('\n');
                other.getOutputStream().flush();
                assertTrue(other.waitFor(20, TimeUnit.SECONDS));
                assertTrue(a.tryLead());
                assertTrue(a.leads());
                assertEquals("a", Files.readString(dir.resolve(Leader.LOCK_FILE)).trim());
            }
        } finally {
            other.destroyForcibly();
        }
    }
}
