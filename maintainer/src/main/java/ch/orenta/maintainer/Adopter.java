package ch.orenta.maintainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Mode adopt: takes over a service of the landing zone from Compose, step one of three. From the
 * container's inspect it writes a draft of the template (image with digest, label
 * orenta.class=bootstrap) to {@code drafts/<name>.json} and the values of secret variables to
 * {@code <secrets>/<name>.env}, never into the draft or the manifest. It changes no container: the
 * owner checks the draft and signs a manifest with the target as managed; only then is the container
 * created anew (mode managed), and the service is removed from Compose.
 *
 * <p>What the draft does not cover is listed under {@code not_taken}, so that nothing is dropped
 * silently.
 */
final class Adopter {

    static final String DRAFTS = "drafts";

    /** Variable names that count as secret unless the manifest lists them under plain_env. */
    private static final Pattern SECRET_NAME = Pattern.compile(
            "(?i).*(PASS|PWD|SECRET|TOKEN|KEY|CREDENTIAL|PRIVATE|SALT|COOKIE|AUTH|CERT).*");
    /** A value with credentials in a URL, e.g. postgres://user:pw@example. */
    private static final Pattern URL_WITH_PASSWORD = Pattern.compile("[a-zA-Z][a-zA-Z0-9+.-]*://[^/\\s:@]+:[^/\\s@]+@.*");

    /** HostConfig fields that are defaults or handled elsewhere and never need a note. */
    private static final Set<String> HOST_IGNORED = Set.of(
            "Binds", "Mounts", "PortBindings", "RestartPolicy", "NetworkMode", "LogConfig", "CapAdd", "CapDrop",
            "Privileged", "ReadonlyRootfs", "SecurityOpt", "Tmpfs", "Memory", "NanoCpus", "PidsLimit",
            "ExtraHosts", "Sysctls", "ShmSize", "Init", "MaskedPaths", "ReadonlyPaths", "ConsoleSize",
            "CgroupnsMode", "IpcMode", "Runtime", "Isolation", "AutoRemove", "VolumeDriver", "PublishAllPorts",
            "OomKillDisable", "MemorySwappiness", "ContainerIDFile", "Cgroup", "CgroupParent", "Links",
            "DnsOptions", "DnsSearch", "Dns", "GroupAdd", "OomScoreAdj", "PidMode", "UTSMode", "UsernsMode",
            "VolumesFrom", "Annotations");

    private final DockerClient docker;
    private final Path draftsDir;
    /** A password given on a command line (healthcheck, cmd, entrypoint); a $VAR or $(...) reference is fine. */
    private static final Pattern COMMAND_PASSWORD = Pattern.compile(
            "(?i)(?:^|\\s)(?:-P|--pass|--password|--requirepass)\\s+(\"[^\"]*\"|'[^']*'|\\S+)"
                    + "|redis-cli\\b[^|;&]*?\\s-a\\s+(\"[^\"]*\"|'[^']*'|\\S+)"
                    + "|(?:password|passwd|pwd|pass)=([^\\s'\"&]+)");

    private final Path secretsDir;
    private final Journal journal;

    Adopter(DockerClient docker, Path sharedDir, Path secretsDir, Journal journal) {
        this.docker = docker;
        this.draftsDir = sharedDir.resolve(DRAFTS);
        this.secretsDir = secretsDir;
        this.journal = journal;
    }

    /** What a draft holds: the document for the owner and the secret values, kept apart. */
    record Draft(Map<String, Object> document, Map<String, String> secrets) {
    }

    /** Result of one round for one target; {@code problem} null when all is well. */
    record Outcome(String draft, boolean changed, String problem) {
    }

