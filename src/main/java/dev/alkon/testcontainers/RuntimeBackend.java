package dev.alkon.testcontainers;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;

/** Boundary between Docker wire protocol (owned by bridge) and WSLC. */
interface RuntimeBackend extends AutoCloseable {
    record Spec(String name, String image, List<String> env, List<String> command,
                String entrypoint, String user, String workdir, Map<String, String> labels,
                Map<Integer, Integer> ports) {}
    record Result(int exitCode, byte[] stdout, byte[] stderr) {}
    record State(boolean running, boolean exists) {}
    boolean available();
    void pull(String image) throws IOException;
    String start(Spec spec) throws IOException;
    String create(Spec spec) throws IOException;
    void startCreated(String name) throws IOException;
    void copyArchive(String name, String path, InputStream archive) throws IOException;
    State state(String nativeId) throws IOException;
    void stop(String name) throws IOException;
    void remove(String name) throws IOException;
    Result exec(String name, List<String> command, String user) throws IOException;
    void logs(String name, boolean follow, String tail, boolean timestamps,
              boolean stdout, boolean stderr, OutputStream target) throws IOException;
    @Override void close();
}
