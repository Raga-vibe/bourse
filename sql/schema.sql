-- Bourse ledger (SQLite). Every order, every fill, every raw engine event.
PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS symbols (
    symbol        TEXT PRIMARY KEY CHECK (symbol GLOB '[A-Z0-9]*' AND length(symbol) <= 12),
    name          TEXT NOT NULL,
    ref_price     INTEGER NOT NULL CHECK (ref_price > 0),   -- ticks, opening reference
    band_pct      INTEGER NOT NULL DEFAULT 20               -- fat-finger price band
);

CREATE TABLE IF NOT EXISTS traders (
    trader        TEXT PRIMARY KEY CHECK (length(trader) BETWEEN 2 AND 24),
    kind          TEXT NOT NULL CHECK (kind IN ('human', 'bot')),
    start_cash    INTEGER NOT NULL DEFAULT 10000000,        -- ticks (100,000.00)
    token_hash    TEXT,                                     -- SHA-256 of the trader's secret; NULL for bots
    created_at    TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE TABLE IF NOT EXISTS orders (
    id            INTEGER PRIMARY KEY,
    trader        TEXT NOT NULL REFERENCES traders(trader),
    symbol        TEXT NOT NULL REFERENCES symbols(symbol),
    side          TEXT NOT NULL CHECK (side IN ('B', 'S')),
    type          TEXT NOT NULL CHECK (type IN ('L', 'M', 'I', 'F')),
    price         INTEGER NOT NULL,
    qty           INTEGER NOT NULL CHECK (qty > 0),
    filled        INTEGER NOT NULL DEFAULT 0,
    remaining     INTEGER NOT NULL DEFAULT 0,
    status        TEXT NOT NULL,          -- pending|resting|partial|filled|cancelled|rejected
    reason        TEXT,
    engine_ns     INTEGER,                -- time spent inside the C++ engine
    created_at    TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    updated_at    TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);
CREATE INDEX IF NOT EXISTS ix_orders_open ON orders(status) WHERE status IN ('resting', 'partial');
CREATE INDEX IF NOT EXISTS ix_orders_trader ON orders(trader, id);

CREATE TABLE IF NOT EXISTS trades (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    symbol        TEXT NOT NULL REFERENCES symbols(symbol),
    price         INTEGER NOT NULL CHECK (price > 0),
    qty           INTEGER NOT NULL CHECK (qty > 0),
    buy_order     INTEGER NOT NULL REFERENCES orders(id),
    sell_order    INTEGER NOT NULL REFERENCES orders(id),
    buyer         TEXT NOT NULL REFERENCES traders(trader),
    seller        TEXT NOT NULL REFERENCES traders(trader),
    aggressor     TEXT NOT NULL CHECK (aggressor IN ('B', 'S')),
    executed_at   TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    CHECK (buyer <> seller)               -- self-trade prevention, enforced twice
);
CREATE INDEX IF NOT EXISTS ix_trades_symbol_id ON trades(symbol, id);   -- the tape: newest trades per symbol
CREATE INDEX IF NOT EXISTS ix_trades_buy_order ON trades(buy_order);
CREATE INDEX IF NOT EXISTS ix_trades_sell_order ON trades(sell_order);
CREATE INDEX IF NOT EXISTS ix_trades_time ON trades(executed_at);

-- Aggregates kept current by trg_trade_aggregates, so reads never scan the trade history.
CREATE TABLE IF NOT EXISTS positions (
    trader        TEXT NOT NULL,
    symbol        TEXT NOT NULL,
    shares        INTEGER NOT NULL DEFAULT 0,
    cash_flow     INTEGER NOT NULL DEFAULT 0,
    fills         INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (trader, symbol)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS market_stats (
    symbol        TEXT PRIMARY KEY,
    last          INTEGER NOT NULL,
    high          INTEGER NOT NULL,
    low           INTEGER NOT NULL,
    volume        INTEGER NOT NULL,
    notional      INTEGER NOT NULL,
    trades        INTEGER NOT NULL
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS candles_1m (
    symbol        TEXT NOT NULL,
    bucket        TEXT NOT NULL,          -- minute, ISO-8601 UTC
    open          INTEGER NOT NULL,
    high          INTEGER NOT NULL,
    low           INTEGER NOT NULL,
    close         INTEGER NOT NULL,
    volume        INTEGER NOT NULL,
    notional      INTEGER NOT NULL,
    trades        INTEGER NOT NULL,
    PRIMARY KEY (symbol, bucket)
) WITHOUT ROWID;

-- Raw engine output, kept verbatim as the audit trail.
CREATE TABLE IF NOT EXISTS engine_log (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    command       TEXT NOT NULL,
    response      TEXT NOT NULL,
    engine_ns     INTEGER,
    logged_at     TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

-- Orders stopped by the Java risk layer never reach the engine; they land here.
CREATE TABLE IF NOT EXISTS risk_rejections (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    trader        TEXT NOT NULL,
    symbol        TEXT NOT NULL,
    side          TEXT NOT NULL,
    type          TEXT NOT NULL,
    price         INTEGER NOT NULL,
    qty           INTEGER NOT NULL,
    rule          TEXT NOT NULL,
    detail        TEXT NOT NULL,
    rejected_at   TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

-- Keep orders.filled honest: a trade can never overfill an order.
CREATE TRIGGER IF NOT EXISTS trg_trade_fills AFTER INSERT ON trades
BEGIN
    UPDATE orders SET filled = filled + NEW.qty,
                      updated_at = strftime('%Y-%m-%dT%H:%M:%fZ', 'now')
     WHERE id IN (NEW.buy_order, NEW.sell_order);
    -- Passive (resting) orders learn about their fills here; the aggressor's
    -- final status comes from the engine ack.
    UPDATE orders SET status    = CASE WHEN filled = qty THEN 'filled' ELSE 'partial' END,
                      remaining = qty - filled
     WHERE id IN (NEW.buy_order, NEW.sell_order) AND status IN ('resting', 'partial');
    SELECT RAISE(ABORT, 'overfill')
     WHERE EXISTS (SELECT 1 FROM orders
                    WHERE id IN (NEW.buy_order, NEW.sell_order) AND filled > qty);
END;

-- Incremental aggregates: one trade updates two positions, the symbol's stats
-- and its current candle. Reads become primary-key lookups.
CREATE TRIGGER IF NOT EXISTS trg_trade_aggregates AFTER INSERT ON trades
BEGIN
    INSERT INTO positions (trader, symbol, shares, cash_flow, fills)
    VALUES (NEW.buyer, NEW.symbol, NEW.qty, -NEW.price * NEW.qty, 1)
    ON CONFLICT (trader, symbol) DO UPDATE SET
        shares = shares + excluded.shares,
        cash_flow = cash_flow + excluded.cash_flow,
        fills = fills + 1;
    INSERT INTO positions (trader, symbol, shares, cash_flow, fills)
    VALUES (NEW.seller, NEW.symbol, -NEW.qty, NEW.price * NEW.qty, 1)
    ON CONFLICT (trader, symbol) DO UPDATE SET
        shares = shares + excluded.shares,
        cash_flow = cash_flow + excluded.cash_flow,
        fills = fills + 1;
    INSERT INTO market_stats (symbol, last, high, low, volume, notional, trades)
    VALUES (NEW.symbol, NEW.price, NEW.price, NEW.price, NEW.qty, NEW.price * NEW.qty, 1)
    ON CONFLICT (symbol) DO UPDATE SET
        last = excluded.last,
        high = MAX(high, excluded.high),
        low = MIN(low, excluded.low),
        volume = volume + excluded.volume,
        notional = notional + excluded.notional,
        trades = trades + 1;
    INSERT INTO candles_1m (symbol, bucket, open, high, low, close, volume, notional, trades)
    VALUES (NEW.symbol, strftime('%Y-%m-%dT%H:%M:00Z', NEW.executed_at), NEW.price, NEW.price, NEW.price,
            NEW.price, NEW.qty, NEW.price * NEW.qty, 1)
    ON CONFLICT (symbol, bucket) DO UPDATE SET
        high = MAX(high, excluded.high),
        low = MIN(low, excluded.low),
        close = excluded.close,
        volume = volume + excluded.volume,
        notional = notional + excluded.notional,
        trades = trades + 1;
END;
