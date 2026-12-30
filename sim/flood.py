#!/usr/bin/env python3
"""Market simulator: hammer a Bourse server with concurrent traders and report.

Standard library only. Usage:
    python3 sim/flood.py --url http://localhost:8080 --traders 8 --orders 200
"""
import argparse
import json
import random
import statistics
import threading
import time
import urllib.error
import urllib.request


DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}))  # never proxy localhost


def parse(raw):
    try:
        return json.loads(raw or b"null")
    except ValueError:
        return {"error": raw[:200].decode(errors="replace")}


def call(url, method="GET", body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    headers = {"Content-Type": "application/json"}
    if token:
        headers["X-Trader-Token"] = token
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    opener = DIRECT if "://localhost" in url or "://127.0.0.1" in url else urllib.request.build_opener()
    try:
        with opener.open(req, timeout=15) as r:
            return r.status, parse(r.read())
    except urllib.error.HTTPError as e:
        return e.code, parse(e.read())


def trader(base, name, n, symbols, out, lock):
    _, joined = call(f"{base}/api/traders", "POST", {"name": name})
    token = (joined or {}).get("token")
    rng = random.Random(name)
    stats = {"sent": 0, "trades": 0, "risk": 0, "latency": []}
    for _ in range(n):
        sym = rng.choice(symbols)
        ref = sym["last"] / 100
        order = {
            "trader": name, "symbol": sym["symbol"], "side": rng.choice("BS"),
            "type": rng.choice("LLLLIM"), "qty": rng.randint(1, 20) * 5,
            # one order in twenty is deliberately outside the price band
            "price": round(ref * (1.6 if rng.random() < 0.05 else rng.uniform(0.99, 1.01)), 2),
        }
        t0 = time.perf_counter()
        status, res = call(f"{base}/api/orders", "POST", order, token)
        stats["latency"].append((time.perf_counter() - t0) * 1000)
        stats["sent"] += 1
        if status == 422:
            stats["risk"] += 1
        elif res:
            stats["trades"] += len(res.get("trades", []))
        if status == 422 and res.get("rule") == "rate_limit":
            time.sleep(0.5)   # back off like a polite client
    with lock:
        out.append(stats)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8080")
    ap.add_argument("--traders", type=int, default=8)
    ap.add_argument("--orders", type=int, default=150, help="orders per trader")
    a = ap.parse_args()

    _, symbols = call(f"{a.url}/api/symbols")
    out, lock = [], threading.Lock()
    run = random.randint(1000, 9999)
    threads = [threading.Thread(target=trader, args=(a.url, f"sim{run}_{i}", a.orders, symbols, out, lock))
               for i in range(a.traders)]
    t0 = time.perf_counter()
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    secs = time.perf_counter() - t0

    lat = sorted(x for s in out for x in s["latency"])
    sent = sum(s["sent"] for s in out)
    report = {
        "orders_sent": sent,
        "trades_printed": sum(s["trades"] for s in out),
        "risk_rejections": sum(s["risk"] for s in out),
        "seconds": round(secs, 2),
        "orders_per_sec": round(sent / secs, 1),
        "http_p50_ms": round(statistics.median(lat), 2),
        "http_p99_ms": round(lat[int(len(lat) * 0.99) - 1], 2),
    }
    _, stats = call(f"{a.url}/api/stats")
    report["engine_p50_us"] = round((stats["latency"].get("p50_ns") or 0) / 1000, 1)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
