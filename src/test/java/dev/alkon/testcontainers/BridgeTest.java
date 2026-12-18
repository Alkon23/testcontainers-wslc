package dev.alkon.testcontainers;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.*;
import com.github.dockerjava.api.exception.NotFoundException;
import org.testcontainers.dockerclient.DockerClientProviderStrategy;
import org.testcontainers.dockerclient.TransportConfig;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;

class BridgeTest {
    @org.junit.jupiter.api.BeforeAll
    static void initializeFixture(){
        // docker-java client setup can initialize the shared Testcontainers factory.
        FixtureDockerStrategy.initializeForContractTest();
    }

    @Test void realDockerJavaClientRoundTrip() throws Exception {
        FakeBackend backend=new FakeBackend();
        try(DockerBridge bridge=new DockerBridge(backend);
            DockerClient docker=DockerClientProviderStrategy.getClientForConfig(TransportConfig.builder().dockerHost(bridge.uri()).build())) {
            docker.pingCmd().exec();
            assertEquals("linux",docker.infoCmd().exec().getOsType());
            assertEquals("1.44",docker.versionCmd().exec().getApiVersion());
            assertThrows(NotFoundException.class,()->docker.inspectImageCmd("redis:7").exec());
            docker.pullImageCmd("docker.io/library/redis").withTag("7").start().awaitCompletion(10,TimeUnit.SECONDS);
            assertEquals(List.of("redis:7"),backend.pulls);
            assertEquals("redis:7",docker.inspectImageCmd("redis:7").exec().getRepoTags().getFirst());
            assertEquals(1,docker.listImagesCmd().exec().size());

            ExposedPort port=ExposedPort.tcp(6379);
            String id=docker.createContainerCmd("redis:7").withEnv("KEY=a b").withExposedPorts(port)
                .withLabels(Map.of("test","yes"))
                .withHostConfig(HostConfig.newHostConfig().withPortBindings(new PortBinding(Ports.Binding.empty(),port)))
                .exec().getId();
            assertTrue(backend.specs.isEmpty(),"Docker create must not run WSLC");
            assertFalse(docker.inspectContainerCmd(id).exec().getState().getRunning());
            docker.startContainerCmd(id).exec();
            var info=docker.inspectContainerCmd(id).exec();
            assertTrue(info.getState().getRunning());
            int mapped=Integer.parseInt(info.getNetworkSettings().getPorts().getBindings().get(port)[0].getHostPortSpec());
            var spec=backend.specs.values().iterator().next();
            assertEquals(mapped,spec.ports().get(6379));
            assertEquals(List.of("KEY=a b"),spec.env());
            assertEquals(1,docker.listContainersCmd().withLabelFilter(Map.of("test","yes")).exec().size());
            assertTrue(docker.listContainersCmd().withLabelFilter(Map.of("test","no")).exec().isEmpty());

            List<Frame> frames=Collections.synchronizedList(new ArrayList<>());
            try(var callback=new ResultCallback.Adapter<Frame>(){ @Override public void onNext(Frame f){frames.add(f);} }){
                docker.logContainerCmd(id).withStdOut(true).withStdErr(true).withFollowStream(true).exec(callback).awaitCompletion(10,TimeUnit.SECONDS);
            }
            assertTrue(frames.stream().anyMatch(f->f.getStreamType()==StreamType.STDOUT&&new String(f.getPayload(),UTF_8).equals("ready\n")));
            assertTrue(frames.stream().anyMatch(f->f.getStreamType()==StreamType.STDERR&&new String(f.getPayload(),UTF_8).equals("stderr\n")));

            String eid=docker.execCreateCmd(id).withCmd("echo","example").withAttachStdout(true).withAttachStderr(true).exec().getId();
            frames.clear();
            try(var callback=new ResultCallback.Adapter<Frame>(){ @Override public void onNext(Frame f){frames.add(f);} }){
                docker.execStartCmd(eid).exec(callback).awaitCompletion(10,TimeUnit.SECONDS);
            }
            assertEquals(7L,docker.inspectExecCmd(eid).exec().getExitCodeLong());
            assertEquals(2,frames.size());
            docker.killContainerCmd(id).exec();
            assertFalse(docker.inspectContainerCmd(id).exec().getState().getRunning());
            docker.removeContainerCmd(id).withForce(true).withRemoveVolumes(true).exec();
            assertTrue(backend.specs.isEmpty());
            assertThrows(NotFoundException.class,()->docker.inspectContainerCmd(id).exec());
        }
        assertTrue(backend.closed);
    }

