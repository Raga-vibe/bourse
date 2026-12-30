// Landing page: live numbers from the same API the exchange uses.
(() => {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const money = (t) => (t / 100).toLocaleString("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  const SYM = "ZEPH";

  async function get(path) {
    try {
      const r = await fetch(path);
      if (!r.ok) throw new Error(r.status);
      online(true);
      return await r.json();
    } catch (_) {
      online(false);
      return null;
    }
  }

  function online(ok) {
    document.querySelector(".pill .dot").classList.toggle("off", !ok);
    $("pillText").textContent = ok ? "Market open" : "Waking up";
  }

  async function summary() {
    const rows = await get("/api/symbols");
    if (!Array.isArray(rows)) return;
    const item = (s) => `<span><b>${esc(s.symbol)}</b>${money(s.last)} <em class="${s.change >= 0 ? "up" : "down"}">${s.change >= 0 ? "+" : ""}${Number(s.change_pct).toFixed(2)}%</em></span>`;
    const once = rows.map(item).join("");
    $("track").innerHTML = once + once + once + once;   // doubled for a seamless loop
    $("track").querySelectorAll("em").forEach((e) => { e.style.fontStyle = "normal"; });
    const z = rows.find((s) => s.symbol === SYM);
    if (z) {
      $("hcName").textContent = z.name;
      $("hcLast").textContent = money(z.last);
      const c = $("hcChg");
      c.textContent = `${z.change >= 0 ? "+" : ""}${Number(z.change_pct).toFixed(2)}%`;
      c.className = z.change >= 0 ? "up" : "down";
    }
  }

  async function book() {
    const b = await get(`/api/book/${SYM}?depth=5`);
    if (!b || !b.bids) return;
    const max = Math.max(1, ...b.bids.map((l) => l[1]), ...b.asks.map((l) => l[1]));
    const row = (l) => `<div class="lv"><i style="width:${(100 * l[1] / max).toFixed(0)}%"></i><span>${money(l[0])}</span><span>${l[1]}</span></div>`;
    $("hcBids").innerHTML = b.bids.map(row).join("");
    $("hcAsks").innerHTML = b.asks.map(row).join("");
  }

  async function spark() {
    // Last 80 trades, oldest first: a smooth line even on a freshly started market.
    const tr = await get(`/api/trades/${SYM}?limit=80`);
    if (!Array.isArray(tr) || tr.length < 2) return;
    const cs = tr.reverse().map((t) => ({ close: t.price, high: t.price, low: t.price }));
    const cv = $("spark"), dpr = window.devicePixelRatio || 1;
    const w = cv.clientWidth, h = 120;
    cv.width = w * dpr; cv.height = h * dpr;
    const g = cv.getContext("2d");
    g.scale(dpr, dpr);
    const ps = cs.map((c) => c.close);
    const hi = Math.max(...cs.map((c) => c.high)), lo = Math.min(...cs.map((c) => c.low));
    const y = (p) => 8 + (hi - p) / Math.max(1, hi - lo) * (h - 16);
    const x = (i) => i / (ps.length - 1) * w;
    const up = ps[ps.length - 1] >= ps[0];
    const col = up ? "46,212,122" : "255,92,108";
    const grad = g.createLinearGradient(0, 0, 0, h);
    grad.addColorStop(0, `rgba(${col},.28)`);
    grad.addColorStop(1, `rgba(${col},0)`);
    g.beginPath();
    ps.forEach((p, i) => (i ? g.lineTo(x(i), y(p)) : g.moveTo(x(i), y(p))));
    g.lineTo(w, h); g.lineTo(0, h); g.closePath();
    g.fillStyle = grad; g.fill();
    g.beginPath();
    ps.forEach((p, i) => (i ? g.lineTo(x(i), y(p)) : g.moveTo(x(i), y(p))));
    g.strokeStyle = `rgb(${col})`; g.lineWidth = 2; g.lineJoin = "round"; g.stroke();
    g.beginPath(); g.arc(x(ps.length - 1), y(ps[ps.length - 1]), 3.5, 0, Math.PI * 2); g.fillStyle = `rgb(${col})`; g.fill();
  }

  const last = {};
  function tick(el, to, fmt) {
    const from = last[el.id] ?? 0;
    last[el.id] = to;
    if (window.matchMedia("(prefers-reduced-motion: reduce)").matches) { el.textContent = fmt(to); return; }
    const t0 = performance.now();
    const step = (t) => {
      const k = Math.min(1, (t - t0) / 900);
      el.textContent = fmt(from + (to - from) * (1 - Math.pow(1 - k, 3)));
      if (k < 1) requestAnimationFrame(step);
    };
    requestAnimationFrame(step);
  }

  async function stats() {
    const s = await get("/api/stats");
    if (!s || !s.engine) return;
    if (s.latency && s.latency.p50_ns) tick($("sLat"), s.latency.p50_ns / 1000, (v) => v.toFixed(1) + " µs");
    tick($("sTrades"), s.engine.trades, (v) => Math.round(v).toLocaleString());
  }

  const all = () => { summary(); book(); spark(); stats(); };
  all();
  setInterval(() => { if (!document.hidden) { summary(); book(); } }, 2500);
  setInterval(() => { if (!document.hidden) { spark(); stats(); } }, 6000);
  let rt; window.addEventListener("resize", () => { clearTimeout(rt); rt = setTimeout(spark, 150); });
})();
