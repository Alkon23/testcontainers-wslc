package dev.alkon.testcontainers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DOCKER_REAL_IT",matches="true")
class DockerFallbackIT {
    @Test void existingDockerStillWorks()throws Exception{
        assertNotEquals("wslc-bridge",DockerClientFactory.instance().client().infoCmd().exec().getName());
        try(GenericContainer<?> redis=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379)){
            redis.start();assertEquals("PONG",redis.execInContainer("redis-cli","ping").getStdout().trim());
        }
    }
}
