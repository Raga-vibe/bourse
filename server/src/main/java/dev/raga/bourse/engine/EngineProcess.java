package dev.raga.bourse.engine;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Owns the C++ engine as a child process. One command in, a batch of JSON events
 * out, terminated by {"t":"done"}. Calls are serialised: the engine is single-threaded
 * by design, which is what keeps matching deterministic.
 */
public final class EngineProcess implements AutoCloseable {
    public record Reply(List<Map<String, Object>> events, long engineNs, String raw) {
        public Map<String, Object> first(String type) {
            for (Map<String, Object> e : events) if (type.equals(e.get("t"))) return e;
            return null;
        }
    }

    private final String path;
    private Process proc;
    private BufferedWriter in;
    private BufferedReader out;
    private long restarts = 0;

    public EngineProcess(String path) throws IOException {
        this.path = path;
        start();
    }

    private void start() throws IOException {
        proc = new ProcessBuilder(path).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        in = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
        out = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
    }

    public synchronized Reply send(String command) throws IOException {
        if (command.indexOf('\n') >= 0) throw new IllegalArgumentException("newline in command");
        if (!proc.isAlive()) throw new IOException("engine process is not running");
        in.write(command);
        in.write('\n');
        in.flush();
        List<Map<String, Object>> events = new ArrayList<>();
        StringBuilder raw = new StringBuilder();
        while (true) {
            String line = out.readLine();
            if (line == null) throw new IOException("engine closed its output");
            Map<String, Object> ev = Json.obj(line);
            if ("done".equals(ev.get("t"))) {
                return new Reply(events, Json.num(ev, "ns"), raw.toString());
            }
            if (raw.length() > 0) raw.append('\n');
            raw.append(line);
            events.add(ev);
        }
    }

    public boolean alive() { return proc.isAlive(); }

    /** Hard-kill the engine, as a crash would. Used by the recovery tests. */
    public void kill() throws InterruptedException {
        proc.destroyForcibly().waitFor();
    }
    public long restarts() { return restarts; }

    /** Start a fresh engine; the caller is responsible for replaying open orders. */
    public synchronized void restart() throws IOException {
        close();
        restarts++;
        start();
    }

    @Override
    public synchronized void close() {
        try {
            if (proc.isAlive()) {
                in.write("Q\n");
                in.flush();
                if (!proc.waitFor(2, TimeUnit.SECONDS)) proc.destroyForcibly();
            }
        } catch (IOException | InterruptedException e) {
            proc.destroyForcibly();
        }
    }
}
