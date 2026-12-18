package dev.alkon.testcontainers;

import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static java.nio.charset.StandardCharsets.UTF_8;

final class FakeBackend implements RuntimeBackend {
    final Map<String,Spec> specs = new ConcurrentHashMap<>();
    final Set<String> running = ConcurrentHashMap.newKeySet();
    final List<String> pulls = Collections.synchronizedList(new ArrayList<>());
    boolean closed;
    final Map<String,byte[]> uploads = new ConcurrentHashMap<>();
    @Override public String create(Spec s){
        if(specs.putIfAbsent(s.name(),s)!=null)throw new IllegalStateException("duplicate container");
        return s.name();
    }
    @Override public void startCreated(String name){running.add(name);}
    @Override public void copyArchive(String name,String path,InputStream archive)throws IOException{
        if(!specs.containsKey(name))throw new IOException("missing container");
        uploads.put(path,archive.readAllBytes());
    }
    @Override public boolean available(){return true;}
    @Override public void pull(String image){pulls.add(image);}
    @Override public String start(Spec s){specs.put(s.name(),s);running.add(s.name());return s.name();}
    @Override public State state(String name){return new State(running.contains(name),specs.containsKey(name));}
    @Override public void stop(String name){running.remove(name);}
    @Override public void remove(String name){running.remove(name);specs.remove(name);}
    @Override public Result exec(String name,List<String> command,String user){return new Result(7,"out\n".getBytes(UTF_8),"err\n".getBytes(UTF_8));}
    @Override public void logs(String name,boolean follow,String tail,boolean timestamps,boolean stdout,boolean stderr,OutputStream target)throws IOException {
        if (specs.get(name).image().endsWith("postgres:16-alpine")) {
            // The temporary server logs to stdout; the final server logs to stderr.
            byte[] ready = "LOG:  database system is ready to accept connections\n".getBytes(UTF_8);
            if (stdout) DockerFrames.write(target,1,ready,ready.length);
            if (stderr && follow) DockerFrames.write(target,2,ready,ready.length);
            return;
        }
        byte[] o="ready\n".getBytes(UTF_8),e="stderr\n".getBytes(UTF_8);
        if(stdout)DockerFrames.write(target,1,o,o.length);if(stderr)DockerFrames.write(target,2,e,e.length);
    }
    @Override public void close(){closed=true;}
}
