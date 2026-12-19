package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagerTest {

    @TempDir
    Path dir;

    private static final String DIGEST = "sha256:" + "f".repeat(64);
    private static final Manager.Patience FAST = new Manager.Patience(60, 180, 5_000);

    /** Containers in memory, like the daemon would hold them. */
    static final class FakeEngine implements ContainerEngine {
        final Map<String, Map<String, Object>> containers = new HashMap<>();
        final Set<String> images = new HashSet<>();
        final List<String> calls = new ArrayList<>();
        Map<String, Object> lastCreate;
        boolean newOneExits;
        private int ids;

        void put(String name, Map<String, String> labels, String status) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("Id", "id-" + name);
            c.put("Config", Map.of("Labels", labels));
            c.put("State", new HashMap<>(Map.of("Status", status)));
            c.put("RestartCount", 0L);
            containers.put(name, c);
        }

        @Override
        public Optional<Map<String, Object>> inspect(String name) {
            return Optional.ofNullable(containers.get(name));
        }

        @Override
        public boolean imageExists(String ref) {
            return images.contains(ref);
        }

        @Override
        public void pull(String ref) {
            calls.add("pull " + ref);
            images.add(ref);
        }

        @Override
        @SuppressWarnings("unchecked")
        public void stop(String name, int seconds) {
            calls.add("stop " + name);
            ((Map<String, Object>) containers.get(name).get("State")).put("Status", "exited");
        }

        @Override
        public void rename(String name, String newName) throws IOException {
            calls.add("rename " + name + " " + newName);
            if (containers.containsKey(newName)) {
                throw new IOException("name in use");
            }
            containers.put(newName, containers.remove(name));
        }

        @Override
        @SuppressWarnings("unchecked")
        public String create(String name, Map<String, Object> body) throws IOException {
            calls.add("create " + name);
            if (containers.containsKey(name)) {
                throw new IOException("name in use");
            }
            lastCreate = body;
            put(name, (Map<String, String>) body.get("Labels"), "created");
            return "id-" + (++ids);
        }

        @Override
        @SuppressWarnings("unchecked")
        public void connect(String network, String container, Map<String, Object> endpoint) {
            calls.add("connect " + network);
            Map<String, Object> c = containers.get(container);
            if (c != null) {
                Map<String, Object> settings = (Map<String, Object>) c.computeIfAbsent("NetworkSettings",
                        k -> new HashMap<>(Map.of("Networks", new HashMap<String, Object>())));
                ((Map<String, Object>) settings.get("Networks")).put(network, endpoint);
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public void disconnect(String network, String container) {
            calls.add("disconnect " + network + " " + container);
            Map<String, Object> c = containers.get(container);
            if (c != null && c.get("NetworkSettings") instanceof Map<?, ?> settings
                    && settings.get("Networks") instanceof Map<?, ?> nets) {
                ((Map<String, Object>) nets).remove(network);
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public void start(String name) {
            calls.add("start " + name);
            Map<String, Object> c = containers.get(name);
            boolean isNew = "infra-maintainer".equals(((Map<String, Object>) ((Map<String, Object>) c.get("Config"))
                    .get("Labels")).get(Manager.LABEL_BY));
            ((Map<String, Object>) c.get("State")).put("Status", isNew && newOneExits ? "exited" : "running");
        }

        @Override
        public void remove(String name) {
            calls.add("remove " + name);
            containers.remove(name);
        }
    }

    private Manifest.Target target(Map<String, Object> template) {
        return new Manifest.Target("databases-influx-1", Manifest.Mode.MANAGED, "influxdb", DIGEST, null, null, true,
                template);
    }

    private static Map<String, Object> influxTemplate() {
        return Json.parseObject("""
                {"cmd":["influxdb3","serve","--data-dir=/var/lib/influx"],
                 "labels":{"orenta.class":"bootstrap"},
                 "mounts":[{"type":"bind","source":"/opt/projects/volumes/influx/data","target":"/var/lib/influx","read_only":false}],
                 "networks":[{"name":"influx_db_net","aliases":["influx"]},{"name":"gateway"}],
                 "ports":[{"container":8181,"protocol":"tcp","host_ip":"127.0.0.1","host_port":8181}],
                 "restart":"always","log":{"driver":"json-file"}}
                """);
    }

    private Manager manager(FakeEngine engine) {
        return new Manager(engine, new Journal(dir, "b"), FAST, millis -> { });
    }

    @Test
    @SuppressWarnings("unchecked")
    void replacesComposeContainerAndKeepsTheOldOneStopped() throws Exception {
        FakeEngine engine = new FakeEngine();
        engine.put("databases-influx-1", Map.of("com.docker.compose.project", "databases"), "running");

        Manager.Outcome out = manager(engine).reconcile(target(influxTemplate()), 3, "SHA256:owner");

        assertTrue(out.changed());
        assertNull(out.problem());
        assertEquals(List.of("pull influxdb@" + DIGEST, "stop databases-influx-1",
                "rename databases-influx-1 databases-influx-1-pre-managed", "create databases-influx-1",
                "connect gateway", "start databases-influx-1"), engine.calls);
        assertEquals("exited", ((Map<String, Object>) engine.containers.get("databases-influx-1-pre-managed")
                .get("State")).get("Status"));

        Map<String, Object> body = engine.lastCreate;
        assertEquals("influxdb@" + DIGEST, body.get("Image"));
        Map<String, Object> labels = (Map<String, Object>) body.get("Labels");
        assertEquals("bootstrap", labels.get("orenta.class"));
        assertEquals("infra-maintainer", labels.get(Manager.LABEL_BY));
        assertFalse(labels.keySet().stream().anyMatch(k -> k.startsWith("com.docker.compose.")));
        Map<String, Object> host = (Map<String, Object>) body.get("HostConfig");
        assertEquals("influx_db_net", host.get("NetworkMode"));
        assertEquals(Map.of("Name", "always"), host.get("RestartPolicy"));
        assertEquals(Map.of("8181/tcp", List.of(Map.of("HostIp", "127.0.0.1", "HostPort", "8181"))),
                host.get("PortBindings"));
        assertEquals(Map.of("EndpointsConfig", Map.of("influx_db_net", Map.of("Aliases", List.of("influx")))),
                body.get("NetworkingConfig"));

        List<String> journal = Files.readAllLines(dir.resolve(Journal.FILE));
        assertEquals(4, journal.size());
        assertTrue(journal.get(3).contains("\"what\":\"healthy\""));
        assertTrue(journal.get(3).contains("\"tool\":\"managed\""));
    }

    @Test
    void secondRoundChangesNothing() {
        FakeEngine engine = new FakeEngine();
        engine.images.add("influxdb@" + DIGEST);
        Manager m = manager(engine);
        assertTrue(m.reconcile(target(influxTemplate()), 3, "x").changed());
        engine.calls.clear();
        Manager.Outcome again = m.reconcile(target(influxTemplate()), 3, "x");
        assertFalse(again.changed());
        assertNull(again.problem());
        assertTrue(engine.calls.isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void rollsBackWhenTheNewOneDoesNotRun() {
        FakeEngine engine = new FakeEngine();
        engine.images.add("influxdb@" + DIGEST);
        engine.newOneExits = true;
        engine.put("databases-influx-1", Map.of("com.docker.compose.project", "databases"), "running");

        Manager.Outcome out = manager(engine).reconcile(target(influxTemplate()), 3, "x");

        assertTrue(out.problem().startsWith("managed: rolled back"));
        assertFalse(engine.containers.containsKey("databases-influx-1-pre-managed"));
        Map<String, Object> back = engine.containers.get("databases-influx-1");
        assertEquals(Map.of("com.docker.compose.project", "databases"), ((Map<String, Object>) back.get("Config")).get("Labels"));
        assertEquals("running", ((Map<String, Object>) back.get("State")).get("Status"));
        assertTrue(engine.calls.contains("remove databases-influx-1"));
    }

    @Test
    void neverTouchesForeignContainersOrAnOldFallback() {
        FakeEngine engine = new FakeEngine();
        engine.put("databases-influx-1", Map.of("someone", "else"), "running");
        Manager.Outcome foreign = manager(engine).reconcile(target(influxTemplate()), 3, "x");
        assertTrue(foreign.problem().contains("neither by Compose"));
        assertTrue(engine.calls.isEmpty());

        FakeEngine engine2 = new FakeEngine();
        engine2.put("databases-influx-1", Map.of("com.docker.compose.project", "databases"), "running");
        engine2.put("databases-influx-1-pre-managed", Map.of(), "exited");
        Manager.Outcome blocked = manager(engine2).reconcile(target(influxTemplate()), 3, "x");
        assertTrue(blocked.problem().contains("remove it first"));
        assertTrue(engine2.calls.isEmpty());
    }

    @Test
    void refusesUnknownTemplateKeys() {
        Map<String, Object> tpl = new LinkedHashMap<>(influxTemplate());
        tpl.put("volumes_from", List.of("x"));
        FakeEngine engine = new FakeEngine();
        Manager.Outcome out = manager(engine).reconcile(target(tpl), 3, "x");
        assertTrue(out.problem().contains("unknown key 'volumes_from'"));
        assertTrue(engine.calls.isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void secretsComeFromTheEnvFileOnly() throws Exception {
        Path env = dir.resolve("x.env");
        Files.writeString(env, "INFLUX_TOKEN=geheim\n");
        Map<String, Object> tpl = new LinkedHashMap<>(influxTemplate());
        tpl.put("env", Map.of("TZ", "Europe/Zurich"));
        tpl.put("env_file", env.toString());
        Manifest.Target t = target(tpl);
        Map<String, Object> body = Manager.createBody(t, "influxdb@" + DIGEST, "h", Manager.readEnvFile(t));
        assertEquals(List.of("INFLUX_TOKEN=geheim", "TZ=Europe/Zurich"), body.get("Env"));
        assertFalse(Manager.templateHash(t).isEmpty());
        assertFalse(Json.write(t.template()).contains("geheim"));
    }
}
