// เครื่องคำนวณโซน Order Block: ไม่มีส่วนที่แตะหน้าจอ ใช้ทดสอบแยกได้
const OB = (() => {
  const DEF = { rule: 'sd', swing: 20, disp: 1.5, rr: 2, spread: 0.3, life: 500, hold: 200, look: 10, buf: 0.1 };

  function decode(buf) {
    const b = new Uint8Array(buf);
    const enc = b[0] === 0xff && b[1] === 0xfe ? 'utf-16le' : b[0] === 0xfe && b[1] === 0xff ? 'utf-16be' : 'utf-8';
    return new TextDecoder(enc).decode(buf);
  }

  // รับไฟล์ Export Bars ของ MT5 และ CSV แบบ วันที่,เวลา,O,H,L,C
  function parse(text) {
    const rows = [];
    let bad = 0;
    for (const line of text.split(/\r?\n/)) {
      if (!line.trim()) continue;
      const f = line.split(/[\t,;]/).map(s => s.trim().replace(/^"|"$/g, ''));
      const d = /^(\d{4})[.\-\/](\d{1,2})[.\-\/](\d{1,2})(?:[ T](\d{1,2}):(\d{2}))?/.exec(f[0]);
      if (!d) { bad++; continue; }
      const tm = /^(\d{1,2}):(\d{2})/.exec(f[1] || '');
      const p = f.slice(tm ? 2 : 1, tm ? 6 : 5).map(Number);
      const t = Date.UTC(+d[1], d[2] - 1, +d[3], +(tm ? tm[1] : d[4] || 0), +(tm ? tm[2] : d[5] || 0));
      const [o, h, l, c] = p;
      if (p.length < 4 || !p.every(x => isFinite(x) && x > 0) || h < Math.max(o, c) || l > Math.min(o, c)) { bad++; continue; }
      rows.push({ t, o, h, l, c });
    }
    rows.sort((a, b) => a.t - b.t);
    return { bars: rows.filter((r, i) => !i || r.t !== rows[i - 1].t), bad };
  }

  function baseMinutes(bars) {
    const m = new Map();
    for (let i = 1; i < bars.length; i++) { const d = (bars[i].t - bars[i - 1].t) / 6e4; m.set(d, (m.get(d) || 0) + 1); }
    return [...m].sort((a, b) => b[1] - a[1])[0]?.[0] || 0;
  }

  function resample(bars, min) {
    const ms = min * 6e4, out = [];
    for (const b of bars) {
      const t = Math.floor(b.t / ms) * ms, x = out[out.length - 1];
      if (x && x.t === t) { x.h = Math.max(x.h, b.h); x.l = Math.min(x.l, b.l); x.c = b.c; }
      else out.push({ t, o: b.o, h: b.h, l: b.l, c: b.c });
    }
    return out;
  }

  function atr(b, n = 14) {
    const a = new Float64Array(b.length);
    for (let i = 0; i < b.length; i++) {
      const p = i ? b[i - 1].c : b[i].o, tr = Math.max(b[i].h, p) - Math.min(b[i].l, p);
      a[i] = i ? a[i - 1] + (tr - a[i - 1]) / Math.min(i + 1, n) : tr;
    }
    return a;
  }
  // ATR แบบแอพมือถือ: ค่าเฉลี่ย 14 แท่งก่อนหน้า ไม่รวมแท่งปัจจุบัน
  function atrBefore(b, n = 14) {
    const a = new Float64Array(b.length), tr = b.map((x, i) => i ? Math.max(x.h, b[i - 1].c) - Math.min(x.l, b[i - 1].c) : x.h - x.l);
    let s = 0;
    for (let i = 0; i < b.length; i++) { a[i] = Math.max(s / Math.max(1, Math.min(i, n)), 1e-9); s += tr[i]; if (i >= n) s -= tr[i - n]; }
    return a;
  }
  // แท่งยืนยัน (กฎเดียวกับ ZonePlans.confirmed ในแอพมือถือ)
  const confirmed = (p, x, z) => z.dir > 0 ? Math.min(x.l, p.l) <= z.top && x.c > z.top && x.c > x.o && x.c > p.h
    : Math.max(x.h, p.h) >= z.bot && x.c < z.bot && x.c < x.o && x.c < p.l;
  // ฐานก่อนวิ่งแรง 2 ATR ใน 3 แท่ง (กฎเดียวกับ ZoneScan.zones ในแอพมือถือ)
  function base(b, B, s) {
    const a = B[s], x = b[s], move = b[s + 2].c - x.o, body = Math.abs(x.c - x.o);
    if (Math.abs(move) < 2 * a || body < 0.8 * a || Math.sign(x.c - x.o) !== Math.sign(move)) return null;
    let j = s - 1; const q = [];
    while (j >= s - 3 && j >= 0 && Math.abs(b[j].c - b[j].o) <= 0.6 * a) q.push(b[j--]);
    if (!q.length) { q.push(b[s - 1]); j = s - 2; }
    const up = move > 0;
    let lo = Math.min(...q.map(c => up ? c.l : Math.min(c.o, c.c))), hi = Math.max(...q.map(c => up ? Math.max(c.o, c.c) : c.h));
    const w = Math.min(1.5 * a, Math.max(0.2 * a, hi - lo));
    if (up) hi = lo + w; else lo = hi - w;
    return { dir: up ? 1 : -1, k: j + 1, top: hi, bot: lo, move: Math.abs(move) / a };
  }

  function ema(b, n) {
    const e = new Float64Array(b.length), k = 2 / (n + 1);
    b.forEach((x, i) => { e[i] = i ? e[i - 1] + (x.c - e[i - 1]) * k : x.c; });
    return e;
  }

  // ถือจากแท่ง i: ถ้าแท่งเดียวโดนทั้ง stop และเป้า นับว่าโดน stop / แท่งที่เข้าไม่นับเป้า
  function walk(b, i, dir, entry, risk, P, end) {
    const stop = entry - dir * risk, tgt = entry + dir * risk * P.rr, cost = P.spread / risk;
    for (let j = i; j < end; j++) {
      const x = b[j];
      if (dir > 0 ? x.l <= stop : x.h >= stop) {
        const px = j > i ? (dir > 0 ? Math.min(stop, x.o) : Math.max(stop, x.o)) : stop;
        return { r: dir * (px - entry) / risk - cost, out: 'stop', j };
      }
      if (j > i && (dir > 0 ? x.h >= tgt : x.l <= tgt)) return { r: P.rr - cost, out: 'target', j };
      if (j - i >= P.hold) return { r: dir * (x.c - entry) / risk - cost, out: 'time', j };
    }
    return null;
  }

  function analyse(b, opt = {}) {
    const P = { ...DEF, ...opt }, n = b.length, closed = n - 1; // แท่งสุดท้ายถือว่ายังไม่ปิด
    const sd = P.rule === 'sd', A = sd ? atrBefore(b) : atr(b), E = ema(b, 200), zones = [], used = new Set();
    let live = [], next = 16;
    for (let i = Math.max(P.swing + 1, 30); i < n; i++) {
      const x = b[i];
      // 1) อัปเดตโซนที่มีอยู่แล้วก่อน จึงไม่มีโซนใดถูกแตะด้วยแท่งที่สร้างมันเอง
      live = live.filter(z => {
        if (z.touch < 0 && (z.dir > 0 ? x.l <= z.top : x.h >= z.bot)) {
          z.touch = i;
          if (!sd) {
          const near = z.dir > 0 ? z.top : z.bot, entry = z.dir > 0 ? Math.min(near, x.o) : Math.max(near, x.o);
          const risk = z.dir * (entry - z.stop);
          if (risk > 0.05 * A[i - 1]) {
            const w = walk(b, i, z.dir, entry, risk, P, closed);
            z.trade = { i, entry, risk, k: risk / A[i - 1], ...(w || { out: 'open', r: null, j: closed }) };
          }
          }
        }
        if (sd && i < closed && i - 1 > z.at && confirmed(b[i - 1], x, z)) {
          z.ready = i;
          if (!z.trade && i + 1 < n) { // เข้าที่ราคาเปิดของแท่งถัดไป
            const entry = b[i + 1].o, risk = z.dir * (entry - z.stop);
            if (risk > 0.05 * A[i]) z.trade = { i: i + 1, entry, risk, k: risk / A[i], ...(walk(b, i + 1, z.dir, entry, risk, P, closed) || { out: 'open', r: null, j: closed }) };
          }
        }
        const kill = sd ? 0.1 * A[i] : 0;
        if (i < closed && (z.dir > 0 ? x.c < z.bot - kill : x.c > z.top + kill)) { z.dead = i; z.state = 'broken'; return false; }
        if (i - z.at > P.life) { z.dead = i; z.state = 'expired'; return false; }
        return true;
      });
      if (i >= closed) break;
      // 2) หาโซนใหม่จากแท่งที่ปิดแล้วเท่านั้น
      if (sd) {
        const s = i - 2, z = s >= next && base(b, A, s);
        if (!z) continue;
        next = s + 3;
        const hit = live.filter(q => q.dir === z.dir && q.bot <= z.top && z.bot <= q.top);
        if (hit.some(q => q.move >= z.move)) continue; // ซ้อนกัน เก็บโซนที่แรงกว่า
        for (const q of hit) { q.state = 'replaced'; q.dead = i; }
        live = live.filter(q => !hit.includes(q));
        const q = { ...z, at: i, touch: -1, ready: -1, dead: -1, state: 'live', trend: z.dir * (x.c - E[i]) > 0, stop: z.dir > 0 ? z.bot - 0.2 * A[i] : z.top + 0.2 * A[i] };
        zones.push(q); live.push(q);
        continue;
      }
      let hi = -Infinity, lo = Infinity;
      for (let j = i - P.swing; j < i; j++) { if (b[j].h > hi) hi = b[j].h; if (b[j].l < lo) lo = b[j].l; }
      for (const dir of [1, -1]) {
        if (dir > 0 ? !(x.c > hi && x.c > x.o) : !(x.c < lo && x.c < x.o)) continue;
        let k = i - 1;
        while (k >= i - P.look && dir * (b[k].c - b[k].o) >= 0) k--;
        if (k < i - P.look || used.has(k * dir)) continue;
        const z = b[k], move = dir > 0 ? x.c - z.l : z.h - x.c;
        if (move < P.disp * A[k] || (dir > 0 ? x.c <= z.h : x.c >= z.l)) continue;
        if (z.h - z.l < 0.5 * A[i]) continue; // แคบกว่าครึ่ง ATR: สเปรดกินหมด
        if (live.some(q => q.dir === dir && Math.min(q.top, z.h) - Math.max(q.bot, z.l) > 0.5 * Math.min(z.h - z.l, q.top - q.bot))) continue;
        used.add(k * dir);
        const q = { dir, k, at: i, top: z.h, bot: z.l, touch: -1, dead: -1, state: 'live', move: move / A[k], trend: dir * (x.c - E[i]) > 0,
          stop: dir > 0 ? z.l - P.buf * A[i] : z.h + P.buf * A[i] };
        zones.push(q); live.push(q);
      }
    }
    for (const z of zones) if (z.state === 'live') z.state = z.touch < 0 ? 'fresh' : 'touched';
    const trades = zones.filter(z => z.trade && z.trade.out !== 'open').map(z => ({ ...z.trade, dir: z.dir, trend: z.trend, z })).sort((a, c) => a.i - c.i);
    return { b, P, A, E, zones, trades, stats: stat(trades), closed };
  }

  function stat(t) {
    const n = t.length, s = t.reduce((a, x) => a + x.r, 0), w = t.filter(x => x.out === 'target').length;
    const loss = -t.filter(x => x.r < 0).reduce((a, x) => a + x.r, 0), gain = t.filter(x => x.r > 0).reduce((a, x) => a + x.r, 0);
    let eq = 0, pk = 0, dd = 0, run = 0, streak = 0;
    for (const x of t) { eq += x.r; pk = Math.max(pk, eq); dd = Math.max(dd, pk - eq); run = x.r < 0 ? run + 1 : 0; streak = Math.max(streak, run); }
    return { n, win: n ? w / n : 0, avg: n ? s / n : 0, sum: s, pf: loss ? gain / loss : 0, dd, streak };
  }

  function rng(s) { return () => { s = s + 0x6d2b79f5 | 0; let t = Math.imul(s ^ s >>> 15, 1 | s); t = t + Math.imul(t ^ t >>> 7, 61 | t) ^ t; return ((t ^ t >>> 14) >>> 0) / 4294967296; }; }

  // เข้าสุ่มเวลา แต่จำนวนครั้ง ทิศ ระยะ stop (เทียบ ATR) และเป้าเท่ากับโซนจริง
  function random(res, runs = 300, seed = 7) {
    const { b, P, A, trades, closed } = res, R = rng(seed), out = [];
    const lo = 30, span = closed - P.hold - 2 - lo;
    if (!trades.length || span < 50) return null;
    for (let q = 0; q < runs; q++) {
      let s = 0, n = 0;
      for (const t of trades) {
        const i = lo + 1 + Math.floor(R() * span), w = walk(b, i, t.dir, b[i].o, t.k * A[i - 1], P, closed);
        if (w) { s += w.r; n++; }
      }
      out.push(s / n);
    }
    out.sort((a, c) => a - c);
    return { runs: out, mean: out.reduce((a, c) => a + c, 0) / runs, beat: out.filter(x => x < res.stats.avg).length / runs };
  }

  function verdict(res, rand) {
    const t = res.trades, h = t.length >> 1, a = stat(t.slice(0, h)), c = stat(t.slice(h)),
      se = t.length > 1 ? Math.sqrt(t.reduce((q, x) => q + (x.r - res.stats.avg) ** 2, 0) / (t.length - 1) / t.length) : 9;
    const checks = [
      ['มีตัวอย่างอย่างน้อย 100 ไม้', t.length >= 100, `${t.length} ไม้`],
      ['กำไรเฉลี่ยเป็นบวกชัดเจน เกินระดับบังเอิญ', res.stats.avg > 1.645 * se, `${sg(res.stats.avg)}R ±${(1.645 * se).toFixed(2)}`],
      ['ชนะการเข้าสุ่มอย่างน้อย 95%', !!rand && rand.beat >= 0.95, rand ? `ชนะ ${Math.round(rand.beat * 100)}%` : 'ข้อมูลไม่พอ'],
      ['เป็นบวกทั้งครึ่งแรกและครึ่งหลัง', h > 0 && a.avg > 0 && c.avg > 0, `${sg(a.avg)}R / ${sg(c.avg)}R`]
    ];
    return { checks, half: [a, c], state: t.length < 100 ? 'few' : checks.every(x => x[1]) ? 'pass' : 'fail' };
  }
  const sg = x => (x < 0 ? '−' : '+') + Math.abs(x).toFixed(2);

  // ราคาจำลองแบบเดินสุ่ม: ไม่มีรูปแบบซ่อนอยู่ ระบบที่ซื่อตรงจึงไม่ควร "ผ่าน" บ่อย
  function demo(seed = 11, days = 520) {
    const R = rng(seed), g = () => Math.sqrt(-2 * Math.log(R() || 1e-9)) * Math.cos(6.283185 * R()), out = [];
    let p = 3000, v = 1, t = Date.UTC(2024, 0, 1);
    for (let d = 0; d < days; t += 864e5) {
      const wd = new Date(t).getUTCDay(); if (wd === 0 || wd === 6) continue; d++;
      for (let m = 60; m < 1440; m += 15) {
        v = Math.exp(0.97 * Math.log(v) + 0.09 * g());
        const s = p * 0.00055 * v * (m >= 600 && m < 1200 ? 1.35 : 0.8), o = p;
        let h = p, l = p;
        for (let q = 0; q < 60; q++) { p += g() * s / 7.746; h = Math.max(h, p); l = Math.min(l, p); }
        const f = x => Math.round(x * 100) / 100;
        out.push({ t: t + m * 6e4, o: f(o), h: f(h), l: f(l), c: f(p) });
      }
    }
    return out;
  }
  return { DEF, decode, parse, baseMinutes, resample, analyse, stat, random, verdict, demo, sg };
})();
if (typeof module !== 'undefined') module.exports = OB;
