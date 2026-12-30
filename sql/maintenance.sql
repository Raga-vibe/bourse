-- Run on boot (after schema/views/seed). Idempotent.

-- Databases created before aggregates existed: rebuild them from the trade history.
INSERT INTO positions (trader, symbol, shares, cash_flow, fills)
SELECT trader, symbol, SUM(shares), SUM(cash), COUNT(*) FROM (
    SELECT buyer AS trader, symbol, qty AS shares, -price * qty AS cash FROM trades
    UNION ALL
    SELECT seller, symbol, -qty, price * qty FROM trades
) WHERE NOT EXISTS (SELECT 1 FROM positions)
GROUP BY trader, symbol;

INSERT INTO market_stats (symbol, last, high, low, volume, notional, trades)
SELECT t.symbol,
       (SELECT price FROM trades x WHERE x.symbol = t.symbol ORDER BY id DESC LIMIT 1),
       MAX(price), MIN(price), SUM(qty), SUM(price * qty), COUNT(*)
  FROM trades t
 WHERE NOT EXISTS (SELECT 1 FROM market_stats)
 GROUP BY t.symbol;

-- Orders the engine finished without resting (IOC/market/STP remainder) were once stored as
-- "partial" with nothing left; they are done, not open.
UPDATE orders SET status = 'cancelled' WHERE status = 'partial' AND remaining = 0;
