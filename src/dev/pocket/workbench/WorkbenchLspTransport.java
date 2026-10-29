package dev.pocket.workbench;

import android.os.Process;
import io.github.rosemoe.sora.lsp.client.connection.StreamConnectionProvider;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A private, editor-owned stdio server; it never shares the agent's server process. */
final class WorkbenchLspTransport implements StreamConnectionProvider {
    private static final String TOOLCHAIN = "/root/.local/share/workbench/tooling/toolchain.mjs";
    // A guest supervisor owns an isolated process group, including tsserver. Removing the
    // lease or losing the Android owner tears down that group before PRoot exits.
    private static final String SUPERVISOR = """
        import json,os,signal,subprocess,sys,time
        lease,owner,toolchain=sys.argv[1:]
        child=None
        def stop():
            if child is None or child.returncode is not None:return
            try:os.killpg(child.pid,signal.SIGTERM)
            except ProcessLookupError:pass
            time.sleep(0.3)
            try:os.killpg(child.pid,signal.SIGKILL)
            except ProcessLookupError:pass
        try:
            config=subprocess.run(['node',toolchain,'lsp-config'],stdout=subprocess.PIPE,check=True,text=True,timeout=15)
            settings=json.loads(config.stdout)
            if not os.path.isfile(lease) or not os.path.isdir('/proc/'+owner):sys.exit(0)
            print('WORKBENCH_LSP_CONFIG '+json.dumps(settings),flush=True)
            child=subprocess.Popen([settings['command'],*settings['args']],start_new_session=True)
            while os.path.isfile(lease) and os.path.isdir('/proc/'+owner):
                # Observe exit without reaping: keep the process-group ID reserved until cleanup.
                if os.waitid(os.P_PID,child.pid,os.WEXITED|os.WNOHANG|os.WNOWAIT) is not None:break
                time.sleep(0.2)
            stop()
            sys.exit(child.wait())
        finally:
            stop()
            if child is not None and child.returncode is None:child.wait()
            try:os.unlink(lease)
            except FileNotFoundError:pass
        """;

    private final AppRuntime runtime;
    private final String root;
    private final File lease;
    private final String guestLease;
    private volatile boolean closed;
    private java.lang.Process process;
    private InputStream input;
    private OutputStream output;
    private Object initializationOptions;
    private final StringBuilder errors = new StringBuilder();

    WorkbenchLspTransport(AppRuntime runtime, String root) {
        this.runtime = runtime;
        this.root = root;
        String name = "editor-" + UUID.randomUUID() + ".lease";
        guestLease = "/root/.local/state/workbench/lsp/" + name;
        lease = new File(runtime.rootfs, guestLease.substring(1));
    }

    @Override public void start() throws IOException {
        if (!runtime.ready()) throw new IOException("Local Linux runtime is not ready");
        File parent = lease.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create LSP lifecycle lease");
        if (!lease.createNewFile()) throw new IOException("Cannot create LSP lifecycle lease");
        synchronized (this) {
            if (closed) { lease.delete(); throw new IOException("Editor session closed"); }
            process = runtime.shell(root, "exec python3 -u -c " + MainActivity.quote(SUPERVISOR)
                + " " + MainActivity.quote(guestLease) + " " + Process.myPid()
                + " " + MainActivity.quote(TOOLCHAIN)).start();
            input = new BufferedInputStream(process.getInputStream());
            output = process.getOutputStream();
        }
        Thread stderr = new Thread(() -> {
            try (Reader reader = new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8)) {
                char[] buffer = new char[1024]; int count;
                while ((count = reader.read(buffer)) != -1) synchronized (errors) {
                    int remaining = 4096 - errors.length();
                    if (remaining > 0) errors.append(buffer, 0, Math.min(count, remaining));
                }
            } catch (IOException ignored) { }
        }, "workbench-lsp-stderr");
        stderr.setDaemon(true); stderr.start();
        try {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            while (true) {
                if (closed) throw new IOException("Editor session closed");
                if (System.nanoTime() > deadline) throw new IOException("Local tooling startup timed out");
                if (input.available() == 0) {
                    if (!process.isAlive()) throw new IOException("Local tooling unavailable" + errorDetail());
                    try { Thread.sleep(20); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt(); throw new IOException("LSP startup interrupted", e);
                    }
                    continue;
                }
                int value = input.read();
                if (value == -1) throw new IOException("Local tooling closed before initialization" + errorDetail());
                if (value == '\n') break;
                if (line.size() >= 65536) throw new IOException("Invalid local tooling configuration");
                line.write(value);
            }
            String message = line.toString(StandardCharsets.UTF_8.name());
            String prefix = "WORKBENCH_LSP_CONFIG ";
            if (!message.startsWith(prefix)) throw new IOException("Unexpected local tooling response");
            JSONObject config = new JSONObject(message.substring(prefix.length()));
            initializationOptions = jsonValue(config.getJSONObject("initializationOptions"));
        } catch (Exception error) {
            close();
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Cannot read local tooling configuration", error);
        }
    }

    private static Object jsonValue(Object value) throws org.json.JSONException {
        if (value == JSONObject.NULL) return null;
        if (value instanceof JSONObject) {
            Map<String,Object> map = new LinkedHashMap<>();
            Iterator<String> keys = ((JSONObject) value).keys();
            while (keys.hasNext()) { String key = keys.next(); map.put(key, jsonValue(((JSONObject) value).get(key))); }
            return map;
        }
        if (value instanceof JSONArray) {
            List<Object> list = new ArrayList<>();
            for (int i=0;i<((JSONArray) value).length();i++) list.add(jsonValue(((JSONArray) value).get(i)));
            return list;
        }
        return value;
    }

    Object initializationOptions() { return initializationOptions; }
    String errorDetail() { synchronized (errors) { return errors.length() == 0 ? "" : ": " + errors.toString().trim(); } }
    @Override public InputStream getInputStream() { return input; }
    @Override public OutputStream getOutputStream() { return output; }

    void requestStop() {
        closed = true;
        lease.delete();
    }

    @Override public void close() {
        java.lang.Process current;
        synchronized (this) {
            closed = true;
            lease.delete();
            current = process;
            try { if (output != null) output.close(); } catch (IOException ignored) { }
        }
        if (current == null) return;
        // Do not kill PRoot first: the supervisor must reap its guest process group.
        try {
            if (!current.waitFor(3, TimeUnit.SECONDS)) {
                current.destroy();
                if (!current.waitFor(1, TimeUnit.SECONDS)) current.destroyForcibly();
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); current.destroyForcibly(); }
        try { if (input != null) input.close(); } catch (IOException ignored) { }
        try { current.getErrorStream().close(); } catch (IOException ignored) { }
    }
}
