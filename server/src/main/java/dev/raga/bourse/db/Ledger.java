package dev.raga.bourse.db;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The SQL ledger. Java writes facts (orders, trades, engine log); the analytics
 * (positions, PnL, candles, latency percentiles) are SQL views in sql/views.sql.
 */
public final class Ledger implements AutoCloseable {
    public record Symbol(String symbol, String name, long refPrice, int bandPct) {}
    public record OpenOrder(long id, String trader, String symbol, String side, long price, long remaining) {}

    private final Connection conn;

    public Ledger(String dbPath, Path sqlDir) throws SQLException, IOException {
        conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA foreign_keys=ON");
        }
        migrate();
        for (String file : List.of("schema.sql", "views.sql", "seed.sql", "maintenance.sql")) {
            runScript(Files.readString(sqlDir.resolve(file)));
        }
    }

    /** Columns added after the first release; ALTER is a no-op on fresh databases. */
    private void migrate() throws SQLException {
        try (Statement st = conn.createStatement()) {
            boolean hasTraders = false;
            try (ResultSet rs = st.executeQuery("SELECT 1 FROM sqlite_master WHERE name='traders'")) {
                hasTraders = rs.next();
            }
            if (!hasTraders) return;
            try (ResultSet rs = st.executeQuery("SELECT 1 FROM pragma_table_info('traders') WHERE name='token_hash'")) {
                if (rs.next()) return;
            }
            st.execute("ALTER TABLE traders ADD COLUMN token_hash TEXT");
        }
    }

    /** Split a script into statements, keeping CREATE TRIGGER ... END; blocks whole. */
    static List<String> splitStatements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inTrigger = false;
        for (String line : script.split("\n")) {
            String t = line.trim();
            if (cur.length() == 0 && (t.isEmpty() || t.startsWith("--"))) continue;
            int dash = line.indexOf("--");
            String code = dash >= 0 && !inQuote(line, dash) ? line.substring(0, dash) : line;
            cur.append(code).append('\n');
            String ct = code.trim().toUpperCase();
            if (ct.startsWith("CREATE TRIGGER")) inTrigger = true;
            boolean ends = inTrigger ? ct.equals("END;") : ct.endsWith(";");
            if (ends) {
                out.add(cur.toString().trim());
                cur.setLength(0);
                inTrigger = false;
            }
        }
        if (cur.toString().trim().length() > 0) out.add(cur.toString().trim());
        return out;
    }

    private static boolean inQuote(String line, int pos) {
        int quotes = 0;
        for (int k = 0; k < pos; k++) if (line.charAt(k) == '\'') quotes++;
        return quotes % 2 == 1;
    }

    public synchronized void runScript(String script) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String sql : splitStatements(script)) st.execute(sql);
        }
    }

    // ---------- transactions ----------

    public interface Work<T> { T run() throws SQLException; }

    public synchronized <T> T tx(Work<T> work) throws SQLException {
        boolean auto = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            T v = work.run();
            conn.commit();
            return v;
        } catch (SQLException | RuntimeException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(auto);
        }
    }

    // ---------- generic reads ----------

    public synchronized List<Map<String, Object>> query(String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = prepare(sql, args); ResultSet rs = ps.executeQuery()) {
            ResultSetMetaData md = rs.getMetaData();
            List<Map<String, Object>> rows = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int c = 1; c <= md.getColumnCount(); c++) row.put(md.getColumnLabel(c), rs.getObject(c));
                rows.add(row);
            }
            return rows;
        }
    }

    public synchronized long scalar(String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = prepare(sql, args); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    public synchronized int update(String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = prepare(sql, args)) {
            return ps.executeUpdate();
        }
    }

    private PreparedStatement prepare(String sql, Object... args) throws SQLException {
        PreparedStatement ps = conn.prepareStatement(sql);
        for (int k = 0; k < args.length; k++) ps.setObject(k + 1, args[k]);
        return ps;
    }

    // ---------- domain ----------

    public Map<String, Symbol> symbols() throws SQLException {
        Map<String, Symbol> m = new LinkedHashMap<>();
        for (Map<String, Object> r : query("SELECT symbol, name, ref_price, band_pct FROM symbols ORDER BY symbol")) {
            String s = (String) r.get("symbol");
            m.put(s, new Symbol(s, (String) r.get("name"), ((Number) r.get("ref_price")).longValue(),
                    ((Number) r.get("band_pct")).intValue()));
        }
        return m;
    }

    public long lastPrice(String symbol) throws SQLException {
        return scalar("SELECT price FROM v_last_price WHERE symbol = ?", symbol);
    }

    public boolean traderExists(String trader) throws SQLException {
        return scalar("SELECT COUNT(*) FROM traders WHERE trader = ?", trader) > 0;
    }

    /** Creates a human trader with a token hash. False when the name is taken. */
    public boolean registerTrader(String trader, String tokenHash) throws SQLException {
        return update("INSERT OR IGNORE INTO traders (trader, kind, token_hash) VALUES (?, 'human', ?)",
                trader, tokenHash) == 1;
    }

    public String tokenHash(String trader) throws SQLException {
        List<Map<String, Object>> r = query("SELECT token_hash FROM traders WHERE trader = ?", trader);
        return r.isEmpty() ? null : (String) r.get(0).get("token_hash");
    }

    public long maxOrderId() throws SQLException {
        return scalar("SELECT COALESCE(MAX(id), 0) FROM orders");
    }

    public long openOrderCount(String trader) throws SQLException {
        return scalar("SELECT COUNT(*) FROM orders WHERE trader = ? AND status IN ('resting','partial') AND remaining > 0",
                trader);
    }

    public String orderOwner(long id) throws SQLException {
        List<Map<String, Object>> r = query("SELECT trader FROM orders WHERE id = ?", id);
        return r.isEmpty() ? null : (String) r.get(0).get("trader");
    }

    public void insertPending(long id, String trader, String symbol, String side, String type, long price, long qty)
            throws SQLException {
        update("INSERT INTO orders (id, trader, symbol, side, type, price, qty, remaining, status) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending')", id, trader, symbol, side, type, price, qty, qty);
    }

    public void applyAck(long id, String status, long remaining, String reason, long engineNs) throws SQLException {
        update("UPDATE orders SET status = ?, remaining = ?, reason = ?, engine_ns = ?, "
                + "updated_at = strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id = ?",
                status, remaining, reason, engineNs, id);
    }

    public void markCancelled(long id, String reason) throws SQLException {
        update("UPDATE orders SET status = 'cancelled', remaining = 0, reason = ?, "
                + "updated_at = strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id = ?", reason, id);
    }

    public long insertTrade(String symbol, long price, long qty, long buyOrder, long sellOrder,
                            String buyer, String seller, String aggressor) throws SQLException {
        update("INSERT INTO trades (symbol, price, qty, buy_order, sell_order, buyer, seller, aggressor) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", symbol, price, qty, buyOrder, sellOrder, buyer, seller, aggressor);
        return scalar("SELECT last_insert_rowid()");
    }

    public void logEngine(String command, String response, long engineNs) throws SQLException {
        update("INSERT INTO engine_log (command, response, engine_ns) VALUES (?, ?, ?)", command, response, engineNs);
    }

    public void riskReject(String trader, String symbol, String side, String type, long price, long qty,
                           String rule, String detail) throws SQLException {
        update("INSERT INTO risk_rejections (trader, symbol, side, type, price, qty, rule, detail) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", trader, symbol, side, type, price, qty, rule, detail);
    }

    public List<OpenOrder> openOrders() throws SQLException {
        List<OpenOrder> out = new ArrayList<>();
        for (Map<String, Object> r : query("SELECT id, trader, symbol, side, price, remaining FROM orders "
                + "WHERE status IN ('resting','partial') AND remaining > 0 ORDER BY id")) {
            out.add(new OpenOrder(((Number) r.get("id")).longValue(), (String) r.get("trader"),
                    (String) r.get("symbol"), (String) r.get("side"), ((Number) r.get("price")).longValue(),
                    ((Number) r.get("remaining")).longValue()));
        }
        return out;
    }

    /** Keep the audit log bounded on small hosts. */
    public int pruneEngineLog(long keep) throws SQLException {
        return update("DELETE FROM engine_log WHERE id <= (SELECT MAX(id) FROM engine_log) - ?", keep);
    }

    /**
     * Retention for a long-running demo on a small disk. Positions, stats and
     * candles are aggregates, so dropping old raw rows never changes PnL.
     */
    public int pruneHistory(int tradeHours, int orderMinutes) throws SQLException {
        return tx(() -> {
            int n = update("DELETE FROM trades WHERE executed_at < strftime('%Y-%m-%dT%H:%M:%fZ','now', ?)",
                    "-" + tradeHours + " hours");
            n += update("DELETE FROM orders WHERE status NOT IN ('resting','partial','pending') "
                    + "AND updated_at < strftime('%Y-%m-%dT%H:%M:%fZ','now', ?) "
                    + "AND NOT EXISTS (SELECT 1 FROM trades t WHERE t.buy_order = orders.id) "
                    + "AND NOT EXISTS (SELECT 1 FROM trades t WHERE t.sell_order = orders.id)",
                    "-" + orderMinutes + " minutes");
            n += update("DELETE FROM candles_1m WHERE bucket < strftime('%Y-%m-%dT%H:%M:00Z','now','-1 day')");
            n += update("DELETE FROM risk_rejections WHERE id <= (SELECT MAX(id) FROM risk_rejections) - 5000");
            return n;
        });
    }

    /** Orders that were mid-flight when the engine died. */
    public int rejectPending(String reason) throws SQLException {
        return update("UPDATE orders SET status = 'rejected', remaining = 0, reason = ? WHERE status = 'pending'", reason);
    }

    @Override
    public synchronized void close() throws SQLException { conn.close(); }
}
