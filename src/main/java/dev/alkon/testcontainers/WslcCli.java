package dev.alkon.testcontainers;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** ProcessBuilder only: never invokes cmd.exe, PowerShell or a shell on the Windows host. */
final class WslcCli implements RuntimeBackend {
    private static final Pattern ID = Pattern.compile("(?i)[a-f0-9]{12,64}|[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private final String executable;
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Process> children = ConcurrentHashMap.newKeySet();
    private final Duration timeout = Duration.ofSeconds(Long.getLong("testcontainers.wslc.commandTimeoutSeconds", 180L));

    WslcCli(String executable) { this.executable = executable; }

    @Override public boolean available() {
        try {
            return invoke(List.of("container", "list", "--quiet", "--no-trunc"), Duration.ofSeconds(10)).exitCode() == 0;
        } catch (IOException e) { return false; }
    }

    private Process spawn(List<String> args) throws IOException {
        var command = new ArrayList<String>(); command.add(executable); command.addAll(args);
        Process p = new ProcessBuilder(command).start();
        children.add(p); return p;
    }

    private Result invoke(List<String> args, Duration limit) throws IOException {
        return invoke(args, limit, InputStream.nullInputStream());
    }

    private Result invoke(List<String> args, Duration limit, InputStream input) throws IOException {
        Process p = spawn(args);
        Future<Long> writer = io.submit(() -> {
            try (OutputStream stdin = p.getOutputStream()) { return input.transferTo(stdin); }
        });
        Future<byte[]> out = io.submit(() -> boundedRead(p.getInputStream()));
        Future<byte[]> err = io.submit(() -> boundedRead(p.getErrorStream()));
        try {
            if (!p.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) throw new IOException("WSLC command timed out: " + args.getFirst());
            if (p.exitValue() == 0) writer.get(5, TimeUnit.SECONDS);
            return new Result(p.exitValue(), out.get(5, TimeUnit.SECONDS), err.get(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new IOException("WSLC command interrupted", e);
        } catch (ExecutionException | TimeoutException e) { throw new IOException("WSLC command I/O failed", e); }
        finally { p.destroyForcibly(); children.remove(p); writer.cancel(true); out.cancel(true); err.cancel(true); }
    }

    private static byte[] boundedRead(InputStream in) throws IOException {
        try (in) {
            byte[] data = in.readNBytes(8 * 1024 * 1024 + 1);
            if (data.length > 8 * 1024 * 1024) throw new IOException("CLI output exceeded 8 MiB");
            return data;
        }
    }

    private Result checked(List<String> args) throws IOException {
        return checked(args, InputStream.nullInputStream());
    }

    private Result checked(List<String> args, InputStream input) throws IOException {
        Result r = invoke(args, timeout, input);
        if (r.exitCode() != 0) throw new IOException("WSLC " + args.getFirst() + " failed (exit " + r.exitCode() + "); inspect CLI manually");
        return r;
    }

    @Override public void pull(String image) throws IOException { checked(List.of("pull", image)); }

    static List<String> runArguments(Spec spec) {
        return containerArguments(spec, List.of("run", "-d"));
    }

    private static List<String> containerArguments(Spec spec, List<String> command) {
        var args = new ArrayList<>(command);
        args.add("--name"); args.add(spec.name());
        spec.env().forEach(e -> { args.add("-e"); args.add(e); });
        spec.labels().forEach((k,v) -> { args.add("--label"); args.add(k + "=" + v); });
        spec.ports().forEach((internal, external) -> {
            args.add("-p"); args.add("127.0.0.1:" + external + ":" + internal);
        });
        if (!spec.entrypoint().isEmpty()) { args.add("--entrypoint"); args.add(spec.entrypoint()); }
        if (!spec.user().isEmpty()) { args.add("--user"); args.add(spec.user()); }
        if (!spec.workdir().isEmpty()) { args.add("--workdir"); args.add(spec.workdir()); }
        args.add(spec.image()); args.addAll(spec.command());
        return args;
    }

    @Override public String start(Spec spec) throws IOException {
        return containerId(checked(runArguments(spec)));
    }

    @Override public String create(Spec spec) throws IOException {
        return containerId(checked(containerArguments(spec, List.of("create"))));
    }

    @Override public void startCreated(String name) throws IOException {
        checked(List.of("start", name));
    }

    @Override public void copyArchive(String name, String path, InputStream archive) throws IOException {
        checked(List.of("cp", "-", name + ":" + path), archive);
    }

    private static String containerId(Result r) throws IOException {
        return new String(r.stdout(), StandardCharsets.UTF_8).lines().map(String::strip)
            .filter(s -> ID.matcher(s).matches()).reduce((a,b) -> b)
            .orElseThrow(() -> new IOException("WSLC did not return a recognizable container ID; inspect the installed CLI version"));
    }

    private Set<String> ids(boolean all) throws IOException {
        var args = new ArrayList<>(List.of("container", "list", "--quiet", "--no-trunc"));
        if (all) args.add("--all");
        return new HashSet<>(new String(checked(args).stdout(), StandardCharsets.UTF_8).lines().map(String::strip).filter(s -> !s.isEmpty()).toList());
    }

    private static boolean containsId(Set<String> ids, String id) {
        return ids.stream().anyMatch(x -> x.equalsIgnoreCase(id) || (x.length() >= 12 && id.length() >= 12 &&
            (x.toLowerCase(Locale.ROOT).startsWith(id.toLowerCase(Locale.ROOT)) || id.toLowerCase(Locale.ROOT).startsWith(x.toLowerCase(Locale.ROOT)))));
    }

    @Override public State state(String nativeId) throws IOException {
        if (containsId(ids(false), nativeId)) return new State(true, true);
        return new State(false, containsId(ids(true), nativeId));
    }
    @Override public void stop(String name) throws IOException { checked(List.of("container", "stop", name)); }
    @Override public void remove(String name) throws IOException { checked(List.of("container", "remove", "-f", name)); }
    @Override public Result exec(String name, List<String> command, String user) throws IOException {
        var args = new ArrayList<>(List.of("exec"));
        if (!user.isEmpty()) { args.add("--user"); args.add(user); }
        args.add(name); args.addAll(command);
        return invoke(args, timeout);
    }

    @Override public void logs(String name, boolean follow, String tail, boolean timestamps,
                               boolean stdout, boolean stderr, OutputStream target) throws IOException {
        var args = new ArrayList<>(List.of("container", "logs"));
        if (follow) args.add("--follow");
        if (!tail.equals("all")) { args.add("--tail"); args.add(tail); }
        if (timestamps) args.add("--timestamps");
        args.add(name);
        Process p = spawn(args);
        p.getOutputStream().close();
        Future<?> a = io.submit(() -> { pump(p.getInputStream(), target, 1, stdout); return null; });
        Future<?> b = io.submit(() -> { pump(p.getErrorStream(), target, 2, stderr); return null; });
        try {
            // Periodic deadline also bounds an idle disconnected streaming client.
            long deadline = System.nanoTime() + (follow ? Duration.ofMinutes(10) : timeout).toNanos();
            while (!(a.isDone() && b.isDone())) {
                if (a.isDone()) a.get(); if (b.isDone()) b.get();
                if (System.nanoTime() >= deadline) throw new IOException("WSLC log stream deadline reached");
                Thread.sleep(100);
            }
            a.get(); b.get();
            if (!p.waitFor(5, TimeUnit.SECONDS) || p.exitValue() != 0) throw new IOException("WSLC logs failed");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
        catch (ExecutionException e) {
            // A wait strategy cancels follow as soon as its predicate matches.
            // Only a failed delivery is expected; CLI and pipe read errors still propagate.
            if (!follow || !(e.getCause() instanceof LogWriteFailure)) throw new IOException("WSLC stream failed", e);
            System.getLogger(WslcCli.class.getName()).log(System.Logger.Level.DEBUG, "Log follower disconnected", e.getCause());
        }
        finally { p.destroyForcibly(); children.remove(p); a.cancel(true); b.cancel(true); }
    }

    private static final class LogWriteFailure extends IOException {
        LogWriteFailure(IOException cause) { super(cause); }
    }

    private static void pump(InputStream in, OutputStream target, int stream, boolean enabled) throws IOException {
        try (in) {
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) != -1) {
                if (!enabled) continue;
                try { DockerFrames.write(target, stream, buf, n); }
                catch (IOException e) { throw new LogWriteFailure(e); }
            }
        }
    }

    @Override public void close() {
        children.forEach(Process::destroyForcibly);
        io.shutdownNow();
    }
}
