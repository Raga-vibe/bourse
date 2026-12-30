-- Analytics live in SQL, not Java. Prices are integer ticks (1 tick = 0.01).
-- The heavy lifting happens once per trade in trg_trade_aggregates (schema.sql);
-- these views shape those aggregates for reading.

DROP VIEW IF EXISTS v_positions;
CREATE VIEW v_positions AS
SELECT trader, symbol, shares, cash_flow, fills FROM positions;

-- Last traded price per symbol, falling back to the reference price.
DROP VIEW IF EXISTS v_last_price;
CREATE VIEW v_last_price AS
SELECT s.symbol, COALESCE(m.last, s.ref_price) AS price
  FROM symbols s LEFT JOIN market_stats m USING (symbol);

-- Mark-to-market leaderboard: cash flow plus shares valued at the last price.
DROP VIEW IF EXISTS v_leaderboard;
CREATE VIEW v_leaderboard AS
WITH marked AS (
    SELECT p.trader, SUM(p.cash_flow + p.shares * lp.price) AS pnl,
           SUM(ABS(p.shares) * lp.price) AS gross_exposure,
           SUM(p.fills) AS fills
      FROM positions p JOIN v_last_price lp USING (symbol)
     GROUP BY p.trader
)
SELECT t.trader, t.kind,
       COALESCE(m.pnl, 0) AS pnl,
       t.start_cash + COALESCE(m.pnl, 0) AS equity,
       COALESCE(m.gross_exposure, 0) AS gross_exposure,
       COALESCE(m.fills, 0) AS fills,
       RANK() OVER (ORDER BY COALESCE(m.pnl, 0) DESC) AS rank
  FROM traders t LEFT JOIN marked m USING (trader);

-- One-minute OHLCV candles with VWAP.
DROP VIEW IF EXISTS v_candles_1m;
CREATE VIEW v_candles_1m AS
SELECT symbol, bucket, open, high, low, close, volume, trades,
       CAST(ROUND(1.0 * notional / volume) AS INTEGER) AS vwap
  FROM candles_1m;

-- Per-symbol market summary for the ticker strip.
DROP VIEW IF EXISTS v_market_summary;
CREATE VIEW v_market_summary AS
SELECT s.symbol, s.name, s.ref_price,
       COALESCE(m.last, s.ref_price) AS last,
       COALESCE(m.last, s.ref_price) - s.ref_price AS change,
       ROUND(100.0 * (COALESCE(m.last, s.ref_price) - s.ref_price) / s.ref_price, 2) AS change_pct,
       COALESCE(m.volume, 0) AS volume,
       COALESCE(m.trades, 0) AS trades,
       m.high, m.low,
       CAST(ROUND(1.0 * m.notional / NULLIF(m.volume, 0)) AS INTEGER) AS vwap
  FROM symbols s LEFT JOIN market_stats m USING (symbol);

-- Engine latency percentiles over the most recent 5,000 commands.
DROP VIEW IF EXISTS v_engine_latency;
CREATE VIEW v_engine_latency AS
WITH recent AS (
    SELECT engine_ns FROM engine_log WHERE engine_ns IS NOT NULL
     ORDER BY id DESC LIMIT 5000
),
ordered AS (
    SELECT engine_ns, ROW_NUMBER() OVER (ORDER BY engine_ns) AS rn,
           COUNT(*) OVER () AS n
      FROM recent
)
SELECT n AS samples,
       MAX(CASE WHEN rn = CAST(0.50 * n AS INTEGER) + 1 THEN engine_ns END) AS p50_ns,
       MAX(CASE WHEN rn = CAST(0.99 * n AS INTEGER) + 1 THEN engine_ns END) AS p99_ns,
       MAX(engine_ns) AS max_ns
  FROM ordered
 GROUP BY n;

-- Why risk said no, ranked.
DROP VIEW IF EXISTS v_risk_summary;
CREATE VIEW v_risk_summary AS
SELECT rule, COUNT(*) AS hits, MAX(rejected_at) AS last_hit
  FROM risk_rejections GROUP BY rule ORDER BY hits DESC;
