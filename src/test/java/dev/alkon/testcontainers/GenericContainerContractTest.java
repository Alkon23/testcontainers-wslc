package dev.alkon.testcontainers;

import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;

class GenericContainerContractTest {
    @org.junit.jupiter.api.BeforeEach
    void requireFixture(){
        // Fail closed rather than pulling from or mutating the developer's Docker installation.
        var factory=DockerClientFactory.instance();
        FixtureDockerStrategy.initializeForContractTest();
        assertTrue(factory.isUsing(FixtureDockerStrategy.class),
            "Fixture strategy must win discovery; run unit tests without explicit Docker endpoint or cached strategy");
    }

    @Test void postgresReadinessIncludesBothLogStreams(){
        try(var pg=new PostgreSQLContainer("postgres:16-alpine").withStartupTimeout(Duration.ofSeconds(5))){
            pg.start();
            assertTrue(pg.isRunning());
        }
    }

    @Test void unmodifiedGenericContainerUsesTheBridge()throws Exception{
        try(GenericContainer<?> redis=new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379).withEnv("KEY","value")
            .waitingFor(Wait.forLogMessage(".*ready.*\\n",1)).withStartupTimeout(Duration.ofSeconds(10))){
            redis.start();
            assertTrue(redis.isRunning());assertTrue(redis.getMappedPort(6379)>0);
            assertEquals("127.0.0.1",redis.getHost());
            var result=redis.execInContainer("echo","example");
            assertEquals(7,result.getExitCode());assertEquals("out",result.getStdout().trim());
        }
    }
}
