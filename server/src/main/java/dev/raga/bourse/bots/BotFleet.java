package dev.raga.bourse.bots;

import dev.raga.bourse.Exchange;
import dev.raga.bourse.db.Ledger;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Synthetic liquidity so the market is alive when you open it.
 * - Two market makers quote both sides around a hidden fair value and requote.
 * - Two noise traders cross the spread with IOC and market orders.
 * - One momentum trader buys strength and sells weakness.
 * The fair value is a mean-reverting random walk that stays inside each symbol's band.
 */
public final class BotFleet implements AutoCloseable {
    private final Exchange ex;
    private final Random rng;
    private final ScheduledExecutorService pool = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "bots");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Double> fair = new HashMap<>();
    private final Map<String, Deque<Long>> quotes = new HashMap<>();   // "mm|SYM" -> open ids
    private final Map<String, Deque<Long>> lastPrices = new HashMap<>();

    public BotFleet(Exchange ex, long seed) {
        this.ex = ex;
        this.rng = new Random(seed);
        for (Ledger.Symbol s : ex.symbols().values()) fair.put(s.symbol(), (double) s.refPrice());
    }

    public void start(long periodMs) {
        pool.scheduleAtFixedRate(this::tickSafe, 500, periodMs, TimeUnit.MILLISECONDS);
    }

    private void tickSafe() {
        try {
            tick();
        } catch (Exception e) {
            System.err.println("[bots] " + e);
        }
    }

    /** One step of the simulated market. Package-visible for tests. */
    private long ticks = 0;

    void tick() throws Exception {
        if (++ticks % 40 == 0) sweepStaleQuotes();
        for (Ledger.Symbol s : ex.symbols().values()) {
            double ref = s.refPrice();
            double f = fair.get(s.symbol());
            double vol = ref * 0.0015;
            f += rng.nextGaussian() * vol + (ref - f) * 0.01;   // drift back to reference
            double cap = ref * (s.bandPct() - 3) / 100.0;
            f = Math.max(ref - cap, Math.min(ref + cap, f));
            fair.put(s.symbol(), f);

            if (rng.nextDouble() < 0.6) requote("mm_alpha", s, f, 2 + rng.nextInt(3));
            if (rng.nextDouble() < 0.5) requote("mm_beta", s, f, 3 + rng.nextInt(4));
            if (rng.nextDouble() < 0.25) noise(rng.nextBoolean() ? "noise_one" : "noise_two", s);
            if (rng.nextDouble() < 0.15) momentum(s);
        }
    }

    /**
     * Quotes can be orphaned (a cancel lost to an engine restart, say). Every few
     * seconds the market makers ask SQL for their quotes older than a minute and pull them.
     */
    private void sweepStaleQuotes() throws Exception {
        for (String mm : new String[]{"mm_alpha", "mm_beta"}) {
            for (Map<String, Object> r : ex.ledger().query("SELECT id FROM orders WHERE trader = ? "
                    + "AND status IN ('resting','partial') "
                    + "AND created_at < strftime('%Y-%m-%dT%H:%M:%fZ','now','-60 seconds')", mm)) {
                long id = ((Number) r.get("id")).longValue();
                ex.cancel(id, mm);
                quotes.values().forEach(q -> q.remove(id));
            }
        }
    }

    private void requote(String mm, Ledger.Symbol s, double f, int halfSpread) throws Exception {
        Deque<Long> mine = quotes.computeIfAbsent(mm + "|" + s.symbol(), k -> new ArrayDeque<>());
        while (mine.size() >= 6) ex.cancel(mine.pollFirst(), mm);   // oldest quotes go first
        long tick = Math.max(1, Math.round(s.refPrice() * 0.0005));
        long bid = Math.round(f) - halfSpread * tick;
        long ask = Math.round(f) + halfSpread * tick;
        long size = (1 + rng.nextInt(8)) * 25L;
        track(mine, ex.place(mm, s.symbol(), "B", "L", bid, size, true));
        track(mine, ex.place(mm, s.symbol(), "S", "L", ask, size, true));
    }

    private static void track(Deque<Long> mine, Map<String, Object> res) {
        Object status = res.get("status");
        if ("resting".equals(status) || "partial".equals(status)) mine.addLast((Long) res.get("id"));
    }

    private void noise(String who, Ledger.Symbol s) throws Exception {
        String side = rng.nextBoolean() ? "B" : "S";
        long qty = (1 + rng.nextInt(6)) * 10L;
        if (rng.nextDouble() < 0.3) {
            record(s, ex.place(who, s.symbol(), side, "M", 0, qty, true));
        } else {
            double f = fair.get(s.symbol());
            long px = Math.round(f * ("B".equals(side) ? 1.002 : 0.998));
            record(s, ex.place(who, s.symbol(), side, "I", px, qty, true));
        }
    }

    private void momentum(Ledger.Symbol s) throws Exception {
        Deque<Long> hist = lastPrices.computeIfAbsent(s.symbol(), k -> new ArrayDeque<>());
        if (hist.size() < 5) return;
        long first = hist.peekFirst(), last = hist.peekLast();
        if (first == last) return;
        String side = last > first ? "B" : "S";
        record(s, ex.place("momentum", s.symbol(), side, "M", 0, 20, true));
    }

    @SuppressWarnings("unchecked")
    private void record(Ledger.Symbol s, Map<String, Object> res) {
        Object t = res.get("trades");
        if (!(t instanceof java.util.List<?> list) || list.isEmpty()) return;
        Map<String, Object> lastTrade = (Map<String, Object>) list.get(list.size() - 1);
        Deque<Long> hist = lastPrices.computeIfAbsent(s.symbol(), k -> new ArrayDeque<>());
        hist.addLast(((Number) lastTrade.get("px")).longValue());
        while (hist.size() > 8) hist.pollFirst();
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
