package ch.orenta.maintainer;

import ch.orenta.signature.SignatureException;
import ch.orenta.signature.SshSignatureVerifier;
import ch.orenta.signature.TrustAnchors;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * infra-maintainer: the only Orenta component on the raw Docker socket. Fixed code; acts only on the
 * signed manifest; never loads code, never talks to the database (E25). Every target is observed; for
 * targets in mode adopt the leader of the pair a/b writes a draft and the secrets file (see
 * {@link Adopter}); for targets in mode managed it creates the container from the template, with a
 * fallback to the old one (see {@link Manager}).
 *
 * <p>Configuration through environment variables:
 * <ul>
 *   <li>{@code ORENTA_MAINT_MANIFEST}, {@code ORENTA_MAINT_MANIFEST_SIG}: manifest and signature</li>
 *   <li>{@code ORENTA_MAINT_STATE}: folder for the last valid manifest</li>
 *   <li>{@code ORENTA_MAINT_DOCKER}: Docker socket, default {@code /var/run/docker.sock}</li>
 *   <li>{@code ORENTA_MAINT_INTERVAL}: seconds between rounds, default 30</li>
 *   <li>{@code ORENTA_MAINT_ID}: a or b, the name of this maintainer in the pair</li>
 *   <li>{@code ORENTA_MAINT_SHARED}: folder shared by a and b: leader lock, drafts, journal</li>
 *   <li>{@code ORENTA_MAINT_SECRETS}: folder for the env files of adopted services</li>
 *   <li>{@code ORENTA_MAINT_CONTAINER}: own container name, default {@code infra-maintainer-<id>}; used for
 *       network windows and as target of the route on time (E71)</li>
 *   <li>{@code ORENTA_MAINT_PAIR}: container names of the pair, default {@code infra-maintainer-a,infra-maintainer-b}</li>
 *   <li>{@code ORENTA_MAINT_CONFIG_<AREA>}: folder for the configuration files of an area of the manifest,
 *       e.g. {@code ORENTA_MAINT_CONFIG_TRAEFIK} for the dynamic configuration of Traefik (E50)</li>
 * </ul>
 */
public final class Main {

    /** Version of the tool as it appears in the answers of a certificate (R70, wodurch); from the build, else "unknown". */
    static final String VERSION = readVersion();

    static final String UNKNOWN = "unknown";

    private static String readVersion() {
        try (java.io.InputStream in = Main.class.getResourceAsStream("/maintainer-version.properties")) {
            return parseVersion(in);
        } catch (java.io.IOException | RuntimeException e) {
            return UNKNOWN;
        }
    }

    /** The version in the filtered properties; null stream, missing key or an unfiltered placeholder give "unknown". */
    static String parseVersion(java.io.InputStream in) throws java.io.IOException {
        if (in == null) {
            return UNKNOWN;
        }
        java.util.Properties p = new java.util.Properties();
        p.load(in);
        String v = p.getProperty("version");
        return v == null || v.isBlank() || v.contains("${") ? UNKNOWN : v.strip();
    }

    private Main() {
    }

