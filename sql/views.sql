-- Analytics live in SQL, not Java. Prices are integer ticks (1 tick = 0.01).

-- Net position and cash flow per trader per symbol.
DROP VIEW IF EXISTS v_positions;
CREATE VIEW v_positions AS
WITH legs AS (
    SELECT buyer  AS trader, symbol,  qty AS shares, -price * qty AS cash FROM trades
    UNION ALL
    SELECT seller AS trader, symbol, -qty AS shares,  price * qty AS cash FROM trades
)
SELECT trader, symbol, SUM(shares) AS shares, SUM(cash) AS cash_flow, COUNT(*) AS fills
  FROM legs
 GROUP BY trader, symbol;

-- Last traded price per symbol, falling back to the reference price.
DROP VIEW IF EXISTS v_last_price;
CREATE VIEW v_last_price AS
SELECT s.symbol,
       COALESCE((SELECT t.price FROM trades t WHERE t.symbol = s.symbol
                  ORDER BY t.id DESC LIMIT 1), s.ref_price) AS price
  FROM symbols s;

-- Mark-to-market leaderboard: cash + shares valued at last price.
DROP VIEW IF EXISTS v_leaderboard;
CREATE VIEW v_leaderboard AS
WITH marked AS (
    SELECT p.trader, SUM(p.cash_flow + p.shares * lp.price) AS pnl,
           SUM(ABS(p.shares) * lp.price) AS gross_exposure,
           SUM(p.fills) AS fills
      FROM v_positions p JOIN v_last_price lp USING (symbol)
     GROUP BY p.trader
)
SELECT t.trader, t.kind,
       COALESCE(m.pnl, 0) AS pnl,
       t.start_cash + COALESCE(m.pnl, 0) AS equity,
       COALESCE(m.gross_exposure, 0) AS gross_exposure,
       COALESCE(m.fills, 0) AS fills,
       RANK() OVER (ORDER BY COALESCE(m.pnl, 0) DESC) AS rank
  FROM traders t LEFT JOIN marked m USING (trader);

-- One-minute OHLCV candles with VWAP, built with window functions.
DROP VIEW IF EXISTS v_candles_1m;
CREATE VIEW v_candles_1m AS
WITH bucketed AS (
    SELECT symbol, price, qty, id,
           strftime('%Y-%m-%dT%H:%M:00Z', executed_at) AS bucket
      FROM trades
),
ranked AS (
    SELECT *,
           FIRST_VALUE(price) OVER w AS open,
           LAST_VALUE(price)  OVER w AS close
      FROM bucketed
    WINDOW w AS (PARTITION BY symbol, bucket ORDER BY id
                 ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING)
)
SELECT symbol, bucket,
       MIN(open) AS open, MAX(price) AS high, MIN(price) AS low, MIN(close) AS close,
       SUM(qty) AS volume, COUNT(*) AS trades,
       CAST(ROUND(1.0 * SUM(price * qty) / SUM(qty)) AS INTEGER) AS vwap
  FROM ranked
 GROUP BY symbol, bucket;

-- Per-symbol market summary for the ticker strip.
DROP VIEW IF EXISTS v_market_summary;
CREATE VIEW v_market_summary AS
SELECT s.symbol, s.name, s.ref_price, lp.price AS last,
       lp.price - s.ref_price AS change,
       ROUND(100.0 * (lp.price - s.ref_price) / s.ref_price, 2) AS change_pct,
       COALESCE(SUM(t.qty), 0) AS volume,
       COUNT(t.id) AS trades,
       MAX(t.price) AS high, MIN(t.price) AS low,
       CAST(ROUND(1.0 * SUM(t.price * t.qty) / NULLIF(SUM(t.qty), 0)) AS INTEGER) AS vwap
  FROM symbols s
  JOIN v_last_price lp USING (symbol)
  LEFT JOIN trades t ON t.symbol = s.symbol
 GROUP BY s.symbol;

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
