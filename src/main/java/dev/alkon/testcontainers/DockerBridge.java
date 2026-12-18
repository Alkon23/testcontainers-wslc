package dev.alkon.testcontainers;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.*;
import org.testcontainers.DockerClientFactory;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Experimental, deliberately narrow, loopback-only Docker wire protocol implementation. */
final class DockerBridge implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(DockerBridge.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern API_PREFIX = Pattern.compile("^/v1\\.\\d+(?=/)");
    private static final int MAX_REQUEST = 1024 * 1024;
    private static final String STREAM = "application/vnd.docker.raw-stream";
    private final RuntimeBackend backend;
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Container> containers = new ConcurrentHashMap<>();
    private final Map<String, Image> images = new ConcurrentHashMap<>();
    private final Map<String, Exec> execs = new ConcurrentHashMap<>();
    private final Set<Integer> assignedPorts = new HashSet<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean cleanupStarted = new AtomicBoolean();
    private volatile boolean draining;
    private final Set<String> removedDuringShutdown = ConcurrentHashMap.newKeySet();
    private final String session = UUID.randomUUID().toString().substring(0, 8);
    private final Thread shutdown;

    DockerBridge(RuntimeBackend backend) throws IOException {
        this.backend = backend;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32);
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        // HttpServer's dispatcher inherits daemon status from the caller.
        Thread initializer = Thread.ofPlatform().daemon().start(server::start);
        try { initializer.join(); } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); server.stop(0); executor.shutdownNow(); throw new IOException(e);
        }
        shutdown = new Thread(this::shutdownCleanup, "wslc-bridge-cleanup");
        java.lang.Runtime.getRuntime().addShutdownHook(shutdown);
    }

    URI uri() { return URI.create("tcp://127.0.0.1:" + server.getAddress().getPort()); }

    private static final class Fault extends RuntimeException {
        final int status;
        Fault(int status, String message) { super(message); this.status = status; }
    }
    private static Fault unsupported(String message) { return new Fault(501, "WSLC PoC: " + message); }
    private static Fault invalid(String message) { return new Fault(400, message); }
    private static Fault missing(String message) { return new Fault(404, message); }
    private static String id() { return UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""); }
    private record Image(String name, String id, Instant pulled) {}
    private static final class Container {
        final String id, name, image, imageId;
        final RuntimeBackend.Spec spec;
        final JsonNode config;
        final Instant created = Instant.now();
        String nativeId;
        boolean attempted, removed;
        Container(String id, String name, Image image, RuntimeBackend.Spec spec, JsonNode config) {
            this.id=id; this.name=name; this.image=image.name(); this.imageId=image.id(); this.spec=spec; this.config=config;
        }
    }
    private static final class Exec {
        final Container container; final List<String> cmd; final String user;
        final boolean stdout, stderr;
        boolean running, started; Integer exitCode;
        Exec(Container container, List<String> cmd, String user, boolean stdout, boolean stderr) {
            this.container=container; this.cmd=cmd; this.user=user; this.stdout=stdout; this.stderr=stderr;
        }
    }

    private void handle(HttpExchange x) {
        try {
            if (closed.get()) throw new Fault(503, "Bridge is shutting down");
            route(x, API_PREFIX.matcher(x.getRequestURI().getPath()).replaceFirst(""), query(x));
        } catch (Fault f) {
            error(x, f.status, f.getMessage());
        } catch (Exception e) {
            // Do not leak credentials in env, query or CLI error output.
            LOG.log(System.Logger.Level.WARNING, "Bridge " + x.getRequestMethod() + " failed (" +
                (x.getResponseCode() == -1 ? "before response" : "during response") + "): " + e.getClass().getSimpleName());
            error(x, 500, e instanceof IOException ? e.getMessage() : "Bridge operation failed");
        } finally { x.close(); }
    }

    private void route(HttpExchange x, String path, Map<String,String> q) throws IOException {
        String method = x.getRequestMethod();
        if (method.equals("POST") && Set.of("/networks/prune","/volumes/prune","/images/prune").contains(path)) {
            JsonNode filters = JSON.readTree(q.getOrDefault("filters","{}"));
            String sessionLabel = DockerClientFactory.TESTCONTAINERS_SESSION_ID_LABEL + "=" + DockerClientFactory.SESSION_ID;
            if (!filters.isObject() || filters.size()!=1 || !strings(filters.path("label")).contains(sessionLabel)) {
                throw unsupported("prune requires current Testcontainers session labels");
            }
            // This bridge creates no networks, volumes or labelled images. Pulled
            // images are shared cache entries, never candidates for session cleanup.
            switch (path) {
                case "/networks/prune" -> json(x,200,Map.of("NetworksDeleted",List.of()));
                case "/volumes/prune" -> json(x,200,Map.of("VolumesDeleted",List.of(),"SpaceReclaimed",0));
                default -> json(x,200,Map.of("ImagesDeleted",List.of(),"SpaceReclaimed",0));
            }
            return;
        }
        if (draining && !isContainerCleanup(method, path)) {
            throw new Fault(503,"Bridge is shutting down");
        }
        if (path.equals("/_ping") && (method.equals("GET") || method.equals("HEAD"))) {
            x.getResponseHeaders().set("API-Version", "1.44");
            x.getResponseHeaders().set("OSType", "linux");
            if (method.equals("HEAD")) { empty(x, 200); return; }
            bytes(x,200,"text/plain", "OK".getBytes(StandardCharsets.UTF_8)); return;
        }
        if (method.equals("GET") && path.equals("/version")) {
            json(x,200,Map.of("Version","24.0.0-wslc-poc","ApiVersion","1.44","MinAPIVersion","1.32",
                "Os","linux","Arch",arch(),"Platform",Map.of("Name","WSLC compatibility PoC"))); return;
        }
        if (method.equals("GET") && path.equals("/info")) {
            json(x,200,Map.of("ID","wslc-"+session,"Name","wslc-bridge","OSType","linux","OperatingSystem","WSL Containers (bridge)",
                "Architecture",arch(),"ServerVersion","24.0.0-wslc-poc","MemTotal",0,"NCPU",0,"Labels",List.of("experimental.wslc.bridge=true"))); return;
        }
        if (method.equals("POST") && path.equals("/images/create")) {
            if (q.containsKey("fromSrc")) throw unsupported("image import");
            if (q.containsKey("platform")) throw unsupported("explicit platform");
            String name = q.get("fromImage"); if (name == null) throw invalid("fromImage required");
            String tag = q.get("tag");
            if (tag != null && !tag.isBlank() && !name.contains("@") && name.lastIndexOf(':') <= name.lastIndexOf('/')) name += (tag.startsWith("sha256:") ? "@" : ":") + tag;
            name = imageName(name);
            backend.pull(name);
            Image im = new Image(name,"sha256:"+id(),Instant.now()); images.put(name,im);
            bytes(x,200,"application/json", (JSON.writeValueAsString(Map.of("status","Download complete (WSLC)", "id",name))+"\n").getBytes(StandardCharsets.UTF_8)); return;
        }
        if (method.equals("GET") && path.equals("/images/json")) {
            if (q.containsKey("filters") && !q.get("filters").equals("{}")) throw unsupported("image filters");
            json(x,200,images.values().stream().map(i -> Map.of("Id",i.id(),"RepoTags",List.of(i.name()),
                "Created",i.pulled().getEpochSecond(),"Size",0,"Labels",Map.of())).toList()); return;
        }
        if (method.equals("GET") && path.startsWith("/images/") && path.endsWith("/json")) {
            String name = path.substring(8,path.length()-5);
            Image im = image(name);
            json(x,200,Map.of("Id",im.id(),"RepoTags",List.of(im.name()),"Created",im.pulled().toString(),
                "Architecture",arch(),"Os","linux","Config",Map.of(),"Size",0)); return;
        }
        if (method.equals("POST") && path.equals("/containers/create")) {
            json(x,201,Map.of("Id",create(body(x)).id,"Warnings",List.of())); return;
        }
        if (method.equals("GET") && path.equals("/containers/json")) {
            var result = new ArrayList<Map<String,Object>>();
            JsonNode filters = q.containsKey("filters") ? JSON.readTree(q.get("filters")) : JSON.createObjectNode();
            if (!filters.isObject()) throw invalid("filters must be object");
            for (Iterator<String> it=filters.fieldNames();it.hasNext();) {
                if (!Set.of("label","id").contains(it.next())) throw unsupported("container filter");
            }
            for (Container c : containers.values()) synchronized(c) {
                if (c.removed || !matches(c,filters)) continue;
                RuntimeBackend.State state = state(c);
                if (!state.running() && !q.getOrDefault("all","false").matches("true|1")) continue;
                result.add(Map.of("Id",c.id,"Names",List.of("/"+c.name),"Image",c.image,"ImageID",c.imageId,
                    "Labels",c.spec.labels(),"State",status(c,state),"Status",status(c,state),"Created",c.created.getEpochSecond()));
            }
            json(x,200,result); return;
        }
        if (path.startsWith("/containers/")) {
            String[] parts = path.split("/");
            if (parts.length < 3) throw missing("missing container");
            Container c = containers.get(parts[2]);
            if (c==null && parts.length==3 && method.equals("DELETE") && removedDuringShutdown.contains(parts[2])) {
                empty(x,204); return;
            }
            if (c==null) throw missing("unknown bridge container");
            if (parts.length==3 && method.equals("DELETE")) {
                synchronized(c){ remove(c); }
                empty(x,204); return;
            }
            if (parts.length==4) {
                String action=parts[3];
                if (method.equals("GET") && action.equals("logs")) {
                    synchronized(c) { checkLive(c); if (!c.attempted) throw new Fault(409,"Container has not started"); }
                    String tail=q.getOrDefault("tail","all"); if (!tail.matches("all|[0-9]{1,9}")) throw invalid("invalid tail");
                    if (q.containsKey("since") && !q.get("since").equals("0") || q.containsKey("until") && !q.get("until").equals("0")) throw unsupported("log time filters");
                    x.getResponseHeaders().set("Content-Type",STREAM); x.sendResponseHeaders(200,0);
                    backend.logs(c.name,bool(q,"follow"),tail,bool(q,"timestamps"),bool(q,"stdout"),bool(q,"stderr"),x.getResponseBody()); return;
                }
                synchronized(c) {
                    checkLive(c);
                    if (method.equals("GET") && action.equals("json")) { json(x,200,inspect(c)); return; }
                    if (method.equals("PUT") && action.equals("archive")) {
                        String destination = q.get("path");
                        if (destination == null || !destination.startsWith("/") || destination.indexOf('\0') >= 0)
                            throw invalid("absolute archive destination required");
                        if (bool(q,"noOverwriteDirNonDir") || bool(q,"copyUIDGID"))
                            throw unsupported("archive overwrite or ownership options");
                        // Testcontainers uploads files between Docker create and start.
                        if (c.nativeId == null) {
                            if (c.attempted) throw new Fault(409,"Container startup failed");
                            c.nativeId = backend.create(c.spec);
                        }
                        backend.copyArchive(c.name, destination, x.getRequestBody());
                        empty(x,200); return;
                    }
                    if (method.equals("POST") && action.equals("start")) {
                        if (c.attempted) throw unsupported("restart of previously started container");
                        c.attempted=true;
                        if (c.nativeId == null) c.nativeId=backend.start(c.spec);
                        else backend.startCreated(c.name);
                        empty(x,204); return;
                    }
                    if (method.equals("POST") && (action.equals("stop") || action.equals("kill"))) {
                        if (action.equals("kill") && q.containsKey("signal") && !Set.of("SIGKILL","KILL","9").contains(q.get("signal"))) throw unsupported("custom kill signal");
                        // Docker kill used for teardown is intentionally translated to graceful stop in PoC.
                        if (c.nativeId!=null && state(c).running()) backend.stop(c.name);
                        empty(x,204); return;
                    }
                    if (method.equals("POST") && action.equals("exec")) {
                        JsonNode b=body(x);
                        if (b.path("Tty").asBoolean() || b.path("AttachStdin").asBoolean() || b.path("Privileged").asBoolean()
                            || nonempty(b.path("Env")) || !b.path("WorkingDir").asText("").isEmpty()) throw unsupported("interactive/privileged/configured exec");
                        List<String> cmd=strings(b.path("Cmd")); if (cmd.isEmpty()) throw invalid("empty exec command");
                        String eid=id(); execs.put(eid,new Exec(c,cmd,b.path("User").asText(""),b.path("AttachStdout").asBoolean(),b.path("AttachStderr").asBoolean()));
                        json(x,201,Map.of("Id",eid)); return;
                    }
                }
            }
        }
        if (path.startsWith("/exec/")) {
            String[] p=path.split("/");
            if (p.length!=4) throw missing("unknown exec endpoint");
            Exec e=execs.get(p[2]); if (e==null) throw missing("unknown exec");
            if (method.equals("GET") && p[3].equals("json")) {
                synchronized(e){ ObjectNode result=JSON.createObjectNode().put("ID",p[2]).put("Running",e.running).put("ContainerID",e.container.id);
                    if(e.exitCode!=null) result.put("ExitCode",e.exitCode); else result.putNull("ExitCode");
                    json(x,200,result); } return;
            }
            if (method.equals("POST") && p[3].equals("start")) {
                JsonNode b=body(x); if (b.path("Detach").asBoolean() || b.path("Tty").asBoolean()) throw unsupported("detached/TTY exec");
                synchronized(e){ if(e.started) throw new Fault(409,"Exec already started"); e.started=true; e.running=true; }
                RuntimeBackend.Result result;
                try { result=backend.exec(e.container.name,e.cmd,e.user); }
                catch(IOException ex){ synchronized(e){e.running=false;} throw ex; }
                synchronized(e){e.running=false; e.exitCode=result.exitCode();}
                x.getResponseHeaders().set("Content-Type",STREAM); x.sendResponseHeaders(200,0);
                if(e.stdout) DockerFrames.write(x.getResponseBody(),1,result.stdout(),result.stdout().length);
                if(e.stderr) DockerFrames.write(x.getResponseBody(),2,result.stderr(),result.stderr().length);
                return;
            }
        }
        throw unsupported("requested endpoint is not implemented");
    }

    private Container create(JsonNode b) throws IOException {
        if (!b.isObject()) throw invalid("container config must be object");
        JsonNode h=b.path("HostConfig");
        for(String key:List.of("Binds","Mounts","VolumesFrom","Links","Devices","DeviceRequests","CapAdd","CapDrop","SecurityOpt","Tmpfs","ExtraHosts","Dns","DnsSearch","GroupAdd","Ulimits"))
            if(nonempty(h.path(key))) throw unsupported(key);
        for(String key:List.of("Privileged","AutoRemove","ReadonlyRootfs","PublishAllPorts"))
            if(h.path(key).asBoolean()) throw unsupported(key);
        for(String key:List.of("Memory","MemorySwap","NanoCpus","CpuShares","CpuPeriod","CpuQuota","PidsLimit","ShmSize"))
            if(h.path(key).asLong(0)>0) throw unsupported(key);
        for(String key:List.of("NetworkMode","PidMode","IpcMode","UTSMode"))
            if(!Set.of("","default","bridge").contains(h.path(key).asText(""))) throw unsupported(key);
        if(nonempty(b.path("NetworkingConfig").path("EndpointsConfig")) || nonempty(b.path("Volumes")) || b.path("Tty").asBoolean() || b.path("OpenStdin").asBoolean()) throw unsupported("network/volume/interactive config");
        if(!Set.of("","no").contains(h.path("RestartPolicy").path("Name").asText(""))) throw unsupported("restart policy");
        if(b.path("Labels").path("org.testcontainers.reuse.hash").isTextual()) throw unsupported("reuse");
        Image image=image(b.path("Image").asText(""));
        List<String> entry=strings(b.path("Entrypoint")); if(entry.size()>1) throw unsupported("multi-element entrypoint");
        String id=id(), name="tc-wslc-"+session+"-"+id.substring(0,16);
        Map<String,String> labels=new LinkedHashMap<>();
        b.path("Labels").fields().forEachRemaining(f -> labels.put(f.getKey(),f.getValue().asText()));
        Map<Integer,Integer> ports=new LinkedHashMap<>();
        try {
            for(var it=h.path("PortBindings").fields();it.hasNext();) {
                var field=it.next(); String[] key=field.getKey().split("/");
                if(key.length!=2 || !key[1].equals("tcp")) throw unsupported("only TCP ports");
                int internal=port(key[0]); JsonNode bindings=field.getValue();
                if(!bindings.isArray() || bindings.size()!=1) throw unsupported("only one binding per port");
                JsonNode bind=bindings.get(0);
                if(!Set.of("","0.0.0.0","127.0.0.1").contains(bind.path("HostIp").asText(""))) throw unsupported("specific non-loopback bind address");
                String requested=bind.path("HostPort").asText("");
                ports.put(internal,reserve(requested.isBlank()||requested.equals("0")?0:port(requested)));
            }
            Container c=new Container(id,name,image,new RuntimeBackend.Spec(name,image.name(),strings(b.path("Env")),strings(b.path("Cmd")),
                entry.isEmpty()?"":entry.getFirst(),b.path("User").asText(""),b.path("WorkingDir").asText(""),Map.copyOf(labels),Map.copyOf(ports)), b);
            containers.put(id,c); return c;
        }catch(IOException|RuntimeException e){ release(ports.values()); throw e; }
    }
    private synchronized int reserve(int requested) throws IOException {
        for(int i=0;i<20;i++) {
            try(ServerSocket s=new ServerSocket()) {
                s.bind(new InetSocketAddress("127.0.0.1",requested));
                int p=s.getLocalPort(); if(assignedPorts.add(p)) return p;
            }
            if(requested!=0) throw new Fault(409,"Requested port already assigned");
        }
        throw new IOException("Unable to allocate port");
    }
    private synchronized void release(Collection<Integer> ports){assignedPorts.removeAll(ports);}
    private static int port(String s) {try{int p=Integer.parseInt(s);if(p<1||p>65535)throw invalid("invalid port");return p;}catch(NumberFormatException e){throw invalid("invalid port");}}
    private static String imageName(String s) {
        if(!s.matches("[a-zA-Z0-9][a-zA-Z0-9._:/@-]{0,511}")) throw invalid("invalid image reference");
        if(!s.contains("@") && s.lastIndexOf(':')<=s.lastIndexOf('/')) s+=":latest";
        // Normalize Docker Hub shorthand without changing private registry names.
        if(s.startsWith("docker.io/library/")) s=s.substring(18);
        else if(s.startsWith("docker.io/")) s=s.substring(10);
        return s;
    }
    private Image image(String name) {
        if(name.startsWith("sha256:")) return images.values().stream().filter(i->i.id().equals(name)).findFirst().orElseThrow(()->missing("unknown image"));
        Image i=images.get(imageName(name));if(i==null)throw missing("image not pulled by this bridge");return i;
    }
    private static String arch(){return switch(System.getProperty("os.arch")){case "amd64","x86_64"->"amd64";case "aarch64","arm64"->"arm64";default->System.getProperty("os.arch");};}
    private static boolean nonempty(JsonNode n){return !n.isMissingNode()&&!n.isNull()&&(n.isContainerNode()?n.size()>0:!n.asText("").isEmpty());}
    private static List<String> strings(JsonNode n){if(n.isMissingNode()||n.isNull())return List.of();if(!n.isArray())throw invalid("expected array");var l=new ArrayList<String>();n.forEach(v->{if(!v.isTextual())throw invalid("expected string");l.add(v.asText());});return List.copyOf(l);}
    private static boolean matches(Container c,JsonNode f){
        for(String label:strings(f.path("label"))){int eq=label.indexOf('=');if(eq<0){if(!c.spec.labels().containsKey(label))return false;}else if(!Objects.equals(c.spec.labels().get(label.substring(0,eq)),label.substring(eq+1)))return false;}
        List<String> ids=strings(f.path("id"));return ids.isEmpty()||ids.stream().anyMatch(c.id::startsWith);
    }
    private RuntimeBackend.State state(Container c)throws IOException{
        if(c.nativeId==null)return new RuntimeBackend.State(false,false);
        return backend.state(c.nativeId);
    }
    private static String status(Container c,RuntimeBackend.State s){return s.running()?"running":c.attempted?"exited":"created";}
    private void checkLive(Container c){if(c.removed)throw missing("container removed");}
    private Map<String,Object> inspect(Container c)throws IOException{
        RuntimeBackend.State s=state(c);
        if(c.nativeId!=null&&!s.exists())throw missing("native container disappeared");
        ObjectNode ports=JSON.createObjectNode(); c.spec.ports().forEach((internal,external)->ports.set(internal+"/tcp",
            JSON.createArrayNode().add(JSON.createObjectNode().put("HostIp","127.0.0.1").put("HostPort",Integer.toString(external)))));
        ObjectNode state=JSON.createObjectNode().put("Running",s.running()).put("Status",status(c,s)).put("Paused",false).put("Restarting",false)
            .put("Dead",false).put("OOMKilled",false).put("Error","");
        state.putNull("ExitCode"); // CLI list does not expose authoritative exit code.
        return Map.of("Id",c.id,"Name","/"+c.name,"Image",c.imageId,"Created",c.created.toString(),
            "Config",c.config,"HostConfig",c.config.path("HostConfig"),"State",state,"NetworkSettings",
            Map.of("Ports",ports,"Networks",Map.of()),"Mounts",List.of());
    }
    private void remove(Container c)throws IOException{
        if(c.removed)return;
        if(c.nativeId == null ? c.attempted : state(c).exists())backend.remove(c.name);
        if(draining)removedDuringShutdown.add(c.id);
        c.removed=true;containers.remove(c.id);release(c.spec.ports().values());execs.entrySet().removeIf(e->e.getValue().container==c);
    }
    private static Map<String,String> query(HttpExchange x){
        Map<String,String> q=new HashMap<>();String raw=x.getRequestURI().getRawQuery();if(raw!=null)for(String pair:raw.split("&")){
            String[] p=pair.split("=",2);q.put(URLDecoder.decode(p[0],StandardCharsets.UTF_8),p.length==1?"":URLDecoder.decode(p[1],StandardCharsets.UTF_8));}
        return q;
    }
    private static boolean bool(Map<String,String> q,String key){return Set.of("1","true").contains(q.getOrDefault(key,"false"));}
    private static JsonNode body(HttpExchange x)throws IOException{byte[] bytes=x.getRequestBody().readNBytes(MAX_REQUEST+1);if(bytes.length>MAX_REQUEST)throw new Fault(413,"Request too large");return bytes.length==0?JSON.createObjectNode():JSON.readTree(bytes);}
    private static void json(HttpExchange x,int status,Object payload)throws IOException{bytes(x,status,"application/json",JSON.writeValueAsBytes(payload));}
    private static void bytes(HttpExchange x,int status,String type,byte[] b)throws IOException{x.getResponseHeaders().set("Content-Type",type);x.sendResponseHeaders(status,b.length);x.getResponseBody().write(b);}
    private static void empty(HttpExchange x,int status)throws IOException{x.sendResponseHeaders(status,-1);}
    private static void error(HttpExchange x,int status,String message){if(x.getResponseCode()!=-1)return;try{json(x,status,Map.of("message",Objects.requireNonNullElse(message,"Bridge error")));}catch(IOException ignored){}}
    private void cleanupOwned(){
        if(!cleanupStarted.compareAndSet(false,true))return;
        // Only this bridge's generated container names; never prune the runtime.
        for(Container c:containers.values()) synchronized(c){
            try{remove(c);}catch(Exception e){LOG.log(System.Logger.Level.WARNING,"Could not remove owned container "+c.name+"; remove manually");}
        }
        backend.close();
    }

    // Spring may stop a container concurrently with the JVM reaper. Let the
    // normal handlers inspect it or report 404 if cleanup already removed it.
    private static boolean isContainerCleanup(String method, String path) {
        return switch (method) {
            case "GET" -> path.equals("/containers/json") || path.matches("/containers/[^/]+/json");
            case "POST" -> path.matches("/containers/[^/]+/(kill|stop)");
            case "DELETE" -> path.matches("/containers/[^/]+");
            default -> false;
        };
    }

    void shutdownCleanup(){
        // JVMHookResourceReaper runs concurrently, even with no containers left.
        // Leave the daemon dispatcher alive until JVM exit for its list/delete/prune
        // calls. Native cleanup must also work if the reaper never runs.
        draining=true;
        cleanupOwned();
    }

    @Override public void close(){
        if(!closed.compareAndSet(false,true))return;
        server.stop(0);
        cleanupOwned();
        executor.shutdownNow();
        try{java.lang.Runtime.getRuntime().removeShutdownHook(shutdown);}catch(IllegalStateException ignored){}
    }
}
