package dev.alkon.testcontainers;

import org.junit.jupiter.api.Test;
import org.testcontainers.dockerclient.DockerClientProviderStrategy;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StrategyTest {
    @Test void serviceLoaderDiscoversProviderWithoutStartingAnything(){
        assertTrue(ServiceLoader.load(DockerClientProviderStrategy.class).stream()
            .anyMatch(p->p.type()==WslcDockerClientProviderStrategy.class));
    }
    @Test void fallbackPolicy(){
        assertFalse(WslcDockerClientProviderStrategy.eligible("Linux","auto","true"));
        assertFalse(WslcDockerClientProviderStrategy.eligible("Mac OS X","prefer","true"));
        assertFalse(WslcDockerClientProviderStrategy.eligible("Windows 11","off","true"));
        assertFalse(WslcDockerClientProviderStrategy.eligible("Windows 11","auto",null));
        assertTrue(WslcDockerClientProviderStrategy.eligible("Windows 11","auto","true"));
        assertTrue(WslcDockerClientProviderStrategy.eligible("Windows 11","prefer","true"));
        assertFalse(new WslcDockerClientProviderStrategy().isPersistable());
    }
    @Test void cliArgumentsKeepValuesSeparateAndBindToLoopback(){
        var s=new RuntimeBackend.Spec("tc-wslc-example","postgres:16",List.of("PASSWORD=with spaces & symbols"),
            List.of("arg1","arg with space"),"","", "",Map.of("label","yes"),Map.of(5432,49152));
        var args=WslcCli.runArguments(s);
        assertEquals(List.of("run","-d","--name","tc-wslc-example","-e","PASSWORD=with spaces & symbols",
            "--label","label=yes","-p","127.0.0.1:49152:5432","postgres:16","arg1","arg with space"),args);
    }
}
