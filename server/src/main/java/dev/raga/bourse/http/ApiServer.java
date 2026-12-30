package dev.raga.bourse.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.raga.bourse.Exchange;
import dev.raga.bourse.engine.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** REST + Server-Sent Events on the JDK's built-in HTTP server. No framework. */
public final class ApiServer {
    private static final int MAX_STREAMS = 200;
    private final Exchange ex;
    private final Path webDir;
    private final HttpServer server;
    private final AtomicInteger streams = new AtomicInteger();

    public ApiServer(Exchange ex, Path webDir, int port) throws IOException {
        this.ex = ex;
        this.webDir = webDir.toAbsolutePath().normalize();
        server = HttpServer.create(new InetSocketAddress(port), 128);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/api/", this::api);
        server.createContext("/healthz", h -> send(h, ex.engineAlive() ? 200 : 503, Map.of("ok", ex.engineAlive())));
        server.createContext("/", this::statics);
    }

    public void start() { server.start(); }
    public void stop() { server.stop(0); }
    public int port() { return server.getAddress().getPort(); }

    private void api(HttpExchange h) throws IOException {
        String method = h.getRequestMethod();
        String[] p = h.getRequestURI().getPath().replaceAll("/+$", "").split("/");
        Map<String, String> q = query(h.getRequestURI().getRawQuery());
        // p[0] = "", p[1] = "api", p[2] = resource
        String res = p.length > 2 ? p[2] : "";
        if ("OPTIONS".equals(method)) {
            h.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            h.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, DELETE");
            h.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, X-Trader-Token");
            h.sendResponseHeaders(204, -1);
            h.close();
            return;
        }
        try {
            switch (method + " " + res) {
                case "GET symbols" -> send(h, 200, ex.ledger().query("SELECT * FROM v_market_summary ORDER BY symbol"));
                case "GET book" -> send(h, 200, ex.depth(arg(p, 3), intParam(q, "depth", 12, 1, 50)));
                case "GET trades" -> send(h, 200, ex.ledger().query(
                        "SELECT id, symbol, price, qty, buyer, seller, aggressor, executed_at FROM trades "
                                + "WHERE symbol = ? ORDER BY id DESC LIMIT ?",
                        arg(p, 3), intParam(q, "limit", 40, 1, 500)));
                case "GET candles" -> send(h, 200, ex.ledger().query(
                        "SELECT * FROM (SELECT * FROM v_candles_1m WHERE symbol = ? ORDER BY bucket DESC LIMIT ?) "
                                + "ORDER BY bucket", arg(p, 3), intParam(q, "limit", 90, 1, 1440)));
                case "GET leaderboard" -> send(h, 200, ex.ledger().query(
                        "SELECT * FROM v_leaderboard ORDER BY rank LIMIT ?", intParam(q, "limit", 15, 1, 100)));
                case "GET positions" -> send(h, 200, ex.ledger().query(
                        "SELECT p.*, lp.price AS last, p.cash_flow + p.shares * lp.price AS pnl "
                                + "FROM v_positions p JOIN v_last_price lp USING (symbol) WHERE trader = ?",
                        required(q, "trader")));
                case "GET orders" -> send(h, 200, ex.ledger().query(
                        "SELECT id, symbol, side, type, price, qty, filled, remaining, status, reason, created_at "
                                + "FROM orders WHERE trader = ? ORDER BY id DESC LIMIT ?",
                        required(q, "trader"), intParam(q, "limit", 30, 1, 200)));
                case "GET stats" -> send(h, 200, stats());
                case "GET risk" -> send(h, 200, Map.of(
                        "summary", ex.ledger().query("SELECT * FROM v_risk_summary"),
                        "recent", ex.ledger().query("SELECT trader, symbol, side, type, price, qty, rule, detail, "
                                + "rejected_at FROM risk_rejections ORDER BY id DESC LIMIT 10")));
                case "GET stream" -> stream(h);
                case "POST traders" -> {
                    Map<String, Object> body = body(h);
                    String name = Json.str(body, "name");
                    String token = ex.register(name);
                    if (token == null) send(h, 409, Map.of("error", "that name is taken, pick another"));
                    else send(h, 201, Map.of("trader", name, "token", token));
                }
                case "POST orders" -> {
                    Map<String, Object> b = body(h);
                    if (!ex.authenticate(Json.str(b, "trader"), token(h))) {
                        send(h, 401, Map.of("status", "rejected", "stage", "auth", "error", "sign in again: unknown trader or bad token"));
                        return;
                    }
                    String type = upper(Json.str(b, "type"), "L");
                    long price = b.get("price") == null ? 0 : Math.round(((Number) b.get("price")).doubleValue() * 100);
                    long qty = b.get("qty") == null ? 0 : ((Number) b.get("qty")).longValue();
                    Map<String, Object> r = ex.place(Json.str(b, "trader"), upper(Json.str(b, "symbol"), ""),
                            upper(Json.str(b, "side"), ""), type, price, qty, false);
                    send(h, "rejected".equals(r.get("status")) && "risk".equals(r.get("stage")) ? 422 : 200, r);
                }
                case "DELETE orders" -> {
                    long id = Long.parseLong(arg(p, 3));
                    if (!ex.authenticate(q.get("trader"), token(h))) {
                        send(h, 401, Map.of("ok", false, "error", "sign in again: unknown trader or bad token"));
                        return;
                    }
                    Map<String, Object> r = ex.cancel(id, required(q, "trader"));
                    send(h, Boolean.TRUE.equals(r.get("ok")) ? 200 : 409, r);
                }
                default -> send(h, 404, Map.of("error", "no route: " + method + " " + h.getRequestURI().getPath()));
            }
        } catch (Exchange.EngineUnavailable e) {
            send(h, 503, Map.of("status", "rejected", "stage", "engine", "error", e.getMessage()));
        } catch (IllegalArgumentException | ClassCastException e) {
            send(h, 400, Map.of("error", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            e.printStackTrace();
            send(h, 500, Map.of("error", "internal error"));
        }
    }

    private Map<String, Object> stats() throws Exception {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("engine", ex.engineStats());
        List<Map<String, Object>> lat = ex.ledger().query("SELECT * FROM v_engine_latency");
        s.put("latency", lat.isEmpty() ? Map.of() : lat.get(0));
        s.put("ledger", ex.ledger().query("SELECT (SELECT COUNT(*) FROM orders) AS orders, "
                + "(SELECT COUNT(*) FROM trades) AS trades, (SELECT COUNT(*) FROM traders WHERE kind='human') AS humans, "
                + "(SELECT COUNT(*) FROM risk_rejections) AS risk_rejections").get(0));
        s.put("replayed_on_start", ex.replayedOnStart());
        s.put("uptime_s", ex.uptimeMs() / 1000);
        return s;
    }

    /** Server-Sent Events: trades, orders, cancels and risk rejections as they happen. */
    private void stream(HttpExchange h) throws IOException {
        if (streams.incrementAndGet() > MAX_STREAMS) {
            streams.decrementAndGet();
            send(h, 503, Map.of("error", "too many live streams"));
            return;
        }
        h.getResponseHeaders().set("Content-Type", "text/event-stream");
        h.getResponseHeaders().set("Cache-Control", "no-cache");
        h.getResponseHeaders().set("X-Accel-Buffering", "no");
        h.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        h.sendResponseHeaders(200, 0);
        BlockingQueue<String> queue = new ArrayBlockingQueue<>(1000);
        Consumer<Map<String, Object>> l = ev -> queue.offer(Json.write(ev)); // drop if a client is slow
        ex.subscribe(l);
        try (OutputStream os = h.getResponseBody()) {
            os.write("retry: 2000\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
            while (true) {
                String msg = queue.poll(15, TimeUnit.SECONDS);
                String frame = msg == null ? ": ping\n\n" : "data: " + msg + "\n\n";
                os.write(frame.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (IOException | InterruptedException e) {
            // client went away
        } finally {
            ex.unsubscribe(l);
            streams.decrementAndGet();
        }
    }

    private void statics(HttpExchange h) throws IOException {
        String path = h.getRequestURI().getPath();
        if (path.equals("/")) path = "/index.html";
        Path f = webDir.resolve(path.substring(1)).normalize();
        if (!f.startsWith(webDir) || !Files.isRegularFile(f)) {
            send(h, 404, Map.of("error", "not found"));
            return;
        }
        byte[] bytes = Files.readAllBytes(f);
        h.getResponseHeaders().set("Content-Type", mime(f.toString()));
        h.getResponseHeaders().set("Cache-Control", "no-cache");
        h.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        h.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        h.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = h.getResponseBody()) { os.write(bytes); }
    }

    private static String mime(String name) {
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        if (name.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    // ---------- helpers ----------

    private static void send(HttpExchange h, int code, Object body) throws IOException {
        byte[] bytes = Json.write(body).getBytes(StandardCharsets.UTF_8);
        h.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        h.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        h.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        h.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = h.getResponseBody()) { os.write(bytes); }
    }

    private static String token(HttpExchange h) {
        return h.getRequestHeaders().getFirst("X-Trader-Token");
    }

    private static Map<String, Object> body(HttpExchange h) throws IOException {
        try (InputStream in = h.getRequestBody()) {
            byte[] data = in.readNBytes(16_384);
            return Json.obj(new String(data, StandardCharsets.UTF_8));
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String kv : raw.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0) m.put(URLDecoder.decode(kv.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private static String arg(String[] p, int i) {
        if (p.length <= i) throw new IllegalArgumentException("missing path segment");
        return p[i].toUpperCase();
    }

    private static String required(Map<String, String> q, String k) {
        String v = q.get(k);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("missing ?" + k + "=");
        return v;
    }

    private static int intParam(Map<String, String> q, String k, int def, int min, int max) {
        String v = q.get(k);
        if (v == null) return def;
        int n = Integer.parseInt(v);
        return Math.max(min, Math.min(max, n));
    }

    private static String upper(String s, String def) {
        return s == null ? def : s.toUpperCase();
    }
}
