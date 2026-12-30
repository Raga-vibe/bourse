package dev.raga.bourse.risk;

import dev.raga.bourse.db.Ledger;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Pre-trade risk. Runs in Java before anything reaches the engine, so a bad order
 * never touches the book. Every rule fails closed: if a check cannot be answered,
 * the order is rejected.
 */
public final class RiskChecker {
    public static final long MAX_QTY = 10_000;
    public static final long MAX_NOTIONAL = 50_000_000;   // ticks = 500,000.00
    public static final int MAX_OPEN_ORDERS = 50;
    public static final int HUMAN_ORDERS_PER_10S = 20;
    private static final Pattern TRADER = Pattern.compile("[a-z0-9_]{2,24}");

    public record Verdict(boolean ok, String rule, String detail) {
        static Verdict pass() { return new Verdict(true, null, null); }
        static Verdict fail(String rule, String detail) { return new Verdict(false, rule, detail); }
    }

    public record Request(String trader, String symbol, String side, String type, long price, long qty) {}

    private final Map<String, long[]> windows = new ConcurrentHashMap<>();

    public static boolean validTraderName(String name) {
        return name != null && TRADER.matcher(name).matches();
    }

    public Verdict check(Request r, Map<String, Ledger.Symbol> symbols, long lastPrice, long openOrders,
                         boolean traderKnown, boolean isBot) {
        if (!traderKnown) return Verdict.fail("unknown_trader", "register a trader name first");
        Ledger.Symbol sym = symbols.get(r.symbol());
        if (sym == null) return Verdict.fail("unknown_symbol", "not listed: " + r.symbol());
        if (!"B".equals(r.side()) && !"S".equals(r.side())) return Verdict.fail("bad_side", "side must be B or S");
        if (!"LMIF".contains(r.type()) || r.type().length() != 1)
            return Verdict.fail("bad_type", "type must be L, M, I or F");
        if (r.qty() <= 0) return Verdict.fail("qty_min", "quantity must be at least 1");
        if (r.qty() > MAX_QTY) return Verdict.fail("qty_max", "quantity above " + MAX_QTY);

        boolean priced = !"M".equals(r.type());
        if (priced) {
            if (r.price() <= 0) return Verdict.fail("price_min", "price must be positive");
            long ref = sym.refPrice();
            long lo = ref * (100 - sym.bandPct()) / 100;
            long hi = ref * (100 + sym.bandPct()) / 100;
            if (r.price() < lo || r.price() > hi)
                return Verdict.fail("price_band", String.format("price outside %d%% band [%s, %s]",
                        sym.bandPct(), money(lo), money(hi)));
        }
        long notional = (priced ? r.price() : lastPrice) * r.qty();
        if (notional > MAX_NOTIONAL)
            return Verdict.fail("notional_max", "order value " + money(notional) + " above " + money(MAX_NOTIONAL));
        if ("L".equals(r.type()) && openOrders >= MAX_OPEN_ORDERS)
            return Verdict.fail("open_orders_max", "already " + openOrders + " open orders");
        if (!isBot && !rateOk(r.trader(), System.currentTimeMillis()))
            return Verdict.fail("rate_limit", "more than " + HUMAN_ORDERS_PER_10S + " orders in 10 seconds");
        return Verdict.pass();
    }

    /** Fixed 10-second window per trader. */
    boolean rateOk(String trader, long nowMs) {
        if (windows.size() > 10_000) windows.values().removeIf(x -> nowMs - x[0] >= 10_000);
        long[] w = windows.computeIfAbsent(trader, k -> new long[]{nowMs, 0});
        synchronized (w) {
            if (nowMs - w[0] >= 10_000) { w[0] = nowMs; w[1] = 0; }
            return ++w[1] <= HUMAN_ORDERS_PER_10S;
        }
    }

    public static String money(long ticks) {
        return String.format("%,d.%02d", ticks / 100, Math.abs(ticks % 100));
    }
}
