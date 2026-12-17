package dev.alkon.testcontainers;

import org.testcontainers.dockerclient.DockerClientProviderStrategy;
import org.testcontainers.dockerclient.TransportConfig;
import java.io.IOException;
import java.util.Locale;

/** Automatically discovered by Testcontainers' ServiceLoader. No static side effects. */
public final class WslcDockerClientProviderStrategy extends DockerClientProviderStrategy {
    private static final System.Logger LOG=System.getLogger(WslcDockerClientProviderStrategy.class.getName());
    private DockerBridge bridge;
    private WslcCli cli;
    private Boolean available;

    static boolean eligible(String os,String mode,String ryukDisabled) {
        return os.toLowerCase(Locale.ROOT).startsWith("windows") &&
            ("auto".equals(mode)||"prefer".equals(mode)) && Boolean.parseBoolean(ryukDisabled);
    }

    @Override protected boolean isApplicable() {
        String mode=System.getProperty("testcontainers.wslc.mode","auto");
        if(!eligible(System.getProperty("os.name",""),mode,System.getenv("TESTCONTAINERS_RYUK_DISABLED"))) {
            if(System.getProperty("os.name","").startsWith("Windows") && !"off".equals(mode))
                LOG.log(System.Logger.Level.DEBUG,"WSLC PoC inactive: requires TESTCONTAINERS_RYUK_DISABLED=true");
            return false;
        }
        synchronized(this) {
            if(available==null) {
                cli=new WslcCli(System.getProperty("testcontainers.wslc.executable","wslc.exe"));
                available=cli.available();
                if(!available){cli.close();cli=null;}
            }
            return available;
        }
    }

    @Override protected int getPriority() {
        // Explicit DOCKER_HOST and persisted Docker strategy always precede SPI ordering.
        return "prefer".equals(System.getProperty("testcontainers.wslc.mode","auto")) ? 10000 : -1000;
    }
    @Override protected boolean isPersistable() { return false; }
    @Override public String getDescription(){return "WSLC experimental embedded Docker API bridge (CLI)";}
    @Override public synchronized TransportConfig getTransportConfig(){
        if(bridge==null){
            if(!isApplicable())throw new IllegalStateException("WSLC bridge is unavailable or not opted in");
            try{ bridge=new DockerBridge(cli); }
            catch(IOException e){cli.close();throw new IllegalStateException("Could not start WSLC bridge",e);}
        }
        return TransportConfig.builder().dockerHost(bridge.uri()).build();
    }
}
