package dev.alkon.testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import static org.junit.jupiter.api.Assertions.*;

class ShutdownTest {
    @Test void reaperCanFinishAfterMainReturns(@TempDir Path temp) throws Exception {
        Path log = temp.resolve("shutdown.log");
        var command = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
            "-Duser.home=" + temp, "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
            ShutdownTest.class.getName());
        command.environment().put("TESTCONTAINERS_RYUK_DISABLED","true");
        command.environment().put("DOCKER_CONFIG",temp.toString());
        Process child = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(30,TimeUnit.SECONDS),"Shutdown hung");
            String output = Files.readString(log);
            assertEquals(0,child.exitValue(),output);
            assertTrue(output.contains("fixture started"),output);
            // Uncaught shutdown-hook exceptions do not set a nonzero process exit code.
            assertFalse(output.contains("Exception in thread"),output);
            assertFalse(output.contains("Could not remove owned container"),output);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    public static void main(String[] args) {
        FixtureDockerStrategy.initializeForContractTest();
        assertTrue(DockerClientFactory.instance().isUsing(FixtureDockerStrategy.class));
        // Deliberately leave one container to the two competing shutdown hooks.
        new GenericContainer<>("redis:7-alpine")
            .waitingFor(Wait.forLogMessage(".*ready.*\\n",1))
            .withStartupTimeout(Duration.ofSeconds(5)).start();
        System.out.println("fixture started");
    }
}