    public static void main(String[] args) throws InterruptedException {
        TrustAnchors anchors;
        try {
            anchors = TrustAnchors.builtIn();
        } catch (SignatureException e) {
            log("fatal", Map.of("message", e.getMessage()));
            System.exit(2);
            return;
        }
        log("start", Map.of("trusted", anchors.keys().stream().map(Object::toString).toList()));

        String id = env("ORENTA_MAINT_ID", "a");
        Path shared = Path.of(env("ORENTA_MAINT_SHARED", "/var/lib/orenta-maint-shared"));
        Journal journal = new Journal(shared, id);
        ManifestStore store = new ManifestStore(new SshSignatureVerifier(anchors),
                Path.of(env("ORENTA_MAINT_MANIFEST", "/etc/orenta-maint/infra-manifest.json")),
                Path.of(env("ORENTA_MAINT_MANIFEST_SIG", "/etc/orenta-maint/infra-manifest.json.sig")),
                Path.of(env("ORENTA_MAINT_STATE", "/var/lib/orenta-maint")), journal);
        DockerClient docker = new DockerClient(Path.of(env("ORENTA_MAINT_DOCKER", "/var/run/docker.sock")));
        Observer observer = new Observer(docker);
        Leader leader = new Leader(shared, id);
        Adopter adopter = new Adopter(docker, shared,
                Path.of(env("ORENTA_MAINT_SECRETS", "/opt/projects/secrets/orenta/shared")), journal);
        Manager manager = new Manager(docker, journal, Manager.Patience.DEFAULT, Thread::sleep);
        Map<String, Path> configAreas = new LinkedHashMap<>();
        System.getenv().forEach((k, v) -> {
            if (k.startsWith("ORENTA_MAINT_CONFIG_") && !v.isBlank()) {
                configAreas.put(k.substring("ORENTA_MAINT_CONFIG_".length()).toLowerCase().replace('_', '-'), Path.of(v));
            }
        });
        ConfigWriter configWriter = new ConfigWriter(configAreas, journal);
        String self = env("ORENTA_MAINT_CONTAINER", "infra-maintainer-" + id);
        List<String> pair = List.of(env("ORENTA_MAINT_PAIR", "infra-maintainer-a,infra-maintainer-b").split(","));
        NetworkWindows windows = new NetworkWindows(docker, shared, self, pair, journal, Clock.systemUTC());
        CertificateKeeper keeper = new CertificateKeeper(shared.resolve("acme"), configAreas, windows, docker, self,
                AcmeClient.jdkHttp(), ChallengeServer::new, Thread::sleep, Clock.systemUTC(), journal);
        Duration interval = Duration.ofSeconds(Long.parseLong(env("ORENTA_MAINT_INTERVAL", "30")));

        String lastNote = null;
        Boolean lastLead = null;
        while (true) {
            ManifestStore.Result result = store.load();
            if (!result.note().equals(lastNote)) {
                log("manifest", Map.of("source", result.source(), "note", result.note()));
                lastNote = result.note();
            }
            boolean leads = leader.tryLead();
            if (!Boolean.valueOf(leads).equals(lastLead)) {
                log("leader", Map.of("id", id, "leads", leads));
                lastLead = leads;
            }
            result.manifest().ifPresent(manifest -> {
                List<Observer.Status> report = observer.observe(manifest);
                List<Map<String, Object>> targets = new ArrayList<>();
                long problems = 0;
                for (int i = 0; i < report.size(); i++) {
                    Map<String, Object> t = report.get(i).toMap();
                    Manifest.Target target = manifest.targets().get(i);
                    if (target.mode() == Manifest.Mode.ADOPT && leads) {
                        Adopter.Outcome outcome = adopter.adopt(target, manifest.version(), result.signer());
                        t.put("draft", outcome.draft());
                        if (outcome.problem() != null) {
                            t.put("problem", t.get("problem") == null ? outcome.problem() : t.get("problem") + "; " + outcome.problem());
                        }
                        if (outcome.changed()) {
                            log("adopt", Map.of("target", target.name(), "draft", String.valueOf(outcome.draft())));
                        }
                    }
                    if (target.mode() == Manifest.Mode.MANAGED && leads) {
                        Manager.Outcome outcome = manager.reconcile(target, manifest.version(), result.signer());
                        if (outcome.problem() != null) {
                            t.put("problem", t.get("problem") == null ? outcome.problem() : t.get("problem") + "; " + outcome.problem());
                        }
                        if (outcome.changed()) {
                            log("managed", Map.of("target", target.name(),
                                    "result", outcome.problem() == null ? "created" : outcome.problem()));
                            Observer.Status fresh = observer.observe(target);
                            t.put("state", fresh.state());
                            t.put("image", fresh.image());
                        }
                    }
                    if (t.get("problem") != null) {
                        problems++;
                    }
                    targets.add(t);
                }
                Map<String, Object> filesStatus = new LinkedHashMap<>();
                filesStatus.put("listed", manifest.files().size());
                if (leads) {
                    ConfigWriter.Outcome files = configWriter.reconcile(manifest, result.signer());
                    if (files.changed()) {
                        log("files", Map.of("written", files.written(), "removed", files.removed()));
                    }
                    if (files.problem() != null) {
                        filesStatus.put("problem", files.problem());
                        problems++;
                    }
                }
                Map<String, Object> maintenance = new LinkedHashMap<>();
                List<String> alarms = windows.sweep(manifest, result.signer());
                for (String alarm : alarms) {
                    log("alarm", Map.of("message", alarm));
                }
                if (!alarms.isEmpty()) {
                    maintenance.put("alarms", alarms);
                    problems++;
                }
                if (leads && manifest.maintenance().certificate() != null) {
                    CertificateKeeper.Outcome cert = keeper.maybeRenew(manifest, result.signer());
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("name", manifest.maintenance().certificate().name());
                    c.put("state", cert.state());
                    c.put("not_after", cert.notAfter());
                    if (cert.problem() != null) {
                        c.put("problem", cert.problem());
                    }
                    if ("failed".equals(cert.state())) {
                        problems++;
                    }
                    if ("renewed".equals(cert.state()) || "failed".equals(cert.state())) {
                        log("certificate", c);
                    }
                    maintenance.put("certificate", c);
                } else if (leads && manifest.maintenance().certificate() == null) {
                    CertificateKeeper.Outcome gone = keeper.withdraw(manifest, result.signer());
                    if ("not in frame".equals(gone.state())) {
                        Map<String, Object> c = new LinkedHashMap<>();
                        c.put("state", gone.state());
                        c.put("not_after", gone.notAfter());
                        if (gone.problem() != null) {
                            c.put("problem", gone.problem());
                            problems++;
                        }
                        maintenance.put("certificate", c);
                    }
                }
                maintenance.put("windows", windows.open().stream().map(NetworkWindows.Window::toMap).toList());
                Map<String, Object> fields = new LinkedHashMap<>();
                fields.put("version", manifest.version());
                fields.put("leads", leads);
                fields.put("problems", problems);
                fields.put("targets", targets);
                fields.put("files", filesStatus);
                fields.put("maintenance", maintenance);
                log("status", fields);
            });
            Thread.sleep(interval.toMillis());
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** One JSON line per event on stdout, readable for docker logs and later for Orenta. */
    static void log(String event, Map<String, ?> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("time", Instant.now().toString());
        line.put("event", event);
        line.putAll(fields);
        System.out.println(Json.write(line));
    }
}
