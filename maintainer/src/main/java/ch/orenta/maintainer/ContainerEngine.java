package ch.orenta.maintainer;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/** The few Docker calls the maintainer makes; {@link DockerClient} talks to the socket, tests use a fake. */
interface ContainerEngine {

    Optional<Map<String, Object>> inspect(String name) throws IOException;

    boolean imageExists(String ref) throws IOException;

    void pull(String ref) throws IOException;

    void stop(String name, int seconds) throws IOException;

    void rename(String name, String newName) throws IOException;

    /** Creates a container and returns its id. */
    String create(String name, Map<String, Object> body) throws IOException;

    void connect(String network, String container, Map<String, Object> endpoint) throws IOException;

    /** Detaches a container from a network; the maintainer only detaches itself and its partner (E71). */
    void disconnect(String network, String container) throws IOException;

    void start(String name) throws IOException;

    /** Removes a container; the maintainer only removes containers it created itself. */
    void remove(String name) throws IOException;
}
