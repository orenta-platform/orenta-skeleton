package ch.orenta.maintainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Networks only in a window (E71): outside a window the maintainer hangs in its isolated network only. For a
 * purpose that the signed manifest allows (the certificate, the maintenance port) it attaches itself to the
 * network named there, for at most the minutes named there, and detaches afterwards. Every attach and detach
 * goes into the journal with purpose, reason and deadline (R46).
 *
 * <p>The open windows are recorded in {@code windows.json} in the folder shared by a and b, so that each of the
 * pair can see the other's windows: {@link #sweep} detaches any maintainer of the pair that hangs in a window
 * network without an open window or after its deadline, and reports that as an alarm. The maintainer never
 * widens its own frame: what is not in the manifest is refused. Every change (open, close, sweep) reads,
 * changes and writes windows.json under a lock on {@code windows.lock} in the same folder.
 */
final class NetworkWindows {

    static final String FILE = "windows.json";
    static final String LOCK_FILE = "windows.lock";

    /** An open window as recorded in the shared folder. */
    record Window(String container, String network, String purpose, String opened, String until, String reason) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("container", container);
            m.put("network", network);
            m.put("purpose", purpose);
            m.put("opened", opened);
            m.put("until", until);
            m.put("reason", reason);
            return m;
        }
    }

    private final ContainerEngine docker;
    private final Path file;
    private final String self;
    private final List<String> pair;
    private final Journal journal;
    private final Clock clock;

    NetworkWindows(ContainerEngine docker, Path sharedDir, String self, List<String> pair, Journal journal, Clock clock) {
        this.docker = docker;
        this.file = sharedDir.resolve(FILE);
        this.self = self;
        this.pair = List.copyOf(pair);
        this.journal = journal;
        this.clock = clock;
    }

    /** Work done while the lock on {@code windows.lock} is held. */
    private interface Locked<T> {
        T run() throws IOException;
    }

    /** One monitor per lock file inside this JVM: a file lock alone throws if two threads of one JVM take it. */
    private static final Map<Path, Object> MONITORS = new ConcurrentHashMap<>();

    /**
     * Runs {@code work} under the lock across processes and threads. Read, change and write of windows.json all
     * happen inside, so two maintainers of the pair never overwrite each other's change. The Docker calls (inspect,
     * connect, disconnect) run under the lock too, so that a window and the network state change together; a slow
     * Docker call therefore holds up the other maintainer's change for as long as it lasts.
     */
    private <T> T locked(Locked<T> work) throws IOException {
        Files.createDirectories(file.getParent());
        Path lockFile = file.resolveSibling(LOCK_FILE).toAbsolutePath().normalize();
        synchronized (MONITORS.computeIfAbsent(lockFile, k -> new Object())) {
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                return work.run();
            }
        }
    }

    /** Attaches this maintainer to the network of {@code purpose} as the manifest allows; returns the deadline. */
    Instant open(Manifest manifest, String actor, String purpose, String reason) throws IOException {
        Manifest.NetworkWindow w = manifest.maintenance().window(purpose)
                .orElseThrow(() -> new IOException("the manifest allows no network for purpose '" + purpose + "'"));
        Instant now = clock.instant();
        Instant until = now.plusSeconds(60L * w.maxMinutes());
        locked(() -> {
            List<Window> open = read();
            open.removeIf(x -> x.container().equals(self) && x.network().equals(w.network()));
            Window record = new Window(self, w.network(), purpose, now.toString(), until.toString(), reason);
            open.add(record);
            write(open);
            if (!attached(self).contains(w.network())) {
                Map<String, Object> endpoint = new LinkedHashMap<>();
                if (w.ipv4() != null) {
                    endpoint.put("IPAMConfig", Map.of("IPv4Address", w.ipv4()));
                }
                try {
                    docker.connect(w.network(), self, endpoint);
                } catch (IOException | RuntimeException e) {
                    try {
                        open.remove(record);
                        write(open);
                    } catch (IOException | RuntimeException again) {
                        e.addSuppressed(again);
                    }
                    throw e;
                }
            }
            return null;
        });
        journal(manifest, actor, "network attached", w.network(),
                Map.of("container", self, "purpose", purpose, "until", until.toString(), "reason", reason));
        return until;
    }

    /**
     * Detaches this maintainer from the network of {@code purpose} and closes the window. It goes by the entry in
     * windows.json as well as by the manifest: if a newer manifest no longer knows the purpose, the maintainer is
     * still detached, and that is journaled and alarmed.
     */
    void close(Manifest manifest, String actor, String purpose, String reason) throws IOException {
        Optional<Manifest.NetworkWindow> w = manifest.maintenance().window(purpose);
        List<String> detached = locked(() -> {
            List<Window> open = read();
            Set<String> networks = new LinkedHashSet<>();
            w.ifPresent(x -> networks.add(x.network()));
            for (Window x : open) {
                if (x.container().equals(self) && x.purpose().equals(purpose)) {
                    networks.add(x.network());
                }
            }
            List<String> done = new ArrayList<>();
            IOException failed = null;
            for (String network : networks) {
                try {
                    if (attached(self).contains(network)) {
                        docker.disconnect(network, self);
                    }
                    open.removeIf(x -> x.container().equals(self) && x.network().equals(network));
                    done.add(network);
                } catch (IOException | RuntimeException e) {
                    // the entry stays, so that the sweep sees the maintainer hang there
                    if (failed == null) {
                        failed = e instanceof IOException io ? io : new IOException(e);
                    } else {
                        failed.addSuppressed(e);
                    }
                }
            }
            write(open);
            if (failed != null) {
                throw failed;
            }
            return done;
        });
        for (String network : detached) {
            journal(manifest, actor, "network detached", network,
                    Map.of("container", self, "purpose", purpose, "reason", reason));
            if (w.isEmpty() || !w.get().network().equals(network)) {
                String message = self + " detached from " + network + ": the manifest no longer allows purpose '"
                        + purpose + "' there";
                journal(manifest, actor, "network detached, no longer in the manifest", network,
                        Map.of("container", self, "purpose", purpose, "reason", message));
                Main.log("alarm", Map.of("message", message));
            }
        }
    }

    /**
     * Detaches every maintainer of the pair from a window network it should not be in: no valid window, past the
     * deadline, or a window the current manifest no longer allows. The networks checked are those of the manifest,
     * those in windows.json, and so every network in which the pair hangs under an open entry. Only expired or no
     * longer allowed entries are removed: the entry of the other maintainer stays while its network is not yet
     * attached. Returns one alarm text per detach; an empty list means all is in order.
     */
    List<String> sweep(Manifest manifest, String actor) {
        try {
            return locked(() -> sweepLocked(manifest, actor));
        } catch (IOException e) {
            return List.of("windows.json: " + e.getMessage());
        }
    }

    private List<String> sweepLocked(Manifest manifest, String actor) {
        List<String> alarms = new ArrayList<>();
        List<Window> open;
        try {
            open = read();
        } catch (IOException e) {
            return List.of("windows.json unreadable: " + e.getMessage());
        }
        Instant now = clock.instant();
        Set<String> networks = new LinkedHashSet<>();
        for (Manifest.NetworkWindow w : manifest.maintenance().networks()) {
            networks.add(w.network());
        }
        for (Window x : open) {
            networks.add(x.network());
        }
        boolean changed = false;
        for (String container : pair) {
            List<String> nets;
            try {
                nets = attached(container);
            } catch (IOException e) {
                alarms.add(container + ": " + e.getMessage());
                continue;
            }
            for (String network : networks) {
                Optional<Window> rec = open.stream()
                        .filter(x -> x.container().equals(container) && x.network().equals(network)).findFirst();
                String problem = rec.isEmpty() ? "no open window" : problem(manifest, rec.get(), now);
                if (nets.contains(network) && problem != null) {
                    String purpose = rec.map(Window::purpose).orElseGet(() -> manifest.maintenance().networks().stream()
                            .filter(w -> w.network().equals(network)).map(Manifest.NetworkWindow::purpose).findFirst()
                            .orElse("unknown"));
                    try {
                        docker.disconnect(network, container);
                        alarms.add(container + " detached from " + network + ": " + problem);
                        journal(manifest, actor, "network detached by sweep", network,
                                Map.of("container", container, "purpose", purpose, "reason", problem));
                    } catch (IOException e) {
                        alarms.add(container + " hangs in " + network + " (" + problem + ") and could not be detached: "
                                + e.getMessage());
                        continue;
                    }
                }
                if (rec.isPresent() && problem != null) {
                    open.remove(rec.get());
                    changed = true;
                }
            }
        }
        if (changed) {
            try {
                write(open);
            } catch (IOException e) {
                alarms.add("windows.json not written: " + e.getMessage());
            }
        }
        return alarms;
    }

    /** Why an entry is no longer valid (past its deadline, not allowed by the manifest), or null if it is. */
    private static String problem(Manifest manifest, Window rec, Instant now) {
        if (now.isAfter(Instant.parse(rec.until()))) {
            return "past its deadline " + rec.until();
        }
        boolean allowed = manifest.maintenance().window(rec.purpose())
                .map(w -> w.network().equals(rec.network())).orElse(false);
        return allowed ? null : "the manifest no longer allows purpose '" + rec.purpose() + "' in " + rec.network();
    }

    /** The open windows, for the status line. */
    List<Window> open() {
        try {
            return read();
        } catch (IOException e) {
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    List<String> attached(String container) throws IOException {
        Optional<Map<String, Object>> c = docker.inspect(container);
        if (c.isEmpty()) {
            return List.of();
        }
        if (c.get().get("NetworkSettings") instanceof Map<?, ?> settings
                && settings.get("Networks") instanceof Map<?, ?> nets) {
            return new ArrayList<>((java.util.Set<String>) nets.keySet());
        }
        return List.of();
    }

    private List<Window> read() throws IOException {
        if (!Files.isRegularFile(file)) {
            return new ArrayList<>();
        }
        List<Window> out = new ArrayList<>();
        if (!(Json.parse(Files.readString(file, StandardCharsets.UTF_8)) instanceof List<?> list)) {
            throw new IOException(FILE + " is not a list");
        }
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                out.add(new Window(String.valueOf(m.get("container")), String.valueOf(m.get("network")),
                        String.valueOf(m.get("purpose")), String.valueOf(m.get("opened")),
                        String.valueOf(m.get("until")), String.valueOf(m.get("reason"))));
            }
        }
        return out;
    }

    private void write(List<Window> windows) throws IOException {
        Files.createDirectories(file.getParent());
        // one temporary file per instance: even without the lock two maintainers never share it
        Path tmp = file.resolveSibling("." + FILE + "." + self + ".tmp");
        Files.writeString(tmp, Json.write(windows.stream().map(Window::toMap).toList()), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void journal(Manifest m, String actor, String what, String target, Map<String, ?> detail) {
        if (journal == null) {
            return;
        }
        try {
            journal.append(new Journal.Entry(what, target, m.version(), actor, "network-window", detail));
        } catch (IOException e) {
            Main.log("journal", Map.of("problem", e.getMessage()));
        }
    }
}
