package ch.orenta.maintainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Networks only in a window (E71): outside a window the maintainer hangs in its isolated network only. For a
 * purpose that the signed manifest allows (the certificate, the maintenance port) it attaches itself to the
 * network named there, for at most the minutes named there, and detaches afterwards. Every attach and detach
 * goes into the journal with purpose, reason and deadline (R46).
 *
 * <p>The open windows are recorded in {@code windows.json} in the folder shared by a and b, so that each of the
 * pair can see the other's windows: {@link #sweep} detaches any maintainer of the pair that hangs in a window
 * network without an open window or after its deadline, and reports that as an alarm. The maintainer never
 * widens its own frame: what is not in the manifest is refused.
 */
final class NetworkWindows {

    static final String FILE = "windows.json";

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

    /** Attaches this maintainer to the network of {@code purpose} as the manifest allows; returns the deadline. */
    synchronized Instant open(Manifest manifest, String actor, String purpose, String reason) throws IOException {
        Manifest.NetworkWindow w = manifest.maintenance().window(purpose)
                .orElseThrow(() -> new IOException("the manifest allows no network for purpose '" + purpose + "'"));
        Instant now = clock.instant();
        Instant until = now.plusSeconds(60L * w.maxMinutes());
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
            } catch (IOException e) {
                open.remove(record);
                write(open);
                throw e;
            }
        }
        journal(manifest, actor, "network attached", w.network(),
                Map.of("container", self, "purpose", purpose, "until", until.toString(), "reason", reason));
        return until;
    }

    /** Detaches this maintainer from the network of {@code purpose} and closes the window. */
    synchronized void close(Manifest manifest, String actor, String purpose, String reason) throws IOException {
        Optional<Manifest.NetworkWindow> w = manifest.maintenance().window(purpose);
        if (w.isEmpty()) {
            return;
        }
        String network = w.get().network();
        if (attached(self).contains(network)) {
            docker.disconnect(network, self);
        }
        List<Window> open = read();
        open.removeIf(x -> x.container().equals(self) && x.network().equals(network));
        write(open);
        journal(manifest, actor, "network detached", network, Map.of("container", self, "purpose", purpose, "reason", reason));
    }

    /**
     * Detaches every maintainer of the pair from a window network it should not be in: no open window, or past
     * the deadline. Returns one alarm text per detach; an empty list means all is in order.
     */
    synchronized List<String> sweep(Manifest manifest, String actor) {
        List<String> alarms = new ArrayList<>();
        List<Window> open;
        try {
            open = read();
        } catch (IOException e) {
            return List.of("windows.json unreadable: " + e.getMessage());
        }
        Instant now = clock.instant();
        boolean changed = false;
        for (String container : pair) {
            List<String> nets;
            try {
                nets = attached(container);
            } catch (IOException e) {
                alarms.add(container + ": " + e.getMessage());
                continue;
            }
            for (Manifest.NetworkWindow w : manifest.maintenance().networks()) {
                Optional<Window> rec = open.stream()
                        .filter(x -> x.container().equals(container) && x.network().equals(w.network())).findFirst();
                boolean overdue = rec.isPresent() && now.isAfter(Instant.parse(rec.get().until()));
                if (nets.contains(w.network()) && (rec.isEmpty() || overdue)) {
                    String why = rec.isEmpty() ? "no open window" : "past its deadline " + rec.get().until();
                    try {
                        docker.disconnect(w.network(), container);
                        alarms.add(container + " detached from " + w.network() + ": " + why);
                        journal(manifest, actor, "network detached by sweep", w.network(),
                                Map.of("container", container, "purpose", w.purpose(), "reason", why));
                    } catch (IOException e) {
                        alarms.add(container + " hangs in " + w.network() + " (" + why + ") and could not be detached: "
                                + e.getMessage());
                    }
                }
                if (rec.isPresent() && (overdue || !nets.contains(w.network()))) {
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

    /** The open windows, for the status line. */
    synchronized List<Window> open() {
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
        Path tmp = file.resolveSibling("." + FILE + ".tmp");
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
