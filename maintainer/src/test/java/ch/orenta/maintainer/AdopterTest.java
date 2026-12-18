package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AdopterTest {

    @TempDir
    Path dir;

    private static final String ID = "0123456789abcdef0123456789abcdef";

    /** Shaped like docker inspect of a Compose container. */
    private static final String CONTAINER = """
            {"Id":"%s","Image":"sha256:img",
             "Config":{"Image":"eclipse-mosquitto:2",
               "Env":["PATH=/usr/bin","TZ=Europe/Zurich","MQTT_PASSWORD=geheim","DB_URL=postgres://u:pw@db/x"],
               "Cmd":["mosquitto","-c","/mosquitto/config/mosquitto.conf"],
               "Labels":{"com.docker.compose.project":"landingzone","com.docker.compose.service":"mosquitto",
                         "maintainer":"image","traefik.enable":"false"}},
             "HostConfig":{"RestartPolicy":{"Name":"unless-stopped"},
               "PortBindings":{"1883/tcp":[{"HostIp":"127.0.0.1","HostPort":"1883"}]},
               "NetworkMode":"landingzone_default","CapAdd":null,"Memory":0,"ShmSize":67108864,
               "LogConfig":{"Type":"json-file","Config":{}},"Ulimits":[{"Name":"nofile","Soft":1024,"Hard":2048}],
               "MaskedPaths":["/proc/kcore"]},
             "Mounts":[{"Type":"bind","Source":"/opt/projects/volumes/mosquitto/config","Destination":"/mosquitto/config","RW":false},
                       {"Type":"volume","Name":"mosquitto_data","Destination":"/mosquitto/data","RW":true}],
             "NetworkSettings":{"Networks":{"landingzone_default":{"Aliases":["landingzone-mosquitto-1","mosquitto","0123456789ab"]}}},
             "State":{"Status":"running"}}
            """.formatted(ID);
    private static final String IMAGE = """
            {"RepoDigests":["eclipse-mosquitto@sha256:%s"],
             "Config":{"Env":["PATH=/usr/bin"],"Cmd":["/usr/sbin/mosquitto","-c","/mosquitto-no-auth.conf"],
                       "Labels":{"maintainer":"image"}}}
            """.formatted("b".repeat(64));

    private static Manifest.Target adopt(String name) {
        return new Manifest.Target(name, Manifest.Mode.ADOPT, null, null, null, null, false, null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void draftKeepsSettingsSplitsSecretsAndDropsCompose() {
        Path envFile = dir.resolve("landingzone-mosquitto-1.env");
        Adopter.Draft d = Adopter.draft(adopt("landingzone-mosquitto-1"), Json.parseObject(CONTAINER),
                Json.parseObject(IMAGE), envFile);
        Map<String, Object> doc = d.document();

        assertEquals("sha256:" + "b".repeat(64), doc.get("digest"));
        assertEquals(Map.of("MQTT_PASSWORD", "geheim", "DB_URL", "postgres://u:pw@db/x"), d.secrets());
        assertFalse(Json.write(doc).contains("geheim"), "secret value must never be in the draft");
        assertFalse(Json.write(doc).contains("u:pw"));

        Map<String, Object> entry = (Map<String, Object>) ((Map<String, Object>) doc.get("manifest")).get("target");
        assertEquals("managed", entry.get("mode"));
        assertEquals("eclipse-mosquitto", entry.get("image"));
        Map<String, Object> t = (Map<String, Object>) entry.get("template");
        assertEquals(Map.of("TZ", "Europe/Zurich"), t.get("env"));
        assertEquals(envFile.toString(), t.get("env_file"));
        assertEquals(List.of("mosquitto", "-c", "/mosquitto/config/mosquitto.conf"), t.get("cmd"));
        assertEquals(Map.of("orenta.class", "bootstrap", "traefik.enable", "false"), t.get("labels"));
        assertEquals("unless-stopped", t.get("restart"));
        assertEquals(2, ((List<?>) t.get("mounts")).size());
        assertEquals(List.of(Map.of("container", 1883L, "protocol", "tcp", "host_ip", "127.0.0.1", "host_port", 1883L)),
                t.get("ports"));
        assertEquals(List.of(Map.of("name", "landingzone_default", "aliases", List.of("mosquitto"))), t.get("networks"));
        assertNull(t.get("shm_size"));
        assertEquals(List.of("HostConfig.Ulimits"), doc.get("not_taken"));
    }

    @Test
    void manifestCanOverrideTheGuess() {
        Manifest.Target t = new Manifest.Target("x", Manifest.Mode.ADOPT, null, null, null, null, false, null,
                Set.of("GF_SERVER_ROOT"), Set.of("KEYCLOAK_URL"));
        assertTrue(Adopter.isSecret(t, "GF_SERVER_ROOT", "https://x"));
        assertFalse(Adopter.isSecret(t, "KEYCLOAK_URL", "https://id.example.ch"));
        assertTrue(Adopter.isSecret(t, "INFLUX_TOKEN", "abc"));
        assertFalse(Adopter.isSecret(t, "TZ", "Europe/Zurich"));
    }

    @Test
    void localImageWithoutDigestIsReported() {
        String image = "{\"RepoDigests\":[],\"Config\":{}}";
        Adopter.Draft d = Adopter.draft(adopt("application-ota-1"), Json.parseObject(CONTAINER), Json.parseObject(image),
                dir.resolve("o.env"));
        assertNull(d.document().get("digest"));
        assertTrue(String.valueOf(d.document().get("notes")).contains("no digest"));
    }

    @Test
    void repositoryNames() {
        assertEquals("redis", Adopter.repository("redis:7.4"));
        assertEquals("ghcr.io/x/y", Adopter.repository("ghcr.io/x/y@sha256:abc"));
        assertEquals("registry:5000/a", Adopter.repository("registry:5000/a:1"));
        assertTrue(Adopter.sameRepository("docker.io/library/redis", "redis"));
    }

    @Test
    void writesSecretsPrivatelyDraftAndJournalOnlyOnChange() throws Exception {
        Path socket = dir.resolve("docker.sock");
        Path shared = dir.resolve("shared");
        Path secrets = dir.resolve("secrets");
        try (FakeDocker fake = new FakeDocker(socket, Map.of(
                "/containers/landingzone-mosquitto-1/json", new FakeDocker.Answer(200, CONTAINER, false),
                "/images/sha256%3Aimg/json", new FakeDocker.Answer(200, IMAGE, true)))) {
            Adopter adopter = new Adopter(new DockerClient(socket), shared, secrets, new Journal(shared, "a"));
            Adopter.Outcome first = adopter.adopt(adopt("landingzone-mosquitto-1"), 2, "SHA256:owner");
            assertNull(first.problem());
            assertTrue(first.changed());

            Path env = secrets.resolve("landingzone-mosquitto-1.env");
            assertEquals("DB_URL=postgres://u:pw@db/x\nMQTT_PASSWORD=geheim\n", Files.readString(env));
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(env)));
            assertTrue(Files.isRegularFile(shared.resolve("drafts/landingzone-mosquitto-1.json")));

            Adopter.Outcome second = adopter.adopt(adopt("landingzone-mosquitto-1"), 2, "SHA256:owner");
            assertFalse(second.changed());

            List<String> journal = Files.readAllLines(shared.resolve(Journal.FILE));
            assertEquals(2, journal.size());
            assertTrue(journal.get(0).contains("\"what\":\"secrets written\""));
            assertTrue(journal.get(0).contains("\"actor\":\"SHA256:owner\""));
            assertTrue(journal.get(0).contains("\"cause\":\"manifest 2\""));
            assertFalse(String.join("\n", journal).contains("geheim"));
            assertTrue(fake.requests.stream().noneMatch(r -> !r.startsWith("GET ")), "adopt only reads from docker");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void passwordInHealthcheckIsLeftOut() {
        String container = CONTAINER.replace("\"Cmd\":[\"mosquitto\"",
                "\"Healthcheck\":{\"Test\":[\"CMD-SHELL\",\"mosquitto_sub -t x -u hc -P s3cr3t -W 3 || exit 1\"]},"
                        + "\"Cmd\":[\"mosquitto\"");
        Adopter.Draft d = Adopter.draft(adopt("landingzone-mosquitto-1"), Json.parseObject(container),
                Json.parseObject(IMAGE), dir.resolve("x.env"));
        String json = Json.write(d.document());
        assertFalse(json.contains("s3cr3t"), "password from a command must never be in the draft");
        Map<String, Object> entry = (Map<String, Object>) ((Map<String, Object>) d.document().get("manifest")).get("target");
        assertNull(((Map<String, Object>) entry.get("template")).get("healthcheck"));
        assertTrue(((List<String>) d.document().get("not_taken")).contains("Config.Healthcheck (holds a password on the command line)"));
    }

    @Test
    void commandPasswordDetection() {
        assertTrue(Adopter.holdsCommandPassword(List.of("CMD-SHELL", "mosquitto_sub -u hc -P s3cr3t")));
        assertTrue(Adopter.holdsCommandPassword(List.of("redis-server", "--requirepass", "hunter2")));
        assertTrue(Adopter.holdsCommandPassword(List.of("CMD", "curl", "http://x/?password=abc")));
        assertFalse(Adopter.holdsCommandPassword(List.of("CMD-SHELL", "mosquitto_sub -u hc -P \"$(cat /run/secrets/hc)\"")));
        assertFalse(Adopter.holdsCommandPassword(List.of("CMD-SHELL", "redis-cli -a $REDIS_PASSWORD ping")));
        assertFalse(Adopter.holdsCommandPassword(List.of("mosquitto", "-c", "/mosquitto/config/mosquitto.conf")));
    }
}
