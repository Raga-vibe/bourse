# SQL read performance, 200,000 trades (SQLite, same machine)

| Query | Before (views scanning all trades) | After (trigger-maintained aggregates + index) |
|---|---|---|
| v_leaderboard | 1119.1 ms | 0.11 ms |
| v_market_summary | 318.7 ms | 0.02 ms |
| last 60 candles for one symbol | 530.0 ms | 0.08 ms |
| trade tape, newest 40 for one symbol | 30.1 ms | 0.08 ms |

Write cost: inserting 200,000 trades with the aggregate trigger took 3.74 s (about 19 µs per trade).
Correctness: `testAggregatesMatchRawTrades` recomputes positions from raw trades and requires an exact match.
