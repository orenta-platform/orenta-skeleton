package ch.orenta.maintainer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The maintainer's local journal: one JSON line per change on the host, only ever appended (R46).
 * Each line answers what (what, target), when (time), by whom (actor: fingerprint of the key that
 * signed the manifest), on whose order (cause: the manifest version) and with what (tool: the mode).
 * Values of secrets never appear here, only names.
 */
final class Journal {

    static final String FILE = "journal.jsonl";

    private final Path file;
    private final String maintainerId;

    Journal(Path sharedDir, String maintainerId) {
        this.file = sharedDir.resolve(FILE);
        this.maintainerId = maintainerId;
    }

    record Entry(String what, String target, long manifestVersion, String actor, String tool, Map<String, ?> detail) {
    }

    void append(Entry e) throws IOException {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("time", Instant.now().toString());
        line.put("what", e.what());
        line.put("target", e.target());
        line.put("cause", "manifest " + e.manifestVersion());
        line.put("actor", e.actor());
        line.put("tool", e.tool());
        line.put("by", "infra-maintainer-" + maintainerId);
        if (e.detail() != null && !e.detail().isEmpty()) {
            line.put("detail", e.detail());
        }
        byte[] bytes = (Json.write(line) + "\n").getBytes(StandardCharsets.UTF_8);
        Files.createDirectories(file.getParent());
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                ch.write(buffer);
            }
            ch.force(true);
        }
    }
}
