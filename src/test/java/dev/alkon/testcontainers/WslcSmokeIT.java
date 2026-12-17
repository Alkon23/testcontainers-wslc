package dev.alkon.testcontainers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import java.sql.DriverManager;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in: these are ordinary unchanged Testcontainers consumer calls, not mocks. */
@EnabledIfEnvironmentVariable(named="WSLC_REAL_IT",matches="true")
class WslcSmokeIT {
    private void assertWslcSelected(){
        var factory = DockerClientFactory.instance();
        factory.getTransportConfig();
        assertTrue(factory.isUsing(WslcDockerClientProviderStrategy.class),
            "Expected real WSLC. Run WslcSmokeIT in a separate JVM from contract tests, " +
            "check TESTCONTAINERS_RYUK_DISABLED=true, wslc.exe and Docker strategy precedence.");
    }
    @Test void redisStartsAndExecutes()throws Exception {
        assertWslcSelected();
        try(GenericContainer<?> redis=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379)){
            redis.start();
            assertTrue(redis.getMappedPort(6379)>0);
            assertEquals("PONG",redis.execInContainer("redis-cli","ping").getStdout().trim());
        }
    }
    @Test void postgresPerformsRealQuery()throws Exception {
        assertWslcSelected();
        try(var pg=new PostgreSQLContainer("postgres:16-alpine")){
            pg.start();
            try(var connection=DriverManager.getConnection(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
                var statement=connection.createStatement();var rs=statement.executeQuery("select 42")){
                assertTrue(rs.next());assertEquals(42,rs.getInt(1));
            }
        }
    }
}
