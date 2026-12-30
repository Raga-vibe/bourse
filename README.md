# Bourse

[![ci](https://github.com/Raga-vibe/bourse/actions/workflows/ci.yml/badge.svg)](https://github.com/Raga-vibe/bourse/actions/workflows/ci.yml)

**A tiny stock exchange you can trade on.** A C++ matching engine does the matching, a Java server does risk and the API, a SQL ledger records every order and trade and computes the analytics, and a small Python simulator floods it with traders.

Not a chart of fake numbers. Every price on the screen came from two orders meeting inside the engine.

**Live:** https://bourse-pi-cyan.vercel.app (dashboard on Vercel, `/api` proxied to the Java + C++ backend on Render at https://bourse-zimr.onrender.com). Free tier: the first load after idle can take about a minute while the backend wakes.

| Language | Job | Where |
|---|---|---|
| C++17 | Limit order book and matching engine, 3.2M to 3.7M messages/sec in the benchmark | `engine/` |
| Java 21 | HTTP API, trader tokens, pre-trade risk, engine owner with crash recovery, live feed (SSE), bots | `server/` |
| SQL (SQLite) | Ledger, integrity triggers, trigger-maintained positions/stats/candles, PnL and latency views | `sql/` |
| Python | Load simulator that hammers the API and reports latency | `sim/flood.py` |

No TypeScript, no frameworks. The landing page (`index.html`) and the exchange (`trade.html`) are plain HTML, CSS and JavaScript.

## Verify in 2 minutes

1. Open the live URL. The landing page shows a live ZEPH book and price line. Press **Start trading**; the tickers and order book move on their own because five bots are trading.
2. Claim a trader name and press **Join**. You get 100,000.00 of play money and a secret token stored in your browser; nobody else can trade or cancel as you.
3. Click a price in the order book, then **Buy**. The result line shows the order id, fills and the time spent inside the C++ engine (in microseconds).
4. Break it on purpose: set the price to 999, or the quantity to 20000. The risk desk rejects it before it reaches the engine, and the rejection shows up in the Engine card.
5. Place a limit sell, then a limit buy at the same price from the same name. Self-trade prevention cancels the buy.

## How an order travels

```
browser ──HTTP──▶ Java ApiServer
                    │  token check (SHA-256, constant time), then
                    │  RiskChecker: listed symbol, price band, size, notional,
                    │  open-order cap, 20 orders / 10 s per human. Fails closed.
                    ▼
                  Exchange (one lock: ledger always matches the book)
                    │  INSERT order (pending)
                    │  "N 41 ZEPH B L 2510 60 qeeb" ──pipe──▶ C++ bourse-engine
                    │  ◀── {"t":"trade",...} {"t":"ack",...} {"t":"done","ns":5100}
                    │  one SQL transaction: trades, ack, raw engine log
                    ▼
                  SSE /api/stream ──▶ every open dashboard
```

### C++ engine (`engine/`)
- One book per symbol: `std::map` of price levels, each a FIFO `std::list`, plus a hash index for O(1) cancel.
- Price-time priority. Trades print at the resting order's price.
- Order types: Limit, Market, IOC (fill now, cancel the rest), FOK (all or nothing, checked before touching the book).
- Self-trade prevention: the incoming remainder is cancelled; the resting order is untouched.
- Rejects bad symbols, sides, types, malformed lines, non-positive size or price, duplicate ids.
- Line protocol on stdin/stdout, every reply ends with `{"t":"done","ns":...}` so Java can measure engine time per command.

### Java server (`server/`)
- `EngineProcess` owns the engine as a child process and serialises commands.
- **Engine crash recovery:** if the engine dies mid-flight, the in-flight order is refused (HTTP 503, never guessed), the engine is restarted and every open order is replayed from SQL. Proven by `testEngineCrashIsRecovered` and a live `kill -9` (`docs/evidence/chaos-engine-kill.txt`).
- **Trader tokens:** joining returns a random 192-bit token; only its SHA-256 is stored. Placing or cancelling requires it (`X-Trader-Token`). Bot accounts have no token, so they cannot be driven over HTTP.
- `RiskChecker` runs before the engine. A rejected order never reaches the book and is written to `risk_rejections`.
- `Ledger` writes facts; analytics are read from SQL views.
- **Crash recovery:** on boot, every order still open in SQL is replayed into a fresh engine in arrival order. If one cannot be restored, it is cancelled in SQL rather than guessed.
- `BotFleet`: two market makers quote around a mean-reverting fair value, two noise traders cross the spread, one momentum trader chases moves.
- Built with `javac` and `jar` only. One dependency: `sqlite-jdbc`.

### SQL (`sql/`)
- `schema.sql`: tables with CHECK constraints (including `buyer <> seller`), partial index on open orders, a trigger that fills resting orders and **aborts any trade that would overfill an order**, and a second trigger that keeps `positions`, `market_stats` and `candles_1m` current with UPSERTs on every trade.
- `views.sql`: `v_positions`, `v_leaderboard` (mark-to-market PnL with `RANK()`), `v_candles_1m` (OHLCV + VWAP), `v_market_summary`, `v_engine_latency` (p50/p99 over the last 5,000 commands with `ROW_NUMBER()`), `v_risk_summary`.
- `maintenance.sql`: rebuilds aggregates for databases created before they existed.
- `seed.sql`: four made-up listings (ZEPH Zephyr Robotics, KOI Koi Biotech, NOVA Nova Fusion Energy, QBIT Qubit Labs) and the bots.
- Retention: raw trades older than 6 hours and dead orders older than 30 minutes are pruned. PnL is unaffected because it reads the aggregates (tested).

### Python (`sim/flood.py`)
Standard library only. Registers N traders, fires concurrent orders (5% deliberately outside the price band), and prints throughput, HTTP p50/p99 and engine p50.

## Evidence

All in `docs/evidence/`.

| Check | Result |
|---|---|
| C++ unit tests (built with ASan + UBSan) | 48 checks, 0 failures |
| C++ benchmark, 2,000,000 mixed messages | 3.2M to 3.7M msgs/sec across runs (about 270 to 310 ns per message), 1,001,276 trades |
| Java integration tests against the real engine + SQLite | 14 tests, 77 checks, 0 failures |
| Bot soak, 95 s at 8x speed | 17,159 orders, 4,187 trades, 0 risk rejections, both book sides populated (`soak-bots.txt`) |
| SQL reads at 200,000 trades | leaderboard 1,119 ms to 0.11 ms, market summary 319 ms to 0.02 ms, candles 530 ms to 0.08 ms (`sql-perf.md`) |
| Python flood, 8 traders x 150 orders, local | 1,200 orders, 462 trades, 560 risk rejections (rate limit and price band), HTTP p50 3.54 ms, p99 24.83 ms, engine p50 6.0 µs |
| Chaos: `kill -9` the engine while bots trade | restarted, 139 open orders replayed from SQL, API kept answering |
| Visual QA (headless Chromium, 1440 px and 390 px) | no horizontal overflow, no console errors besides the intended 422 risk rejection (`screenshot-*.png`) |

The Java tests cover: the happy path landing in SQL, risk rejections never reaching the engine, self-trade prevention, cancel ownership, double cancel, FOK leaving the book untouched, restart recovery with order ids continuing, engine crash recovery, token hashing and impersonation, finished partial fills never counting as open orders, trigger aggregates matching a full recompute, pruning leaving PnL unchanged, malformed JSON, unknown routes and path traversal.

## Live vs simulated

| Feature | Status |
|---|---|
| Matching engine, order types, STP | Live |
| Risk checks and rate limit | Live |
| SQL ledger, trigger, analytics views | Live |
| Crash recovery from SQL | Live (proven in tests; the free host's disk resets on redeploy, so the live demo starts fresh then) |
| Other traders | Simulated: five bots |
| Money | Play money, fictional companies |
| Accounts | A claimed name plus a browser-held token. No password recovery: clear your browser and you pick a new name. |

## Quick start

Needs `g++`, a JDK 21 and `curl`.

```bash
make -C engine all test bench          # build + test + benchmark the engine
./server/build.sh test                 # build the server, run Java tests
cd server && java -jar bourse.jar      # http://localhost:8080
python3 sim/flood.py --url http://localhost:8080
```

Or with Docker: `docker build -t bourse . && docker run -p 8080:8080 bourse`.

**Deploy layout:** Vercel serves `server/web` as static files and rewrites `/api/*` to Render (`vercel.json`). Render runs the Docker image: the Java server plus the C++ engine as a child process. Vercel has no Java runtime and cannot keep a native process alive between requests, so the engine lives on Render.

| Env var | Default | Meaning |
|---|---|---|
| `PORT` | 8080 | HTTP port |
| `BOURSE_DB` | `bourse.db` | SQLite file |
| `BOURSE_ENGINE` | `../engine/build/bourse-engine` | engine binary |
| `BOURSE_BOTS` | `on` | `off` for a quiet market |
| `BOURSE_BOT_MS` | 450 | bot tick in ms |

## API

| Method | Path | |
|---|---|---|
| GET | `/api/symbols` | market summary |
| GET | `/api/book/{sym}?depth=12` | depth snapshot straight from the engine |
| GET | `/api/trades/{sym}` | recent trades |
| GET | `/api/candles/{sym}` | 1-minute candles |
| GET | `/api/leaderboard` | PnL ranking |
| GET | `/api/orders?trader=` / `/api/positions?trader=` | your orders and positions |
| GET | `/api/stats` / `/api/risk` | engine stats, latency, risk desk |
| GET | `/api/stream` | Server-Sent Events |
| POST | `/api/traders` `{"name"}` | claim a name, returns a token once (409 if taken) |
| POST | `/api/orders` `{"trader","symbol","side","type","price","qty"}` + `X-Trader-Token` | place (401 bad token, 422 risk rejection, 503 engine restarting) |
| DELETE | `/api/orders/{id}?trader=` + `X-Trader-Token` | cancel |

## Limitations

- One engine process and one SQLite file: this is a single-node exchange, built to be read and understood, not to run a real market.
- Tokens live in the browser's localStorage; there is no account recovery.
- Market buys are sized for notional at the last price; they can fill higher.
- The free host sleeps when idle and resets its disk on redeploy.

## Next

- Stop orders and an auction open/close.
- Replay a day of the engine log into a fresh engine and diff the books.
- Postgres option for the ledger.

Built by [Raga](https://github.com/Raga-vibe).