    /** Writes draft and secrets if they changed since the last round; journals every write. */
    Outcome adopt(Manifest.Target target, long manifestVersion, String actor) {
        Optional<Map<String, Object>> container;
        Map<String, Object> image;
        try {
            container = docker.inspect(target.name());
            if (container.isEmpty()) {
                return new Outcome(null, false, "adopt: container does not exist");
            }
            image = docker.inspectImage(String.valueOf(container.get().get("Image"))).orElse(Map.of());
        } catch (IOException | RuntimeException e) {
            return new Outcome(null, false, "adopt: docker: " + e.getMessage());
        }
        Path envFile = secretsDir.resolve(target.name() + ".env");
        Draft draft = draft(target, container.get(), image, envFile);
        Path draftFile = draftsDir.resolve(target.name() + ".json");
        try {
            boolean secretsChanged = !draft.secrets().isEmpty() && writeSecrets(envFile, draft.secrets());
            if (secretsChanged) {
                journal.append(new Journal.Entry("secrets written", target.name(), manifestVersion, actor, "adopt",
                        Map.of("file", envFile.toString(), "names", List.copyOf(draft.secrets().keySet()))));
            }
            boolean draftChanged = writeIfChanged(draftFile, Json.writePretty(draft.document()));
            if (draftChanged) {
                journal.append(new Journal.Entry("draft written", target.name(), manifestVersion, actor, "adopt",
                        Map.of("file", draftFile.toString())));
            }
            String problem = draft.document().get("digest") == null
                    ? "adopt: image has no registry digest, see draft notes" : null;
            return new Outcome(draftFile.toString(), secretsChanged || draftChanged, problem);
        } catch (IOException e) {
            return new Outcome(null, false, "adopt: cannot write: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- the draft itself (pure)

    @SuppressWarnings("unchecked")
    static Draft draft(Manifest.Target target, Map<String, Object> container, Map<String, Object> image, Path envFile) {
        Map<String, Object> config = map(container.get("Config"));
        Map<String, Object> host = map(container.get("HostConfig"));
        Map<String, Object> imageConfig = map(image.get("Config"));
        List<String> notes = new ArrayList<>();
        List<String> notTaken = new ArrayList<>();

        // image with digest
        String imageRef = str(config.get("Image"));
        String repo = repository(imageRef);
        String digest = null;
        for (Object rd : list(image.get("RepoDigests"))) {
            String s = String.valueOf(rd);
            int at = s.indexOf('@');
            if (at > 0 && sameRepository(s.substring(0, at), repo)) {
                digest = s.substring(at + 1);
                break;
            }
        }
        if (digest == null) {
            notes.add("image " + imageRef + " has no digest from a registry (built locally?); push it to a registry"
                    + " or pull it by digest before the target can be managed (R13)");
        }

        Map<String, Object> template = new LinkedHashMap<>();

        // environment: drop what the image sets anyway, split secrets off
        Set<String> imageEnv = new TreeSet<>(list(imageConfig.get("Env")).stream().map(String::valueOf).toList());
        Map<String, String> plain = new TreeMap<>();
        Map<String, String> secrets = new TreeMap<>();
        for (Object o : list(config.get("Env"))) {
            String entry = String.valueOf(o);
            if (imageEnv.contains(entry)) {
                continue;
            }
            int eq = entry.indexOf('=');
            String name = eq < 0 ? entry : entry.substring(0, eq);
            String value = eq < 0 ? "" : entry.substring(eq + 1);
            if (isSecret(target, name, value)) {
                if (value.contains("\n")) {
                    notTaken.add("Env " + name + " (secret with a line break, cannot go into an env file)");
                } else {
                    secrets.put(name, value);
                }
            } else {
                plain.put(name, value);
            }
        }
        if (!plain.isEmpty()) {
            template.put("env", plain);
        }
        if (!secrets.isEmpty()) {
            template.put("env_file", envFile.toString());
        }

        putIfDiffers(template, "entrypoint", config.get("Entrypoint"), imageConfig.get("Entrypoint"));
        putIfDiffers(template, "cmd", config.get("Cmd"), imageConfig.get("Cmd"));
        putIfDiffers(template, "user", blankToNull(config.get("User")), blankToNull(imageConfig.get("User")));
        putIfDiffers(template, "working_dir", blankToNull(config.get("WorkingDir")), blankToNull(imageConfig.get("WorkingDir")));
        putIfDiffers(template, "healthcheck", config.get("Healthcheck"), imageConfig.get("Healthcheck"));
        for (String key : List.of("entrypoint", "cmd", "healthcheck")) {
            if (template.containsKey(key) && holdsCommandPassword(template.get(key))) {
                template.remove(key);
                String field = key.equals("healthcheck") ? "Config.Healthcheck" : "Config." + Character.toUpperCase(key.charAt(0)) + key.substring(1);
                notTaken.add(field + " (holds a password on the command line)");
                notes.add(key + " holds a password on the command line and was left out; read it from a file "
                        + "(e.g. a read-only bind from the secrets folder) and add " + key + " to the template by hand");
            }
        }
        if (config.get("StopSignal") != null && !Objects.equals(config.get("StopSignal"), imageConfig.get("StopSignal"))) {
            template.put("stop_signal", config.get("StopSignal"));
        }
        if (Boolean.TRUE.equals(config.get("Tty")) || Boolean.TRUE.equals(config.get("OpenStdin"))) {
            notTaken.add("Config.Tty/OpenStdin (interactive container)");
        }

        // labels: without Compose and without those of the image, plus the class (R3)
        Map<String, Object> imageLabels = map(imageConfig.get("Labels"));
        Map<String, Object> labels = new TreeMap<>();
        for (Map.Entry<String, Object> e : map(config.get("Labels")).entrySet()) {
            if (e.getKey().startsWith("com.docker.compose.") || Objects.equals(imageLabels.get(e.getKey()), e.getValue())) {
                continue;
            }
            labels.put(e.getKey(), e.getValue());
        }
        labels.put("orenta.class", "bootstrap");
        template.put("labels", labels);

        // mounts as they are on the host
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (Object o : list(container.get("Mounts"))) {
            Map<String, Object> m = map(o);
            Map<String, Object> out = new LinkedHashMap<>();
            String type = str(m.get("Type"));
            out.put("type", type);
            if ("volume".equals(type)) {
                out.put("source", m.get("Name"));
            } else if ("bind".equals(type)) {
                out.put("source", m.get("Source"));
            } else {
                notTaken.add("mount of type " + type + " at " + m.get("Destination"));
                continue;
            }
            out.put("target", m.get("Destination"));
            out.put("read_only", Boolean.FALSE.equals(m.get("RW")));
            mounts.add(out);
        }
        if (!mounts.isEmpty()) {
            template.put("mounts", mounts);
        }

        // published ports
        List<Map<String, Object>> ports = new ArrayList<>();
        for (Map.Entry<String, Object> e : new TreeMap<>(map(host.get("PortBindings"))).entrySet()) {
            String[] pp = e.getKey().split("/");
            for (Object b : list(e.getValue())) {
                Map<String, Object> binding = map(b);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("container", Long.parseLong(pp[0]));
                out.put("protocol", pp.length > 1 ? pp[1] : "tcp");
                String hostIp = str(binding.get("HostIp"));
                if (hostIp != null && !hostIp.isEmpty()) {
                    out.put("host_ip", hostIp);
                }
                String hostPort = str(binding.get("HostPort"));
                if (hostPort != null && !hostPort.isEmpty()) {
                    out.put("host_port", Long.parseLong(hostPort));
                }
                ports.add(out);
            }
        }
        if (!ports.isEmpty()) {
            template.put("ports", ports);
        }

        // networks with aliases, without the generated ones (container id)
        String id = str(container.get("Id"));
        String shortId = id == null ? "" : id.substring(0, Math.min(12, id.length()));
        String networkMode = str(host.get("NetworkMode"));
        Map<String, Object> networks = map(map(container.get("NetworkSettings")).get("Networks"));
        if (networkMode != null && (networkMode.equals("host") || networkMode.equals("none")
                || networkMode.startsWith("container:"))) {
            template.put("network_mode", networkMode);
        } else if (!networks.isEmpty()) {
            List<Map<String, Object>> nets = new ArrayList<>();
            for (Map.Entry<String, Object> e : new TreeMap<>(networks).entrySet()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("name", e.getKey());
                List<String> aliases = list(map(e.getValue()).get("Aliases")).stream().map(String::valueOf)
                        .filter(a -> !a.equals(shortId) && !a.equals(target.name())).distinct().sorted().toList();
                if (!aliases.isEmpty()) {
                    out.put("aliases", aliases);
                }
                String ip = str(map(map(e.getValue()).get("IPAMConfig")).get("IPv4Address"));
                if (ip != null && !ip.isEmpty()) {
                    out.put("ipv4_address", ip);
                }
                nets.add(out);
            }
            template.put("networks", nets);
        }

        // host settings
        String restart = str(map(host.get("RestartPolicy")).get("Name"));
        if (restart != null && !restart.isEmpty() && !restart.equals("no")) {
            template.put("restart", restart);
        }
        putIfPresent(template, "cap_add", host.get("CapAdd"));
        putIfPresent(template, "cap_drop", host.get("CapDrop"));
        putIfPresent(template, "security_opt", host.get("SecurityOpt"));
        putIfPresent(template, "tmpfs", host.get("Tmpfs"));
        putIfPresent(template, "extra_hosts", host.get("ExtraHosts"));
        putIfPresent(template, "sysctls", host.get("Sysctls"));
        putIfPresent(template, "dns", host.get("Dns"));
        if (Boolean.TRUE.equals(host.get("ReadonlyRootfs"))) {
            template.put("read_only", true);
        }
        if (Boolean.TRUE.equals(host.get("Init"))) {
            template.put("init", true);
        }
        if (Boolean.TRUE.equals(host.get("Privileged"))) {
            template.put("privileged", true);
            notes.add("container runs privileged; check whether it must stay so");
        }
        putIfPositive(template, "memory", host.get("Memory"));
        putIfPositive(template, "nano_cpus", host.get("NanoCpus"));
        putIfPositive(template, "pids_limit", host.get("PidsLimit"));
        if (host.get("ShmSize") instanceof Long shm && shm != 67_108_864L && shm > 0) {
            template.put("shm_size", shm);
        }
        Map<String, Object> log = map(host.get("LogConfig"));
        String logDriver = str(log.get("Type"));
        if (logDriver != null && !logDriver.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("driver", logDriver);
            if (!map(log.get("Config")).isEmpty()) {
                out.put("options", new TreeMap<>(map(log.get("Config"))));
            }
            template.put("log", out);
        }
        for (Map.Entry<String, Object> e : new TreeMap<>(host).entrySet()) {
            if (!HOST_IGNORED.contains(e.getKey()) && meaningful(e.getValue())) {
                notTaken.add("HostConfig." + e.getKey());
            }
        }
        for (String key : List.of("PidMode", "IpcMode", "UsernsMode", "UTSMode")) {
            String v = str(host.get(key));
            if (v != null && (v.equals("host") || v.startsWith("container:"))) {
                notTaken.add("HostConfig." + key + "=" + v);
            }
        }
        if (meaningful(host.get("VolumesFrom")) || meaningful(host.get("Links"))) {
            notTaken.add("HostConfig.VolumesFrom/Links");
        }

        // the manifest entry the owner checks and signs
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", target.name());
        entry.put("mode", "managed");
        entry.put("wanted", true);
        entry.put("image", repo);
        entry.put("digest", digest);
        if (!secrets.isEmpty()) {
            entry.put("secret_env", List.copyOf(secrets.keySet()));
        }
        entry.put("template", template);

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("allowed_images", Map.of(repo == null ? "" : repo, Map.of("pin", "digest")));
        manifest.put("target", entry);

        Map<String, Object> document = new LinkedHashMap<>();
        document.put("draft_for", target.name());
        document.put("source_container", shortId);
        document.put("image", imageRef);
        document.put("digest", digest);
        document.put("secret_env", List.copyOf(secrets.keySet()));
        document.put("secret_env_file", secrets.isEmpty() ? null : envFile.toString());
        document.put("not_taken", notTaken);
        document.put("notes", notes);
        document.put("manifest", manifest);
        return new Draft(document, secrets);
    }

    /** True if a command holds a literal password; references like $VAR or "$(cat file)" do not count. */
    static boolean holdsCommandPassword(Object command) {
        Object c = command instanceof Map<?, ?> hc ? hc.get("Test") : command;
        String line = c instanceof List<?> l ? String.join(" ", l.stream().map(String::valueOf).toList()) : String.valueOf(c);
        var m = COMMAND_PASSWORD.matcher(line);
        while (m.find()) {
            String value = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            if (!value.replaceAll("^[\"']", "").startsWith("$")) {
                return true;
            }
        }
        return false;
    }

    static boolean isSecret(Manifest.Target target, String name, String value) {
        if (target.plainEnv().contains(name)) {
            return false;
        }
        return target.secretEnv().contains(name) || SECRET_NAME.matcher(name).matches()
                || URL_WITH_PASSWORD.matcher(value).matches();
    }

    /** Repository part of an image reference: without tag and digest. */
    static String repository(String ref) {
        if (ref == null) {
            return null;
        }
        String r = ref;
        int at = r.indexOf('@');
        if (at >= 0) {
            r = r.substring(0, at);
        }
        int slash = r.lastIndexOf('/');
        int colon = r.lastIndexOf(':');
        if (colon > slash) {
            r = r.substring(0, colon);
        }
        return r;
    }

    /** docker.io/library/redis, library/redis and redis name the same repository. */
    static boolean sameRepository(String a, String b) {
        return Objects.equals(normalize(a), normalize(b));
    }

    private static String normalize(String repo) {
        if (repo == null) {
            return null;
        }
        String r = repo.startsWith("docker.io/") ? repo.substring("docker.io/".length()) : repo;
        return r.startsWith("library/") ? r.substring("library/".length()) : r;
    }

    // ---------------------------------------------------------------- files

    /** Writes the env file with mode 0600 if its content changed; true if written. */
    static boolean writeSecrets(Path file, Map<String, String> secrets) throws IOException {
        StringBuilder sb = new StringBuilder();
        secrets.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        if (Files.isRegularFile(file) && java.util.Arrays.equals(Files.readAllBytes(file), bytes)) {
            return false;
        }
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        try {
            Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (FileAlreadyExistsException e) {
            throw new IOException("cannot create " + tmp, e);
        }
        Files.write(tmp, bytes);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return true;
    }

    static boolean writeIfChanged(Path file, String content) throws IOException {
        if (Files.isRegularFile(file) && Files.readString(file, StandardCharsets.UTF_8).equals(content)) {
            return false;
        }
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return true;
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static List<?> list(Object o) {
        return o instanceof List<?> l ? l : List.of();
    }

    private static String str(Object o) {
        return o instanceof String s ? s : null;
    }

    private static Object blankToNull(Object o) {
        return o instanceof String s && s.isEmpty() ? null : o;
    }

    private static void putIfDiffers(Map<String, Object> t, String key, Object value, Object imageDefault) {
        if (meaningful(value) && !Objects.equals(value, imageDefault)) {
            t.put(key, value);
        }
    }

    private static void putIfPresent(Map<String, Object> t, String key, Object value) {
        if (meaningful(value)) {
            t.put(key, value instanceof Map<?, ?> m ? new TreeMap<>(m) : value);
        }
    }

    private static void putIfPositive(Map<String, Object> t, String key, Object value) {
        if (value instanceof Long l && l > 0) {
            t.put(key, l);
        }
    }

    private static boolean meaningful(Object v) {
        if (v == null || Boolean.FALSE.equals(v)) {
            return false;
        }
        if (v instanceof String s) {
            return !s.isEmpty();
        }
        if (v instanceof Long l) {
            return l != 0;
        }
        if (v instanceof java.math.BigDecimal d) {
            return d.signum() != 0;
        }
        if (v instanceof List<?> l) {
            return !l.isEmpty();
        }
        if (v instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }
}
