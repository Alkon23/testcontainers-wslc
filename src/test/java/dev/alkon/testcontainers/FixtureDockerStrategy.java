package dev.alkon.testcontainers;

import java.io.IOException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.dockerclient.*;

/** Test-classpath-only provider; cannot be shipped in production jar. */
public final class FixtureDockerStrategy extends DockerClientProviderStrategy {
    // IDEs can import Surefire properties into real integration tests. Only opt in
    // during provider discovery on the contract test's thread.
    private static final ThreadLocal<Boolean> discovering = new ThreadLocal<>();

    static void initializeForContractTest(){
        discovering.set(true);
        try {
            DockerClientFactory.instance().getTransportConfig();
        } finally {
            discovering.remove();
        }
    }

    private DockerBridge bridge;
    @Override public String getDescription(){return "WSLC bridge contract fixture";}
    @Override protected boolean isApplicable(){return Boolean.TRUE.equals(discovering.get());}
    @Override protected boolean isPersistable(){return false;}
    @Override protected int getPriority(){return Integer.MAX_VALUE;}
    @Override public synchronized TransportConfig getTransportConfig(){
        if(bridge==null)try{bridge=new DockerBridge(new FakeBackend());}catch(IOException e){throw new IllegalStateException(e);}
        return TransportConfig.builder().dockerHost(bridge.uri()).build();
    }
}
