package ch.orenta.maintainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Mode managed: the maintainer creates the container itself from the template in the signed manifest
 * (E25). It acts when the container is missing, still belongs to Compose (the step after adopt), or was
 * made from another template. Replacing goes with a fallback: the old container is stopped and renamed
 * to {@code <name>-pre-managed}, the new one created and started; if it is not healthy in time, the new
 * one is removed and the old one renamed back and started. The old container stays stopped as a second
 * fallback; the owner removes it. The maintainer removes only containers it created itself.
 */
final class Manager {

    static final String SUFFIX_OLD = "-pre-managed";
    static final String LABEL_TEMPLATE = "orenta.template";
    static final String LABEL_BY = "orenta.managed-by";

    /** Keys a template may have; anything else is refused instead of being ignored. */
    static final Set<String> TEMPLATE_KEYS = Set.of("env", "env_file", "entrypoint", "cmd", "user", "working_dir",
            "healthcheck", "stop_signal", "labels", "mounts", "ports", "networks", "network_mode", "restart",
            "cap_add", "cap_drop", "security_opt", "tmpfs", "extra_hosts", "sysctls", "dns", "read_only", "init",
            "privileged", "memory", "nano_cpus", "pids_limit", "shm_size", "log");

    /** How long to wait and how often to look when checking the new container. */
    record Patience(long healthySeconds, long maxSeconds, long stepMillis) {
        static final Patience DEFAULT = new Patience(60, 180, 5_000);
    }

    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    record Outcome(boolean changed, String problem) {
        static final Outcome NOTHING = new Outcome(false, null);
    }

    private final ContainerEngine docker;
    private final Journal journal;
    private final Patience patience;
    private final Sleeper sleeper;

    Manager(ContainerEngine docker, Journal journal, Patience patience, Sleeper sleeper) {
        this.docker = docker;
        this.journal = journal;
        this.patience = patience;
        this.sleeper = sleeper;
    }

    Outcome reconcile(Manifest.Target t, long version, String actor) {
        if (!t.wanted()) {
            return Outcome.NOTHING;
        }
        String ref = t.image() + "@" + t.digest();
        String hash;
        Map<String, Object> body;
        try {
            hash = templateHash(t);
            body = createBody(t, ref, hash, readEnvFile(t));
        } catch (IllegalArgumentException | IOException e) {
            return new Outcome(false, "managed: template: " + e.getMessage());
        }

        Optional<Map<String, Object>> current;
        try {
            current = docker.inspect(t.name());
        } catch (IOException e) {
            return new Outcome(false, "managed: docker: " + e.getMessage());
        }
        if (current.isPresent()) {
            Map<String, Object> labels = map(map(current.get().get("Config")).get("Labels"));
            boolean compose = labels.keySet().stream().anyMatch(k -> k.startsWith("com.docker.compose."));
            boolean ours = "infra-maintainer".equals(labels.get(LABEL_BY));
            if (!compose && !ours) {
                return new Outcome(false, "managed: container was made neither by Compose nor by the maintainer; not touched");
            }
            if (ours && hash.equals(labels.get(LABEL_TEMPLATE))) {
                return Outcome.NOTHING;
            }
        }
        String old = t.name() + SUFFIX_OLD;
        try {
            if (current.isPresent() && docker.inspect(old).isPresent()) {
                return new Outcome(false, "managed: " + old + " still exists from an earlier change; remove it first");
            }
            if (!docker.imageExists(ref)) {
                docker.pull(ref);
                note("image pulled", t, version, actor, Map.of("image", ref));
            }
        } catch (IOException e) {
            return new Outcome(false, "managed: " + e.getMessage());
        }

        boolean replaced = false;
        try {
            if (current.isPresent()) {
                docker.stop(t.name(), 30);
                docker.rename(t.name(), old);
                replaced = true;
                note("stopped and renamed", t, version, actor, Map.of("to", old));
            }
            String id = docker.create(t.name(), body);
            for (Map.Entry<String, Map<String, Object>> net : extraNetworks(t).entrySet()) {
                docker.connect(net.getKey(), id, net.getValue());
            }
            docker.start(t.name());
            note("created and started", t, version, actor, Map.of("image", ref, "template", hash));
            String unhealthy = waitHealthy(t.name());
            if (unhealthy == null) {
                note("healthy", t, version, actor, replaced ? Map.of("fallback", old) : Map.of());
                return new Outcome(true, null);
            }
            return rollBack(t, version, actor, replaced, old, unhealthy);
        } catch (IOException | RuntimeException e) {
            return rollBack(t, version, actor, replaced, old, e.getMessage());
        }
    }

