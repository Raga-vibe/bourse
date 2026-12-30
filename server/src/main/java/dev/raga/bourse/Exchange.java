package dev.raga.bourse;

import dev.raga.bourse.db.Ledger;
import dev.raga.bourse.engine.EngineProcess;
import dev.raga.bourse.engine.Json;
import dev.raga.bourse.risk.RiskChecker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The exchange: risk check, then the C++ engine, then the SQL ledger, then the
 * live feed. One lock covers the whole path so the ledger always matches the book.
 */
public final class Exchange implements AutoCloseable {
    private final Ledger ledger;
    private final EngineProcess engine;
    private final RiskChecker risk = new RiskChecker();
    private final Map<String, Ledger.Symbol> symbols;
    private final AtomicLong nextId;
    private final List<Consumer<Map<String, Object>>> listeners = new CopyOnWriteArrayList<>();
    private final Object lock = new Object();
    private final long startedAt = System.currentTimeMillis();
    private int replayed;

    public Exchange(Ledger ledger, EngineProcess engine) throws SQLException, IOException {
        this.ledger = ledger;
        this.engine = engine;
        this.symbols = ledger.symbols();
        this.nextId = new AtomicLong(ledger.maxOrderId());
        ledger.rejectPending("server restarted before the engine answered");
        this.replayed = replay();
    }

    /**
     * Crash recovery: the SQL ledger is the source of truth. Every order still open
     * in SQL is re-sent to a fresh engine in its original arrival order.
     */
    private int replay() throws SQLException, IOException {
        int n = 0;
        for (Ledger.OpenOrder o : ledger.openOrders()) {
            String cmd = String.format("N %d %s %s L %d %d %s", o.id(), o.symbol(), o.side(), o.price(),
                    o.remaining(), o.trader());
            EngineProcess.Reply reply = engine.send(cmd);
            Map<String, Object> ack = reply.first("ack");
            if (ack == null || !"resting".equals(ack.get("status"))) {
                // Open orders never cross each other, so anything else means the ledger
                // and engine disagree. Fail safe: cancel it in SQL rather than guess.
                ledger.markCancelled(o.id(), "recovery: could not restore");
                if (ack != null && !"rejected".equals(ack.get("status"))) engine.send("C " + o.id());
            } else {
                n++;
            }
        }
        return n;
    }

    public int replayedOnStart() { return replayed; }
    public Map<String, Ledger.Symbol> symbols() { return symbols; }
    public Ledger ledger() { return ledger; }
    public long uptimeMs() { return System.currentTimeMillis() - startedAt; }

    public void subscribe(Consumer<Map<String, Object>> l) { listeners.add(l); }
    public void unsubscribe(Consumer<Map<String, Object>> l) { listeners.remove(l); }

