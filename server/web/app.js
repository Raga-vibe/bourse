// Bourse dashboard. Plain JavaScript, no build step.
(() => {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const money = (t) => (t / 100).toLocaleString("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  const signed = (t) => (t > 0 ? "+" : t < 0 ? "-" : "") + money(Math.abs(t));
  const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  const TYPES = { L: "LMT", M: "MKT", I: "IOC", F: "FOK" };

  const state = {
    sym: "ZEPH",
    side: "B",
    me: localStorage.getItem("bourse.trader") || "",
    token: localStorage.getItem("bourse.token") || "",
    failures: 0,
    summary: [],
    lastTradeId: 0,
    prevLast: {},
  };

  // Every call goes through here: token header, wake-up banner, no unhandled rejections.
  async function api(path, opts = {}) {
    const headers = { "Content-Type": "application/json" };
    if (state.token) headers["X-Trader-Token"] = state.token;
    let res;
    try {
      res = await fetch(path, { ...opts, headers });
    } catch (_) {
      wake(false);
      return { status: 0, body: null };
    }
    let body = null;
    try { body = await res.json(); } catch (_) { /* empty or HTML error page */ }
    wake(res.status < 500 || res.status === 503 && body && body.stage === "engine");
    return { status: res.status, body };
  }

  function wake(ok) {
    state.failures = ok ? 0 : state.failures + 1;
    $("banner").hidden = state.failures < 2;
  }

  // ---------- tickers ----------
  async function loadSummary() {
    const { body } = await api("/api/symbols");
    if (!Array.isArray(body)) return;
    state.summary = body;
    const nav = $("tickers");
    if (!nav.querySelector(".tick[data-sym]")) {
      nav.innerHTML = body.map((s) => `<button class="tick" data-sym="${esc(s.symbol)}"><div class="s">${esc(s.symbol)}</div><div class="p"></div><div class="c"></div></button>`).join("");
      nav.querySelectorAll(".tick").forEach((b) => b.addEventListener("click", () => selectSymbol(b.dataset.sym)));
    }
    body.forEach((s) => {
      const el = nav.querySelector(`[data-sym="${s.symbol}"]`);
      if (!el) return;
      el.classList.toggle("on", s.symbol === state.sym);
      el.querySelector(".p").textContent = money(s.last);
      const c = el.querySelector(".c");
      c.textContent = `${signed(s.change)} (${s.change_pct > 0 ? "+" : ""}${Number(s.change_pct).toFixed(2)}%)`;
      c.className = "c " + (s.change >= 0 ? "up" : "down");
      const prev = state.prevLast[s.symbol];
      if (prev !== undefined && prev !== s.last) {
        el.classList.remove("flash-up", "flash-down");
        void el.offsetWidth;
        el.classList.add(s.last > prev ? "flash-up" : "flash-down");
      }
      state.prevLast[s.symbol] = s.last;
    });
    const cur = body.find((s) => s.symbol === state.sym);
    if (cur) {
      $("symTitle").textContent = cur.symbol;
      $("symName").textContent = cur.name;
      $("symLast").textContent = money(cur.last);
      const chg = $("symChg");
      chg.textContent = `${signed(cur.change)} (${cur.change_pct > 0 ? "+" : ""}${Number(cur.change_pct).toFixed(2)}%) vs ref ${money(cur.ref_price)}`;
      chg.className = "chg " + (cur.change >= 0 ? "up" : "down");
      $("symStats").textContent = cur.vwap ? `VWAP ${money(cur.vwap)} · vol ${cur.volume.toLocaleString()} · ${cur.trades} trades` : "no trades yet";
      // Follow the market until the trader types a price of their own.
      if (!state.priceTouched || !$("price").value) $("price").value = (cur.last / 100).toFixed(2);
    }
  }

  function selectSymbol(sym) {
    state.sym = sym;
    state.lastTradeId = 0;
    state.priceTouched = false;
    $("price").value = "";
    $("tape").innerHTML = "";
    updateSubmitLabel();
    loadSummary(); loadBook(); loadTrades(); loadCandles();
  }

  // ---------- order book ----------
  async function loadBook() {
    const { body } = await api(`/api/book/${state.sym}?depth=10`);
    if (!body || !body.bids) return;
    const max = Math.max(1, ...body.bids.map((l) => l[1]), ...body.asks.map((l) => l[1]));
    const row = (l) => `<div class="lvl" role="button" tabindex="0" aria-label="Use price ${money(l[0])}" data-px="${l[0]}"><div class="bar" style="width:${(100 * l[1] / max).toFixed(1)}%"></div><span>${money(l[0])}</span><span>${l[1].toLocaleString()}</span><span>${l[2]}</span></div>`;
    $("asks").innerHTML = body.asks.map(row).join("") || `<p class="muted empty">no asks</p>`;
    $("bids").innerHTML = body.bids.map(row).join("") || `<p class="muted empty">no bids</p>`;
    const bb = body.bids[0], ba = body.asks[0];
    if (bb && ba) {
      $("mid").textContent = money(Math.round((bb[0] + ba[0]) / 2));
      $("spread").textContent = `spread ${money(ba[0] - bb[0])} · ${(body.engine_ns / 1000).toFixed(1)} µs`;
    } else {
      $("mid").textContent = "--";
      $("spread").textContent = "";
    }
    document.querySelectorAll(".lvl").forEach((el) => {
      const use = () => { $("price").value = (Number(el.dataset.px) / 100).toFixed(2); state.priceTouched = true; };
      el.addEventListener("click", use);
      el.addEventListener("keydown", (e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); use(); } });
    });
  }

  // ---------- trade tape ----------
  async function loadTrades() {
    const { body } = await api(`/api/trades/${state.sym}?limit=40`);
    if (!Array.isArray(body)) return;
    const fresh = state.lastTradeId;
    $("tape").innerHTML = body.map((t) => {
      const time = new Date(t.executed_at).toLocaleTimeString([], { hour12: false });
      const isNew = fresh && t.id > fresh ? " new" : "";
      const cls = t.aggressor === "B" ? "up" : "down";
      return `<div class="tr${isNew} ${t.aggressor}"><span class="muted">${time}</span><span class="${cls}">${money(t.price)}</span><span>${t.qty}</span><span class="who">${esc(t.buyer)} ← ${esc(t.seller)}</span></div>`;
    }).join("") || `<p class="muted empty">No trades yet.</p>`;
    if (body.length) state.lastTradeId = body[0].id;
  }

  // ---------- candles (canvas) ----------
  async function loadCandles() {
    const { body } = await api(`/api/candles/${state.sym}?limit=60`);
    if (Array.isArray(body)) drawCandles(body);
  }

  function drawCandles(cs) {
    const cv = $("chart");
    const dpr = window.devicePixelRatio || 1;
    const w = cv.clientWidth, h = 260;
    cv.width = w * dpr; cv.height = h * dpr;
    const g = cv.getContext("2d");
    g.scale(dpr, dpr);
    g.clearRect(0, 0, w, h);
    const padR = 58, padB = 18, padT = 8;
    if (!cs.length) {
      g.fillStyle = "#8a93a8"; g.font = "13px sans-serif";
      g.fillText("Waiting for the first trade...", 12, h / 2);
      return;
    }
    let hi = Math.max(...cs.map((c) => c.high)), lo = Math.min(...cs.map((c) => c.low));
    if (hi === lo) { hi += 5; lo -= 5; }
    const span = hi - lo;
    hi += span * 0.08; lo -= span * 0.08;
    const y = (p) => padT + (hi - p) / (hi - lo) * (h - padT - padB);
    const vmax = Math.max(...cs.map((c) => c.volume));
    // grid + axis
    g.strokeStyle = "#1c2333"; g.fillStyle = "#8a93a8"; g.font = "11px ui-monospace, monospace"; g.lineWidth = 1;
    for (let i = 0; i <= 4; i++) {
      const p = lo + (hi - lo) * i / 4, yy = Math.round(y(p)) + 0.5;
      g.beginPath(); g.moveTo(0, yy); g.lineTo(w - padR, yy); g.stroke();
      g.fillText(money(Math.round(p)), w - padR + 6, yy + 4);
    }
    const slot = (w - padR) / Math.max(cs.length, 30);
    const bw = Math.max(2, slot * 0.62);
    cs.forEach((c, i) => {
      const x = (w - padR) - (cs.length - i - 0.5) * slot;
      const up = c.close >= c.open;
      const col = up ? "#2ed47a" : "#ff5c6c";
      // volume
      g.fillStyle = up ? "rgba(46,212,122,.18)" : "rgba(255,92,108,.18)";
      const vh = (c.volume / vmax) * 46;
      g.fillRect(x - bw / 2, h - padB - vh, bw, vh);
      // wick + body
      g.strokeStyle = col; g.fillStyle = col;
      g.beginPath(); g.moveTo(Math.round(x) + 0.5, y(c.high)); g.lineTo(Math.round(x) + 0.5, y(c.low)); g.stroke();
      const top = y(Math.max(c.open, c.close)), bot = y(Math.min(c.open, c.close));
      g.fillRect(x - bw / 2, top, bw, Math.max(1.5, bot - top));
    });
    // VWAP line
    g.strokeStyle = "#f5b942"; g.setLineDash([4, 4]); g.beginPath();
    cs.forEach((c, i) => {
      const x = (w - padR) - (cs.length - i - 0.5) * slot;
      i ? g.lineTo(x, y(c.vwap)) : g.moveTo(x, y(c.vwap));
    });
    g.stroke(); g.setLineDash([]);
    const last = cs[cs.length - 1];
    const ly = y(last.close);
    g.fillStyle = last.close >= last.open ? "#2ed47a" : "#ff5c6c";
    g.fillRect(w - padR + 2, ly - 9, padR - 4, 18);
    g.fillStyle = "#0b0e14"; g.fillText(money(last.close), w - padR + 6, ly + 4);
  }

  // ---------- trading ----------
  function updateSubmitLabel() {
    const btn = $("submitBtn");
    btn.textContent = `${state.side === "B" ? "Buy" : "Sell"} ${state.sym}`;
    btn.className = "go " + (state.side === "B" ? "buy" : "sell");
    $("price").disabled = $("otype").value === "M";
  }

  function signOut() {
    state.me = ""; state.token = "";
    localStorage.removeItem("bourse.trader"); localStorage.removeItem("bourse.token");
    $("mine").innerHTML = `<p class="muted empty">Join to place orders.</p>`;
    $("myPnl").textContent = "";
    showSignedIn();
  }

  function showSignedIn() {
    if (state.me && !state.token) { state.me = ""; localStorage.removeItem("bourse.trader"); }
    const on = !!state.me;
    $("signOut").hidden = !on;
    $("joinForm").hidden = on;
    $("orderForm").hidden = !on;
    $("whoami").textContent = on ? `as ${state.me}` : "not signed in";
    updateSubmitLabel();
  }

  $("joinForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const name = $("name").value.trim().toLowerCase();
    $("joinErr").textContent = "";
    const { status, body } = await api("/api/traders", { method: "POST", body: JSON.stringify({ name }) });
    if (status !== 201 || !body?.token) { $("joinErr").textContent = body?.error || "Could not join, try again."; return; }
    state.me = name; state.token = body.token;
    localStorage.setItem("bourse.trader", name);
    localStorage.setItem("bourse.token", body.token);
    showSignedIn(); loadMine();
  });

  document.querySelectorAll(".seg button").forEach((b) => b.addEventListener("click", () => {
    state.side = b.dataset.side;
    document.querySelectorAll(".seg button").forEach((x) => {
      x.classList.toggle("on", x === b);
      x.setAttribute("aria-checked", String(x === b));
    });
    updateSubmitLabel();
  }));
  $("otype").addEventListener("change", updateSubmitLabel);
  $("signOut").addEventListener("click", signOut);
  $("price").addEventListener("input", () => { state.priceTouched = true; });

  $("orderForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const btn = $("submitBtn"), out = $("result");
    btn.disabled = true;
    const order = {
      trader: state.me, symbol: state.sym, side: state.side, type: $("otype").value,
      price: Number($("price").value), qty: Number($("qty").value),
    };
    const { status, body } = await api("/api/orders", { method: "POST", body: JSON.stringify(order) });
    btn.disabled = false;
    if (status === 401) { signOut(); $("joinErr").textContent = "Your session expired. Claim a name again."; return; }
    if (!body) { out.className = "result bad"; out.textContent = status ? `Server error (HTTP ${status})` : "Can't reach the exchange. Retrying in the background."; return; }
    if (body.stage === "risk") {
      out.className = "result bad";
      out.textContent = `Risk rejected (${body.rule}): ${body.reason}`;
    } else if (body.error) {
      out.className = "result bad"; out.textContent = body.error;
    } else {
      const fills = (body.trades || []).length;
      const us = (body.engine_ns / 1000).toFixed(1);
      out.className = "result " + (body.status === "filled" ? "ok" : body.status === "resting" || body.status === "partial" ? "warn" : "bad");
      out.textContent = `#${body.id} ${body.status}: filled ${body.filled}, resting ${body.remaining}, ${fills} trade${fills === 1 ? "" : "s"} in ${us} µs${body.reason ? " · " + body.reason : ""}`;
    }
    refreshMarket(); loadMine();
  });

  async function cancelOrder(id) {
    const { status, body } = await api(`/api/orders/${id}?trader=${encodeURIComponent(state.me)}`, { method: "DELETE" });
    if (status === 401) { signOut(); return; }
    $("result").className = "result " + (body?.ok ? "warn" : "bad");
    $("result").textContent = body?.ok ? `#${id} cancelled` : `#${id}: ${body?.reason || "cancel failed"}`;
    loadMine(); loadBook();
  }

  async function loadMine() {
    if (!state.me) return;
    const [{ body: orders }, { body: pos }] = await Promise.all([
      api(`/api/orders?trader=${encodeURIComponent(state.me)}&limit=25`),
      api(`/api/positions?trader=${encodeURIComponent(state.me)}`),
    ]);
    if (Array.isArray(pos)) {
      const pnl = pos.reduce((a, p) => a + p.pnl, 0);
      const parts = pos.filter((p) => p.shares).map((p) => `${p.symbol} ${p.shares > 0 ? "+" : ""}${p.shares}`);
      $("myPnl").innerHTML = pos.length ? `PnL <span class="${pnl >= 0 ? "up" : "down"}">${signed(pnl)}</span>${parts.length ? " · " + esc(parts.join(" ")) : ""}` : "";
    }
    if (!Array.isArray(orders) || !orders.length) {
      $("mine").innerHTML = `<p class="muted empty">No orders yet. Click a price in the book to fill the ticket.</p>`;
      return;
    }
    $("mine").innerHTML = `<table><thead><tr><th>#</th><th>Sym</th><th>Side</th><th>Px</th><th>Fill</th><th>Status</th><th></th></tr></thead><tbody>${
      orders.map((o) => `<tr><td>${o.id}</td><td>${esc(o.symbol)}</td><td class="${o.side === "B" ? "up" : "down"}">${o.side === "B" ? "BUY" : "SELL"} <span class="tag">${TYPES[o.type]}</span></td><td>${o.type === "M" ? "mkt" : money(o.price)}</td><td>${o.filled}/${o.qty}</td><td class="st-${esc(o.status)}" title="${esc(o.reason || "")}">${esc(o.status)}</td><td>${o.status === "resting" || o.status === "partial" ? `<button class="x" data-id="${o.id}" aria-label="Cancel order ${o.id}" title="Cancel">✕</button>` : ""}</td></tr>`).join("")
    }</tbody></table>`;
    $("mine").querySelectorAll(".x").forEach((b) => b.addEventListener("click", () => cancelOrder(b.dataset.id)));
  }

  // ---------- leaderboard / engine / risk ----------
  async function loadBoard() {
    const { body } = await api("/api/leaderboard?limit=10");
    if (!Array.isArray(body)) return;
    $("board").innerHTML = body.map((r) => `<tr class="${r.trader === state.me ? "me" : ""}"><td>${r.rank}</td><td>${esc(r.trader)} ${r.kind === "bot" ? '<span class="tag">bot</span>' : ""}</td><td class="${r.pnl >= 0 ? "up" : "down"}">${signed(r.pnl)}</td><td>${r.fills}</td></tr>`).join("");
  }

  async function loadStats() {
    const { body } = await api("/api/stats");
    if (!body?.engine) return;
    const e = body.engine, l = body.latency || {};
    const cell = (v, k) => `<div class="stat"><b>${v}</b><span>${k}</span></div>`;
    const num = (n) => `<span class="count" data-to="${n}">${Number(n).toLocaleString()}</span>`;
    $("engineStats").innerHTML =
      cell(l.p50_ns ? (l.p50_ns / 1000).toFixed(1) + " µs" : "--", "p50 engine time") +
      cell(l.p99_ns ? (l.p99_ns / 1000).toFixed(1) + " µs" : "--", "p99 engine time") +
      cell(num(e.resting), "resting orders") +
      cell(num(e.orders), "orders matched") +
      cell(num(e.trades), "trades printed") +
      cell(num(e.cancels), "cancels");
    countUp();
    const up = body.uptime_s;
    $("uptime").textContent = `up ${up > 3600 ? Math.floor(up / 3600) + "h " : ""}${Math.floor(up % 3600 / 60)}m · ${body.replayed_on_start} orders recovered at boot`;
    const r = await api("/api/risk");
    const recent = r.body?.recent || [];
    if (recent.length) {
      $("risk").innerHTML = recent.slice(0, 5).map((x) => `<div class="r"><span>${esc(x.trader)} ${x.side === "B" ? "buy" : "sell"} ${x.qty} ${esc(x.symbol)}</span><code>${esc(x.rule)}</code></div>`).join("");
    }
  }

  // Number ticker: animate each stat from its previous value.
  const shown = {};
  function countUp() {
    const reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    document.querySelectorAll(".count").forEach((el, i) => {
      const to = Number(el.dataset.to), from = shown[i] ?? to;
      shown[i] = to;
      if (reduce || from === to) { el.textContent = to.toLocaleString(); return; }
      const t0 = performance.now();
      const step = (t) => {
        const k = Math.min(1, (t - t0) / 600);
        el.textContent = Math.round(from + (to - from) * (1 - Math.pow(1 - k, 3))).toLocaleString();
        if (k < 1) requestAnimationFrame(step);
      };
      requestAnimationFrame(step);
    });
  }

  // ---------- live feed ----------
  let pending = null;
  function refreshMarket() {
    if (pending) return;
    pending = setTimeout(() => { pending = null; loadBook(); loadTrades(); loadSummary(); }, 250);
  }

  // Vercel's proxy buffers long-lived responses, so the live feed connects to the
  // backend directly when the page is served from somewhere else. Polling covers gaps.
  function streamUrl() {
    const meta = document.querySelector('meta[name="bourse-backend"]');
    const backend = meta && meta.content;
    if (backend && location.hostname.endsWith(".vercel.app")) return backend + "/api/stream";
    return "/api/stream";
  }

  function connect() {
    const es = new EventSource(streamUrl());
    es.onopen = () => { $("live").classList.add("on"); $("liveText").textContent = "live"; };
    es.onerror = () => { $("live").classList.remove("on"); $("liveText").textContent = "polling"; };
    es.onmessage = (m) => {
      let ev; try { ev = JSON.parse(m.data); } catch (_) { return; }
      if (ev.t === "trade" && ev.sym === state.sym) refreshMarket();
      if ((ev.t === "order" || ev.t === "cancel") && ev.symbol === state.sym) refreshMarket();
      if (state.me && (ev.buyer === state.me || ev.seller === state.me)) loadMine();
    };
  }

  let resizeT = null;
  window.addEventListener("resize", () => { clearTimeout(resizeT); resizeT = setTimeout(loadCandles, 150); });
  showSignedIn();
  selectSymbol(state.sym);
  loadBoard(); loadStats(); loadMine();
  connect();
  // Poll only while the tab is visible; catch up at once when it comes back.
  const every = (fn, ms) => setInterval(() => { if (!document.hidden) fn(); }, ms);
  every(loadSummary, 3000);
  every(loadBook, 2000);
  every(loadCandles, 5000);
  every(loadBoard, 4000);
  every(loadStats, 5000);
  every(loadMine, 6000);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) { loadSummary(); loadBook(); loadTrades(); loadCandles(); loadBoard(); loadStats(); loadMine(); }
  });
})();