    private Outcome rollBack(Manifest.Target t, long version, String actor, boolean replaced, String old, String why) {
        List<String> steps = new ArrayList<>();
        try {
            if (docker.inspect(t.name()).map(c -> isOurs(c)).orElse(false)) {
                docker.remove(t.name());
                steps.add("new container removed");
            }
            if (replaced) {
                docker.rename(old, t.name());
                docker.start(t.name());
                steps.add("old container back");
            }
            note("rolled back", t, version, actor, Map.of("reason", why, "steps", steps));
            return new Outcome(true, "managed: rolled back: " + why);
        } catch (IOException | RuntimeException e) {
            note("roll back failed", t, version, actor, Map.of("reason", why, "steps", steps, "error", String.valueOf(e.getMessage())));
            return new Outcome(true, "managed: ROLL BACK FAILED after '" + why + "': " + e.getMessage());
        }
    }

    /** Null when healthy: with a healthcheck "healthy", without one running for healthySeconds without restart. */
    private String waitHealthy(String name) throws IOException {
        long waited = 0;
        long runningSince = -1;
        while (waited <= patience.maxSeconds() * 1000) {
            Map<String, Object> c = docker.inspect(name).orElse(null);
            if (c == null) {
                return "container disappeared";
            }
            Map<String, Object> state = map(c.get("State"));
            String status = String.valueOf(state.get("Status"));
            Object restarts = c.get("RestartCount");
            if (restarts instanceof Long r && r > 0) {
                return "restarted " + r + " times";
            }
            if (!"running".equals(status)) {
                if ("exited".equals(status) || "dead".equals(status)) {
                    return "not running (" + status + ", exit " + state.get("ExitCode") + ")";
                }
                runningSince = -1;
            } else if (state.get("Health") instanceof Map<?, ?> h) {
                String health = String.valueOf(h.get("Status"));
                if ("healthy".equals(health)) {
                    return null;
                }
                if ("unhealthy".equals(health)) {
                    return "unhealthy";
                }
            } else {
                if (runningSince < 0) {
                    runningSince = waited;
                }
                if (waited - runningSince >= patience.healthySeconds() * 1000) {
                    return null;
                }
            }
            try {
                sleeper.sleep(patience.stepMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
            waited += patience.stepMillis();
        }
        return "not healthy within " + patience.maxSeconds() + " s";
    }

    private void note(String what, Manifest.Target t, long version, String actor, Map<String, ?> detail) {
        try {
            journal.append(new Journal.Entry(what, t.name(), version, actor, "managed", detail));
        } catch (IOException e) {
            Main.log("journal", Map.of("problem", String.valueOf(e.getMessage())));
        }
    }

    // ---------------------------------------------------------------- template → Docker (pure)

    /** SHA-256 of image, digest and template; it goes on the container as a label. */
    static String templateHash(Manifest.Target t) {
        Map<String, Object> canonical = new TreeMap<>();
        canonical.put("image", t.image());
        canonical.put("digest", t.digest());
        canonical.put("template", sorted(t.template()));
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(Json.write(canonical).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The values of the env file of an adopted service, never logged. */
    static Map<String, String> readEnvFile(Manifest.Target t) throws IOException {
        Object file = t.template().get("env_file");
        if (file == null) {
            return Map.of();
        }
        Map<String, String> env = new TreeMap<>();
        for (String line : Files.readAllLines(Path.of(String.valueOf(file)), StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new IOException("env file " + file + ": line without '='");
            }
            env.put(line.substring(0, eq), line.substring(eq + 1));
        }
        return env;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> createBody(Manifest.Target t, String ref, String hash, Map<String, String> secrets) {
        Map<String, Object> tpl = t.template();
        for (String key : tpl.keySet()) {
            if (!TEMPLATE_KEYS.contains(key)) {
                throw new IllegalArgumentException("unknown key '" + key + "'");
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("Image", ref);
        Map<String, String> env = new TreeMap<>();
        map(tpl.get("env")).forEach((k, v) -> env.put(k, String.valueOf(v)));
        env.putAll(secrets);
        if (!env.isEmpty()) {
            body.put("Env", env.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList());
        }
        copy(tpl, "cmd", body, "Cmd");
        copy(tpl, "entrypoint", body, "Entrypoint");
        copy(tpl, "user", body, "User");
        copy(tpl, "working_dir", body, "WorkingDir");
        copy(tpl, "healthcheck", body, "Healthcheck");
        copy(tpl, "stop_signal", body, "StopSignal");
        Map<String, Object> labels = new TreeMap<>(map(tpl.get("labels")));
        labels.put(LABEL_TEMPLATE, hash);
        labels.put(LABEL_BY, "infra-maintainer");
        body.put("Labels", labels);

        Map<String, Object> host = new LinkedHashMap<>();
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (Object o : list(tpl.get("mounts"))) {
            Map<String, Object> m = map(o);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("Type", m.get("type"));
            out.put("Source", m.get("source"));
            out.put("Target", m.get("target"));
            out.put("ReadOnly", Boolean.TRUE.equals(m.get("read_only")));
            mounts.add(out);
        }
        if (!mounts.isEmpty()) {
            host.put("Mounts", mounts);
        }
        Map<String, Object> exposed = new TreeMap<>();
        Map<String, List<Map<String, Object>>> bindings = new TreeMap<>();
        for (Object o : list(tpl.get("ports"))) {
            Map<String, Object> p = map(o);
            String key = p.get("container") + "/" + (p.get("protocol") == null ? "tcp" : p.get("protocol"));
            exposed.put(key, Map.of());
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("HostIp", p.get("host_ip") == null ? "" : p.get("host_ip"));
            b.put("HostPort", p.get("host_port") == null ? "" : String.valueOf(p.get("host_port")));
            bindings.computeIfAbsent(key, k -> new ArrayList<>()).add(b);
        }
        if (!exposed.isEmpty()) {
            body.put("ExposedPorts", exposed);
            host.put("PortBindings", bindings);
        }
        if (tpl.get("restart") != null) {
            host.put("RestartPolicy", Map.of("Name", tpl.get("restart")));
        }
        copy(tpl, "cap_add", host, "CapAdd");
        copy(tpl, "cap_drop", host, "CapDrop");
        copy(tpl, "security_opt", host, "SecurityOpt");
        copy(tpl, "tmpfs", host, "Tmpfs");
        copy(tpl, "extra_hosts", host, "ExtraHosts");
        copy(tpl, "sysctls", host, "Sysctls");
        copy(tpl, "dns", host, "Dns");
        copy(tpl, "read_only", host, "ReadonlyRootfs");
        copy(tpl, "init", host, "Init");
        copy(tpl, "privileged", host, "Privileged");
        copy(tpl, "memory", host, "Memory");
        copy(tpl, "nano_cpus", host, "NanoCpus");
        copy(tpl, "pids_limit", host, "PidsLimit");
        copy(tpl, "shm_size", host, "ShmSize");
        Map<String, Object> log = map(tpl.get("log"));
        if (!log.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("Type", log.get("driver"));
            out.put("Config", map(log.get("options")));
            host.put("LogConfig", out);
        }

        List<?> networks = list(tpl.get("networks"));
        if (tpl.get("network_mode") != null) {
            host.put("NetworkMode", tpl.get("network_mode"));
        } else if (!networks.isEmpty()) {
            Map<String, Object> first = map(networks.get(0));
            host.put("NetworkMode", first.get("name"));
            body.put("NetworkingConfig", Map.of("EndpointsConfig", Map.of(String.valueOf(first.get("name")), endpoint(first))));
        }
        body.put("HostConfig", host);
        return body;
    }

    /** Networks after the first; Docker attaches them with connect before the start. */
    static Map<String, Map<String, Object>> extraNetworks(Manifest.Target t) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (t.template().get("network_mode") != null) {
            return out;
        }
        List<?> networks = list(t.template().get("networks"));
        for (int i = 1; i < networks.size(); i++) {
            Map<String, Object> n = map(networks.get(i));
            out.put(String.valueOf(n.get("name")), endpoint(n));
        }
        return out;
    }

    private static Map<String, Object> endpoint(Map<String, Object> net) {
        Map<String, Object> e = new LinkedHashMap<>();
        if (!list(net.get("aliases")).isEmpty()) {
            e.put("Aliases", net.get("aliases"));
        }
        if (net.get("ipv4_address") != null) {
            e.put("IPAMConfig", Map.of("IPv4Address", net.get("ipv4_address")));
        }
        return e;
    }

    // ---------------------------------------------------------------- helpers

    private static boolean isOurs(Map<String, Object> container) {
        return "infra-maintainer".equals(map(map(container.get("Config")).get("Labels")).get(LABEL_BY));
    }

    private static void copy(Map<String, Object> from, String key, Map<String, Object> to, String dockerKey) {
        Object v = from.get(key);
        if (v != null) {
            to.put(dockerKey, v);
        }
    }

    private static Object sorted(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new TreeMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), sorted(v)));
            return out;
        }
        if (o instanceof List<?> l) {
            return l.stream().map(Manager::sorted).toList();
        }
        return o;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static List<?> list(Object o) {
        return o instanceof List<?> l ? l : List.of();
    }
}
