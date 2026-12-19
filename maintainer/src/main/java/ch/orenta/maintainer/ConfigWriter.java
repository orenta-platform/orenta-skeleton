package ch.orenta.maintainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Writes the configuration files of the manifest (E50) into the folders mounted for their area, e.g.
 * the routes for api and /mcp into the folder of Traefik's file provider. Only files named
 * {@code orenta-*} are touched: a file is written when its content differs and removed when the
 * manifest no longer lists it; files named {@code orenta-maint-*} are the maintainer's own (e.g. the route on
 * time for the certificate of the maintenance port, E71) and are left alone here. A folder is mounted, never a single file, and a file is replaced by
 * writing a temporary file in the same folder and moving it over, so readers like Traefik always see a
 * whole file. Every write and removal goes into the journal.
 */
final class ConfigWriter {

    private final Map<String, Path> areas;
    private final Journal journal;

    ConfigWriter(Map<String, Path> areas, Journal journal) {
        this.areas = Map.copyOf(areas);
        this.journal = journal;
    }

    record Outcome(List<String> written, List<String> removed, String problem) {
        boolean changed() {
            return !written.isEmpty() || !removed.isEmpty();
        }
    }

    Outcome reconcile(Manifest manifest, String actor) {
        List<String> written = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        Map<String, Map<String, String>> wanted = new HashMap<>();
        for (Manifest.ConfigFile f : manifest.files()) {
            wanted.computeIfAbsent(f.area(), a -> new HashMap<>()).put(f.name(), f.content());
        }
        Set<String> all = new TreeSet<>(areas.keySet());
        all.addAll(wanted.keySet());
        for (String area : all) {
            Path dir = areas.get(area);
            Map<String, String> files = wanted.getOrDefault(area, Map.of());
            if (dir == null) {
                problems.add("files for area '" + area + "' but no folder mounted for it");
                continue;
            }
            if (!Files.isDirectory(dir)) {
                problems.add("folder of area '" + area + "' missing: " + dir);
                continue;
            }
            try {
                for (Map.Entry<String, String> e : new java.util.TreeMap<>(files).entrySet()) {
                    if (write(dir.resolve(e.getKey()), e.getValue())) {
                        written.add(area + "/" + e.getKey());
                        journal.append(new Journal.Entry("config written", area + "/" + e.getKey(), manifest.version(),
                                actor, "files", Map.of("file", dir.resolve(e.getKey()).toString(),
                                "sha256", sha256(e.getValue()))));
                    }
                }
                try (Stream<Path> listing = Files.list(dir)) {
                    for (Path p : listing.sorted().toList()) {
                        String name = p.getFileName().toString();
                        if (Files.isRegularFile(p) && Manifest.FILE_NAME.matcher(name).matches() && !files.containsKey(name)
                                && !name.startsWith(Manifest.OWN_PREFIX)) {
                            Files.delete(p);
                            removed.add(area + "/" + name);
                            journal.append(new Journal.Entry("config removed", area + "/" + name, manifest.version(),
                                    actor, "files", Map.of("file", p.toString())));
                        }
                    }
                }
            } catch (IOException e) {
                problems.add("area '" + area + "': " + e.getMessage());
            }
        }
        return new Outcome(written, removed, problems.isEmpty() ? null : String.join("; ", problems));
    }

    static String sha256(String text) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes only if the content differs; true if written. */
    static boolean write(Path file, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (Files.isRegularFile(file) && java.util.Arrays.equals(Files.readAllBytes(file), bytes)) {
            return false;
        }
        Path tmp = file.resolveSibling("." + file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r--r--")));
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        return true;
    }
}
