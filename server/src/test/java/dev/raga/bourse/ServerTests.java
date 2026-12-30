package dev.raga.bourse;

import dev.raga.bourse.db.Ledger;
import dev.raga.bourse.engine.EngineProcess;
import dev.raga.bourse.engine.Json;
import dev.raga.bourse.risk.RiskChecker;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Java tests without a framework: every public static void test* method runs,
 * against the real C++ engine binary and a throwaway SQLite file.
 */
public final class ServerTests {
    static String ENGINE = System.getProperty("engine", "../engine/build/bourse-engine");
    static Path SQL = Path.of(System.getProperty("sql", "../sql"));
    static int checks = 0;

    static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError(what);
    }

    static Path tempDb() throws IOException {
        Path p = Files.createTempFile("bourse-test", ".db");
        Files.delete(p);
        return p;
    }

    static Exchange open(Path db) throws Exception {
        return new Exchange(new Ledger(db.toString(), SQL), new EngineProcess(ENGINE));
    }

    // ---------- unit ----------

    public static void testJsonRoundTrip() {
        Map<String, Object> m = Json.obj("{\"a\":1,\"b\":[true,null,\"x\\\"y\"],\"c\":{\"d\":-2.5}}");
        check(((Number) m.get("a")).longValue() == 1, "int");
        check(((List<?>) m.get("b")).get(2).equals("x\"y"), "escaped string");
        check(Json.write(m).equals("{\"a\":1,\"b\":[true,null,\"x\\\"y\"],\"c\":{\"d\":-2.5}}"), "write");
        check(Json.write(Map.of("h", "<script>")).contains("\\u003cscript"), "html escaped");
        boolean threw = false;
        try { Json.parse("{\"a\":1} trailing"); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "trailing data rejected");
    }

    public static void testStatementSplitterKeepsTriggers() throws Exception {
        Method m = Ledger.class.getDeclaredMethod("splitStatements", String.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> stmts = (List<String>) m.invoke(null, Files.readString(SQL.resolve("schema.sql")));
        long triggers = stmts.stream().filter(s -> s.startsWith("CREATE TRIGGER")).count();
        check(triggers == 2, "two trigger statements");
        check(stmts.stream().filter(s -> s.startsWith("CREATE TRIGGER")).findFirst().get().endsWith("END;"),
                "trigger kept whole");
    }

    public static void testRiskRules() {
        RiskChecker r = new RiskChecker();
        Map<String, Ledger.Symbol> syms = Map.of("ZEPH", new Ledger.Symbol("ZEPH", "Zephyr", 2500, 20));
        var ok = r.check(new RiskChecker.Request("qeeb", "ZEPH", "B", "L", 2500, 10), syms, 2500, 0, true, false);
        check(ok.ok(), "plain order passes");
        check(rule(r, syms, "qeeb", "XXXX", "B", "L", 2500, 10, true).equals("unknown_symbol"), "symbol");
        check(rule(r, syms, "qeeb", "ZEPH", "B", "L", 3100, 10, true).equals("price_band"), "band high");
        check(rule(r, syms, "qeeb", "ZEPH", "B", "L", 1900, 10, true).equals("price_band"), "band low");
        check(rule(r, syms, "qeeb", "ZEPH", "B", "L", 2500, 0, true).equals("qty_min"), "qty min");
        check(rule(r, syms, "qeeb", "ZEPH", "B", "L", 2500, 10_001, true).equals("qty_max"), "qty max");
        check(rule(r, syms, "ghost", "ZEPH", "B", "L", 2500, 1, false).equals("unknown_trader"), "unknown trader");
        check(rule(r, syms, "qeeb", "ZEPH", "X", "L", 2500, 1, true).equals("bad_side"), "side");
        check(RiskChecker.validTraderName("qeeb_01") && !RiskChecker.validTraderName("Robert'); DROP"), "names");
    }

    public static void testRateLimit() {
        RiskChecker r = new RiskChecker();
        Map<String, Ledger.Symbol> syms = Map.of("ZEPH", new Ledger.Symbol("ZEPH", "Zephyr", 2500, 20));
        String last = null;
        for (int i = 0; i < RiskChecker.HUMAN_ORDERS_PER_10S + 1; i++) {
            last = rule(r, syms, "spammer", "ZEPH", "B", "L", 2500, 1, true);
        }
        check("rate_limit".equals(last), "21st order in 10s is rate limited");
    }

    static String rule(RiskChecker r, Map<String, Ledger.Symbol> syms, String t, String s, String side, String type,
                       long px, long q, boolean known) {
        var v = r.check(new RiskChecker.Request(t, s, side, type, px, q), syms, 2500, 0, known, false);
        return v.ok() ? "ok" : v.rule();
    }

    // ---------- integration: Java + C++ + SQL ----------

    public static void testCrossingOrdersLandInLedger() throws Exception {
        Path db = tempDb();
        try (Exchange ex = open(db)) {
            ex.register("ada");
            ex.register("bayo");
            Map<String, Object> sell = ex.place("ada", "ZEPH", "S", "L", 2510, 100, false);
            check("resting".equals(sell.get("status")), "sell rests");
            Map<String, Object> buy = ex.place("bayo", "ZEPH", "B", "L", 2520, 60, false);
            check("filled".equals(buy.get("status")), "buy fills");
            List<?> trades = (List<?>) buy.get("trades");
            check(trades.size() == 1, "one trade");
            Ledger l = ex.ledger();
            check(l.scalar("SELECT price FROM trades") == 2510, "trade at resting price");
            check(l.scalar("SELECT filled FROM orders WHERE id = ?", sell.get("id")) == 60, "passive filled via trigger");
            check(l.query("SELECT status FROM orders WHERE id = ?", sell.get("id")).get(0).get("status")
                    .equals("partial"), "passive marked partial");
            check(l.scalar("SELECT shares FROM v_positions WHERE trader='bayo'") == 60, "position");
            check(l.scalar("SELECT pnl FROM v_leaderboard WHERE trader='bayo'") == 0, "flat pnl at last price");
            check(l.scalar("SELECT COUNT(*) FROM v_candles_1m WHERE symbol='ZEPH'") == 1, "one candle");
            check(l.scalar("SELECT COUNT(*) FROM engine_log") == 2, "engine log kept");
            var depth = ex.depth("ZEPH", 5);
            check(((List<?>) depth.get("asks")).size() == 1, "40 left on the ask");
        } finally {
            Files.deleteIfExists(db);
        }
    }

    public static void testRiskRejectionNeverReachesEngine() throws Exception {
        Path db = tempDb();
        try (Exchange ex = open(db)) {
            ex.register("ada");
            Map<String, Object> r = ex.place("ada", "ZEPH", "B", "L", 9999, 10, false);
            check("risk".equals(r.get("stage")) && "price_band".equals(r.get("rule")), "band rejection");
            check(ex.ledger().scalar("SELECT COUNT(*) FROM orders") == 0, "no order row");
            check(ex.ledger().scalar("SELECT COUNT(*) FROM engine_log") == 0, "engine never called");
            check(ex.ledger().scalar("SELECT hits FROM v_risk_summary WHERE rule='price_band'") == 1, "logged");
        } finally {
            Files.deleteIfExists(db);
        }
    }

    public static void testSelfTradeAndCancelOwnership() throws Exception {
        Path db = tempDb();
        try (Exchange ex = open(db)) {
            ex.register("ada");
            ex.register("eve");
            Map<String, Object> s = ex.place("ada", "ZEPH", "S", "L", 2500, 10, false);
            Map<String, Object> b = ex.place("ada", "ZEPH", "B", "L", 2500, 10, false);
            check("cancelled".equals(b.get("status")) && "self-trade prevented".equals(b.get("reason")), "STP");
            check(ex.ledger().scalar("SELECT COUNT(*) FROM trades") == 0, "no self trade");
            long id = (Long) s.get("id");
            check(!(Boolean) ex.cancel(id, "eve").get("ok"), "eve cannot cancel ada's order");
            check((Boolean) ex.cancel(id, "ada").get("ok"), "ada can");
            check(!(Boolean) ex.cancel(id, "ada").get("ok"), "second cancel is a no-op");
        } finally {
            Files.deleteIfExists(db);
        }
    }

    public static void testFillOrKillLeavesBookUntouched() throws Exception {
        Path db = tempDb();
        try (Exchange ex = open(db)) {
            ex.register("ada");
            ex.register("bayo");
            ex.place("ada", "KOI", "S", "L", 4200, 50, false);
            Map<String, Object> r = ex.place("bayo", "KOI", "B", "F", 4200, 80, false);
            check("cancelled".equals(r.get("status")), "FOK killed");
            check(ex.ledger().scalar("SELECT COUNT(*) FROM trades") == 0, "nothing traded");
            check(ex.ledger().scalar("SELECT remaining FROM orders WHERE trader='ada'") == 50, "resting intact");
        } finally {
            Files.deleteIfExists(db);
        }
    }

    public static void testRecoveryReplaysOpenOrders() throws Exception {
        Path db = tempDb();
        try {
            long restingId;
            try (Exchange ex = open(db)) {
                ex.register("ada");
                ex.register("bayo");
                restingId = (Long) ex.place("ada", "NOVA", "S", "L", 11900, 30, false).get("id");
                ex.place("bayo", "NOVA", "B", "L", 11800, 20, false);
            }   // engine process dies here; its memory is gone
            try (Exchange ex = open(db)) {
                check(ex.replayedOnStart() == 2, "both open orders replayed");
                Map<String, Object> hit = ex.place("bayo", "NOVA", "B", "L", 11900, 30, false);
                check("filled".equals(hit.get("status")), "replayed ask is matchable");
                check(ex.ledger().query("SELECT status FROM orders WHERE id = ?", restingId).get(0).get("status")
                        .equals("filled"), "replayed order filled in SQL");
                long next = (Long) hit.get("id");
                check(next == 3, "order ids continue after restart");
            }
        } finally {
            Files.deleteIfExists(db);
        }
    }

    public static void testFinishedPartialsNeverCountAsOpen() throws Exception {
        Path db = tempDb();
        try (Exchange ex = open(db)) {
            ex.register("ada");
            ex.register("bayo");
            ex.place("ada", "ZEPH", "S", "L", 2500, 10, false);
            Map<String, Object> ioc = ex.place("bayo", "ZEPH", "B", "I", 2500, 30, false);
            check("partial".equals(ioc.get("status")), "engine reports a partial IOC fill");
            check(ex.ledger().query("SELECT status FROM orders WHERE id = ?", ioc.get("id")).get(0).get("status")
                    .equals("cancelled"), "stored as done, with its fill kept");
            check(ex.ledger().scalar("SELECT filled FROM orders WHERE id = ?", ioc.get("id")) == 10, "fill kept");
            check(ex.ledger().openOrderCount("bayo") == 0, "does not eat into the open-order cap");
            for (int i = 0; i < 60; i++) {
                ex.place("ada", "ZEPH", "S", "L", 2600, 1, true);
                ex.place("bayo", "ZEPH", "B", "I", 2600, 2, true);   // partial every time
            }
            check(ex.ledger().openOrderCount("bayo") == 0, "60 partial IOCs later, still nothing open");
        } finally {
            Files.deleteIfExists(db);
        }
    }

    public static void testTokensAreHashedAndChecked() throws Exception {
        Path db = tempDb();
        try (Exchange ex = open(db)) {
            String tok = ex.register("ada");
            check(tok != null && tok.length() >= 30, "token issued");
            check(ex.register("ada") == null, "name cannot be claimed twice");
            check(ex.authenticate("ada", tok), "right token");
            check(!ex.authenticate("ada", tok + "x"), "wrong token");
            check(!ex.authenticate("mm_alpha", tok), "bots have no token");
            check(!ex.ledger().tokenHash("ada").contains(tok), "only the hash is stored");
        } finally {
            Files.deleteIfExists(db);
        }
    }

    public static void testEngineCrashIsRecovered() throws Exception {
        Path db = tempDb();
        EngineProcess engine = new EngineProcess(ENGINE);
        try (Exchange ex = new Exchange(new Ledger(db.toString(), SQL), engine)) {
            ex.register("ada");
            ex.register("bayo");
            ex.place("ada", "KOI", "S", "L", 4210, 40, false);
            engine.kill();
            boolean refused = false;
            try {
                ex.place("bayo", "KOI", "B", "L", 4210, 10, false);
            } catch (Exchange.EngineUnavailable e) {
                refused = true;
            }
            check(refused, "order during a crash is refused, not guessed");
            check(engine.alive() && engine.restarts() == 1, "engine restarted");
            check(ex.ledger().scalar("SELECT COUNT(*) FROM orders WHERE status='pending'") == 0, "nothing left pending");
            Map<String, Object> retry = ex.place("bayo", "KOI", "B", "L", 4210, 10, false);
            check("filled".equals(retry.get("status")), "book was rebuilt from SQL and still matches");
        } finally {
            Files.deleteIfExists(db);
        }
    }

    public static void testAggregatesMatchRawTrades() throws Exception {
        Path db = tempDb();
        try (Exchange ex = open(db)) {
            ex.register("ada");
            ex.register("bayo");
            ex.register("cee");
            java.util.Random r = new java.util.Random(7);
            String[] who = {"ada", "bayo", "cee"};
            for (int i = 0; i < 400; i++) {
                ex.place(who[r.nextInt(3)], "ZEPH", r.nextBoolean() ? "B" : "S", "L", 2480 + r.nextInt(40),
                        1 + r.nextInt(30), true);
            }
            Ledger l = ex.ledger();
            check(l.scalar("SELECT COUNT(*) FROM trades") > 50, "plenty of trades");
            long mismatches = l.scalar("""
                    WITH raw AS (
                      SELECT trader, symbol, SUM(sh) sh, SUM(c) c FROM (
                        SELECT buyer trader, symbol, qty sh, -price*qty c FROM trades
                        UNION ALL SELECT seller, symbol, -qty, price*qty FROM trades) GROUP BY 1, 2)
                    SELECT COUNT(*) FROM raw JOIN positions p USING (trader, symbol)
                     WHERE raw.sh <> p.shares OR raw.c <> p.cash_flow""");
            check(mismatches == 0, "trigger-maintained positions equal a full recompute");
            check(l.scalar("SELECT SUM(shares) FROM positions") == 0, "shares net to zero across traders");
            check(l.scalar("SELECT SUM(volume) FROM candles_1m") == l.scalar("SELECT SUM(qty) FROM trades"),
                    "candle volume equals traded volume");
            long pnlBefore = l.scalar("SELECT pnl FROM v_leaderboard WHERE trader='ada'");
            l.update("UPDATE trades SET executed_at = '2000-01-01T00:00:00.000Z'");
            l.pruneHistory(6, 30);
            check(l.scalar("SELECT COUNT(*) FROM trades") == 0, "old trades pruned");
            check(l.scalar("SELECT pnl FROM v_leaderboard WHERE trader='ada'") == pnlBefore, "PnL unchanged by pruning");
        } finally {
            Files.deleteIfExists(db);
        }
    }

    public static void testHttpApi() throws Exception {
        Path db = tempDb();
        try (Exchange ex = open(db)) {
            var api = new dev.raga.bourse.http.ApiServer(ex, Path.of("web"), 0);
            api.start();
            try {
                HttpClient c = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + api.port();
                var reg = c.send(post(base + "/api/traders", "{\"name\":\"qeeb\"}"), HttpResponse.BodyHandlers.ofString());
                check(reg.statusCode() == 201, "register 201");
                String tok = Json.str(Json.obj(reg.body()), "token");
                var dup = c.send(post(base + "/api/traders", "{\"name\":\"qeeb\"}"), HttpResponse.BodyHandlers.ofString());
                check(dup.statusCode() == 409, "name taken 409");
                var noTok = c.send(post(base + "/api/orders",
                        "{\"trader\":\"qeeb\",\"symbol\":\"ZEPH\",\"side\":\"B\",\"type\":\"L\",\"price\":25,\"qty\":5}"),
                        HttpResponse.BodyHandlers.ofString());
                check(noTok.statusCode() == 401, "order without token 401");
                var asBot = c.send(postTok(base + "/api/orders",
                        "{\"trader\":\"mm_alpha\",\"symbol\":\"ZEPH\",\"side\":\"B\",\"type\":\"L\",\"price\":25,\"qty\":5}", tok),
                        HttpResponse.BodyHandlers.ofString());
                check(asBot.statusCode() == 401, "cannot trade as a bot with someone else's token");
                var bad = c.send(postTok(base + "/api/orders",
                        "{\"trader\":\"qeeb\",\"symbol\":\"ZEPH\",\"side\":\"B\",\"type\":\"L\",\"price\":99,\"qty\":5}", tok),
                        HttpResponse.BodyHandlers.ofString());
                check(bad.statusCode() == 422 && bad.body().contains("price_band"), "risk 422");
                var good = c.send(postTok(base + "/api/orders",
                        "{\"trader\":\"qeeb\",\"symbol\":\"ZEPH\",\"side\":\"B\",\"type\":\"L\",\"price\":25.00,\"qty\":5}", tok),
                        HttpResponse.BodyHandlers.ofString());
                check(good.statusCode() == 200 && good.body().contains("\"resting\""), "order rests");
                var book = c.send(HttpRequest.newBuilder(URI.create(base + "/api/book/ZEPH")).build(),
                        HttpResponse.BodyHandlers.ofString());
                check(book.body().contains("[2500,5,1]"), "book shows bid");
                long gid = Json.num(Json.obj(good.body()), "id");
                var stealCancel = c.send(HttpRequest.newBuilder(URI.create(base + "/api/orders/" + gid + "?trader=qeeb"))
                        .header("X-Trader-Token", "wrong").DELETE().build(), HttpResponse.BodyHandlers.ofString());
                check(stealCancel.statusCode() == 401, "cancel with wrong token 401");
                var cancel = c.send(HttpRequest.newBuilder(URI.create(base + "/api/orders/" + gid + "?trader=qeeb"))
                        .header("X-Trader-Token", tok).DELETE().build(), HttpResponse.BodyHandlers.ofString());
                check(cancel.statusCode() == 200, "cancel with token 200");
                var malformed = c.send(post(base + "/api/orders", "{oops"), HttpResponse.BodyHandlers.ofString());
                check(malformed.statusCode() == 400, "malformed json 400");
                var missing = c.send(HttpRequest.newBuilder(URI.create(base + "/api/nope")).build(),
                        HttpResponse.BodyHandlers.ofString());
                check(missing.statusCode() == 404, "404");
                var traversal = c.send(HttpRequest.newBuilder(URI.create(base + "/../sql/schema.sql")).build(),
                        HttpResponse.BodyHandlers.ofString());
                check(traversal.statusCode() == 404, "no path traversal");
            } finally {
                api.stop();
            }
        } finally {
            Files.deleteIfExists(db);
        }
    }

    static HttpRequest postTok(String url, String body, String token) {
        return HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .header("X-Trader-Token", token).POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    static HttpRequest post(String url, String body) {
        return HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    public static void main(String[] args) throws Exception {
        int passed = 0, failed = 0;
        for (Method m : ServerTests.class.getDeclaredMethods()) {
            if (!m.getName().startsWith("test")) continue;
            try {
                m.invoke(null);
                passed++;
                System.out.println("  ok   " + m.getName());
            } catch (java.lang.reflect.InvocationTargetException e) {
                failed++;
                System.out.println("  FAIL " + m.getName() + ": " + e.getCause());
            }
        }
        System.out.printf("java tests: %d passed, %d failed, %d checks%n", passed, failed, checks);
        System.exit(failed == 0 ? 0 : 1);
    }
}