    private static HttpResponse<String> send(DockerBridge b,String method,String path,String body)throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(b.uri().toString().replace("tcp:","http:")+path))
            .method(method,body.isEmpty()?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type","application/json").build(),HttpResponse.BodyHandlers.ofString());
    }

    @Test void rejectsUnsupportedCapabilitiesAndNeverTouchesOtherContainers()throws Exception {
        FakeBackend backend=new FakeBackend();
        try(DockerBridge bridge=new DockerBridge(backend)){
            assertEquals(200,send(bridge,"GET","/v1.32/_ping","").statusCode());
            assertEquals(200,send(bridge,"GET","/v1.44/_ping","").statusCode());
            assertNotEquals(0,bridge.uri().getPort());assertEquals("127.0.0.1",bridge.uri().getHost());
            assertEquals(501,send(bridge,"POST","/networks/create","{}").statusCode());
            for(String resource:List.of("networks","volumes","images")){
                String path="/"+resource+"/prune";
                assertEquals(501,send(bridge,"POST",path,"").statusCode());
                String foreign=URLEncoder.encode("{\"label\":[\"org.testcontainers.sessionId=other\"]}",UTF_8);
                assertEquals(501,send(bridge,"POST",path+"?filters="+foreign,"").statusCode());
            }
            assertEquals(501,send(bridge,"POST","/containers/create","{\"Image\":\"redis:7\",\"HostConfig\":{\"Privileged\":true}}").statusCode());
            assertEquals(404,send(bridge,"DELETE","/containers/foreign?force=true","").statusCode());
            assertTrue(backend.specs.isEmpty());
        }
    }

    @Test void bridgeCleansOwnedContainerOnClose()throws Exception {
        FakeBackend backend=new FakeBackend();
        try(DockerBridge bridge=new DockerBridge(backend);
            DockerClient docker=DockerClientProviderStrategy.getClientForConfig(TransportConfig.builder().dockerHost(bridge.uri()).build())){
            docker.pullImageCmd("docker.io/library/redis").withTag("7").start().awaitCompletion(10,TimeUnit.SECONDS);
            String id=docker.createContainerCmd("redis:7").exec().getId();
            docker.startContainerCmd(id).exec();
            assertEquals(1,backend.specs.size());
        }
        assertTrue(backend.specs.isEmpty());assertTrue(backend.closed);
    }

    @Test void lateContainerTeardownSeesRemovalInsteadOfRetryableServiceFailure() throws Exception {
        try (DockerBridge bridge = new DockerBridge(new FakeBackend());
             DockerClient docker = DockerClientProviderStrategy.getClientForConfig(
                 TransportConfig.builder().dockerHost(bridge.uri()).build())) {
            docker.pullImageCmd("redis").withTag("7").start().awaitCompletion(10,TimeUnit.SECONDS);
            String id = docker.createContainerCmd("redis:7").exec().getId();
            docker.startContainerCmd(id).exec();
            bridge.shutdownCleanup();

            String path = "/v1.44/containers/" + id;
            assertEquals(404, send(bridge,"GET",path+"/json","").statusCode());
            assertEquals(404, send(bridge,"POST",path+"/kill","").statusCode());
            assertEquals(404, send(bridge,"POST",path+"/stop","").statusCode());
            assertEquals(204, send(bridge,"DELETE",path,"").statusCode());
            assertEquals(503, send(bridge,"POST",path+"/start","").statusCode());
        }
    }

    @Test void archiveUploadsReuseTheCreatedContainerAndAllowCleanupBeforeStart() throws Exception {
        FakeBackend backend = new FakeBackend();
        try (DockerBridge bridge = new DockerBridge(backend)) {
            send(bridge,"POST","/images/create?fromImage=redis&tag=7","");
            for (boolean start : List.of(false,true)) {
                var response = send(bridge,"POST","/containers/create","{\"Image\":\"redis:7\"}");
                String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body()).get("Id").asText();
                String path = "/v1.44/containers/" + id;
                assertEquals(400,send(bridge,"PUT",path+"/archive?path=relative","data").statusCode());
                assertTrue(backend.specs.isEmpty());
                for (String dest : List.of("/","/tmp")) {
                    assertEquals(200,send(bridge,"PUT",path+"/archive?path="+dest,"data").statusCode());
                    assertArrayEquals("data".getBytes(UTF_8),backend.uploads.get(dest));
                }
                assertTrue(backend.running.isEmpty());
                if (start) {
                    assertEquals(204,send(bridge,"POST",path+"/start","").statusCode());
                    assertEquals(1,backend.running.size());
                    assertEquals(200,send(bridge,"PUT",path+"/archive?path=/tmp","more").statusCode());
                    assertArrayEquals("more".getBytes(UTF_8),backend.uploads.get("/tmp"));
                }
                assertEquals(204,send(bridge,"DELETE",path,"").statusCode());
                assertTrue(backend.specs.isEmpty());
            }
        }
    }

    @Test void frameUsesDockerNetworkByteOrder()throws Exception {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        DockerFrames.write(out,2,new byte[]{65,66},2);
        assertArrayEquals(new byte[]{2,0,0,0,0,0,0,2,65,66},out.toByteArray());
    }
}