    private void publish(Map<String, Object> ev) {
        for (Consumer<Map<String, Object>> l : listeners) {
            try { l.accept(ev); } catch (RuntimeException e) { listeners.remove(l); }
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Claim a trader name. Returns the secret token (shown once), or null when the
     * name is already taken. Only the token's SHA-256 is stored.
     */
    public String register(String trader) throws SQLException {
        if (!RiskChecker.validTraderName(trader)) throw new IllegalArgumentException(
                "name must be 2-24 characters: lowercase letters, digits or _");
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        return ledger.registerTrader(trader, sha256(token)) ? token : null;
    }

    /** Constant-time token check. Bots have no token and can never be driven over HTTP. */
    public boolean authenticate(String trader, String token) throws SQLException {
        if (trader == null || token == null || token.isEmpty()) return false;
        String stored = ledger.tokenHash(trader);
        if (stored == null) return false;
        return MessageDigest.isEqual(stored.getBytes(StandardCharsets.US_ASCII),
                sha256(token).getBytes(StandardCharsets.US_ASCII));
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Send to the engine. If the process has died, restart it, reject whatever was
     * in flight, and rebuild the book from SQL before reporting the failure.
     */
    private EngineProcess.Reply send(String cmd) throws IOException, SQLException {
        try {
            return engine.send(cmd);
        } catch (IOException e) {
            recover();
            throw new EngineUnavailable("engine restarted; the order was not accepted, please resend");
        }
    }

    public static final class EngineUnavailable extends IOException {
        private static final long serialVersionUID = 1L;
        EngineUnavailable(String m) { super(m); }
    }

    private void recover() throws IOException, SQLException {
        System.err.println("[bourse] engine down, restarting and replaying open orders from SQL");
        engine.restart();
        ledger.rejectPending("engine restarted before it answered");
        replayed = replay();
    }

    public boolean engineAlive() { return engine.alive(); }
    public long engineRestarts() { return engine.restarts(); }

    /** Place an order. Returns a JSON-ready result; never throws for a business rejection. */
    public Map<String, Object> place(String trader, String symbol, String side, String type, long price, long qty,
                                     boolean isBot) throws SQLException, IOException {
        synchronized (lock) {
            RiskChecker.Request req = new RiskChecker.Request(trader, symbol, side, type, price, qty);
            boolean known = trader != null && ledger.traderExists(trader);
            long last = symbols.containsKey(symbol) ? ledger.lastPrice(symbol) : 0;
            long open = known ? ledger.openOrderCount(trader) : 0;
            RiskChecker.Verdict v = risk.check(req, symbols, last, open, known, isBot);
            Map<String, Object> res = new LinkedHashMap<>();
            if (!v.ok()) {
                ledger.riskReject(String.valueOf(trader), String.valueOf(symbol), String.valueOf(side),
                        String.valueOf(type), price, qty, v.rule(), v.detail());
                res.put("status", "rejected");
                res.put("stage", "risk");
                res.put("rule", v.rule());
                res.put("reason", v.detail());
                Map<String, Object> ev = new LinkedHashMap<>(res);
                ev.put("t", "risk");
                ev.put("trader", trader);
                ev.put("symbol", symbol);
                publish(ev);
                return res;
            }

            long id = nextId.incrementAndGet();
            long px = "M".equals(type) ? 0 : price;
            String cmd = String.format("N %d %s %s %s %d %d %s", id, symbol, side, type, px, qty, trader);
            ledger.insertPending(id, trader, symbol, side, type, px, qty);
            EngineProcess.Reply reply = send(cmd);

            List<Map<String, Object>> trades = new ArrayList<>();
            Map<String, Object> ack = reply.first("ack");
            ledger.tx(() -> {
                for (Map<String, Object> e : reply.events()) {
                    if (!"trade".equals(e.get("t"))) continue;
                    long tid = ledger.insertTrade(symbol, Json.num(e, "px"), Json.num(e, "qty"),
                            Json.num(e, "buy"), Json.num(e, "sell"), Json.str(e, "buyer"), Json.str(e, "seller"),
                            Json.str(e, "aggr"));
                    Map<String, Object> t = new LinkedHashMap<>(e);
                    t.put("id", tid);
                    trades.add(t);
                }
                if (ack != null) {
                    // "partial" with nothing resting (IOC remainder, market sweep, STP stop) is a
                    // finished order: store it as cancelled so it never counts as open.
                    String st = Json.str(ack, "status");
                    long rem = Json.num(ack, "remaining");
                    if ("partial".equals(st) && rem == 0) st = "cancelled";
                    ledger.applyAck(id, st, rem, Json.str(ack, "reason"), reply.engineNs());
                } else {
                    ledger.applyAck(id, "rejected", 0, "engine returned no ack", reply.engineNs());
                }
                ledger.logEngine(cmd, reply.raw(), reply.engineNs());
                return null;
            });

            res.put("id", id);
            res.put("status", ack == null ? "rejected" : ack.get("status"));
            res.put("stage", "engine");
            res.put("filled", ack == null ? 0 : ack.get("filled"));
            res.put("remaining", ack == null ? 0 : ack.get("remaining"));
            if (ack != null && ack.get("reason") != null) res.put("reason", ack.get("reason"));
            res.put("trades", trades);
            res.put("engine_ns", reply.engineNs());

            for (Map<String, Object> t : trades) {
                Map<String, Object> ev = new LinkedHashMap<>(t);
                ev.put("t", "trade");
                publish(ev);
            }
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("t", "order");
            ev.put("id", id);
            ev.put("trader", trader);
            ev.put("symbol", symbol);
            ev.put("side", side);
            ev.put("type", type);
            ev.put("status", res.get("status"));
            publish(ev);
            return res;
        }
    }

    public Map<String, Object> cancel(long id, String trader) throws SQLException, IOException {
        synchronized (lock) {
            Map<String, Object> res = new LinkedHashMap<>();
            String owner = ledger.orderOwner(id);
            if (owner == null) {
                res.put("ok", false);
                res.put("reason", "no such order");
                return res;
            }
            if (!owner.equals(trader)) {
                res.put("ok", false);
                res.put("reason", "not your order");
                return res;
            }
            String cmd = "C " + id;
            EngineProcess.Reply reply = send(cmd);
            Map<String, Object> c = reply.first("cancel");
            boolean ok = c != null && Boolean.TRUE.equals(c.get("ok"));
            ledger.tx(() -> {
                if (ok) ledger.markCancelled(id, "cancelled by trader");
                // The engine is the truth for what rests on the book. If SQL still shows the
                // order open but the engine has no record of it, close it in SQL.
                else ledger.update("UPDATE orders SET status = 'cancelled', reason = 'reconciled with engine' "
                        + "WHERE id = ? AND status IN ('resting','partial') AND remaining > 0", id);
                ledger.logEngine(cmd, reply.raw(), reply.engineNs());
                return null;
            });
            res.put("ok", ok);
            if (!ok) res.put("reason", "order already filled or cancelled");
            if (ok) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("t", "cancel");
                ev.put("id", id);
                ev.put("trader", trader);
                publish(ev);
            }
            return res;
        }
    }

    public Map<String, Object> depth(String symbol, int levels) throws IOException, SQLException {
        if (!symbols.containsKey(symbol)) throw new IllegalArgumentException("unknown symbol");
        EngineProcess.Reply reply;
        synchronized (lock) {
            reply = send("D " + symbol + " " + levels);
        }
        Map<String, Object> d = reply.first("depth");
        d.remove("t");
        d.put("engine_ns", reply.engineNs());
        return d;
    }

    public Map<String, Object> engineStats() throws IOException, SQLException {
        EngineProcess.Reply reply;
        synchronized (lock) {
            reply = send("T");
        }
        Map<String, Object> s = reply.first("stats");
        s.remove("t");
        s.put("alive", engine.alive());
        s.put("restarts", engine.restarts());
        return s;
    }

    @Override
    public void close() {
        engine.close();
    }
}
