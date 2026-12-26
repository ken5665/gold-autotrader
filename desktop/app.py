"""โซนทอง บนคอม: อ่านราคาจาก MT5 ในเครื่องแล้วแสดงในเบราว์เซอร์ (อ่านอย่างเดียว ไม่มีคำสั่งซื้อขาย)"""
import json, re, sys, threading, time, webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

try:
    import MetaTrader5 as mt5
except ImportError:
    sys.exit("ยังไม่ได้ติดตั้ง MetaTrader5: พิมพ์ pip install MetaTrader5 (ใช้ได้บน Windows เท่านั้น)")

HERE = Path(__file__).resolve().parent
FILES = {"/": ("index.html", "text/html"), "/index.html": ("index.html", "text/html"),
         "/engine.js": ("engine.js", "text/javascript")}
GOLD = re.compile(r"XAU|GOLD", re.I)
LOCK = threading.Lock()          # the MT5 library is not thread-safe
TICK = {}                        # symbol -> (tick time, local clock when it last changed)


class Problem(Exception):
    pass


def connect():
    if mt5.terminal_info() is None and not mt5.initialize():
        raise Problem("ต่อ MT5 ไม่ได้ เปิดโปรแกรม MT5 และล็อกอินก่อน")


def gold_symbols():
    names = [s.name for s in (mt5.symbols_get() or []) if GOLD.search(s.name)]
    if not names:
        raise Problem("ไม่พบสัญลักษณ์ทอง (XAUUSD / GOLD) ในบัญชีนี้")
    return sorted(names, key=lambda n: (not n.upper().startswith(("XAUUSD", "GOLD")), n))


def pick(wanted):
    names = gold_symbols()
    symbol = wanted if wanted in names else names[0]
    if not mt5.symbol_select(symbol, True):
        raise Problem(f"เปิดสัญลักษณ์ {symbol} ใน MT5 ไม่ได้")
    return symbol, names


def status(query):
    symbol, names = pick(query.get("symbol", ""))
    account = mt5.account_info()
    if account is None:
        raise Problem("MT5 ยังไม่ได้ล็อกอินบัญชี")
    return {"symbol": symbol, "symbols": names, "server": account.server, "demo": account.trade_mode == 0}


def bars(query):
    symbol, _ = pick(query.get("symbol", ""))
    try:
        n = max(1, min(100000, int(query.get("n", "500"))))
    except ValueError:
        raise Problem("จำนวนแท่งไม่ถูกต้อง")
    rates = mt5.copy_rates_from_pos(symbol, mt5.TIMEFRAME_M15, 0, n)
    while (rates is None or len(rates) == 0) and n > 1000:      # the terminal limits how far back it gives
        n //= 2
        rates = mt5.copy_rates_from_pos(symbol, mt5.TIMEFRAME_M15, 0, n)
    tick = mt5.symbol_info_tick(symbol)
    if rates is None or len(rates) == 0 or tick is None:
        raise Problem(f"MT5 ยังไม่มีราคา {symbol} ลองเปิดกราฟ M15 ใน MT5")
    now = time.monotonic()
    if TICK.get(symbol, (None,))[0] != tick.time_msc:
        TICK[symbol] = (tick.time_msc, now)
    return {"bars": [[int(r["time"]), float(r["open"]), float(r["high"]), float(r["low"]), float(r["close"])] for r in rates],
            "bid": tick.bid, "ask": tick.ask, "age": int(now - TICK[symbol][1])}


API = {"/api/status": status, "/api/bars": bars}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, code, body, kind):
        self.send_response(code)
        self.send_header("Content-Type", kind + "; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        # only this computer's own browser page may ask (blocks other websites pointing a name at 127.0.0.1)
        if self.headers.get("Host", "").split(":")[0] != "127.0.0.1":
            return self.reply(403, b"forbidden", "text/plain")
        url = urlparse(self.path)
        if url.path in API:
            query = {k: v[0] for k, v in parse_qs(url.query).items()}
            try:
                with LOCK:
                    connect()
                    out = API[url.path](query)
            except Problem as e:
                out = {"error": str(e)}
            return self.reply(200, json.dumps(out).encode(), "application/json")
        if url.path in FILES:
            name, kind = FILES[url.path]
            return self.reply(200, (HERE / name).read_bytes(), kind)
        self.reply(404, b"not found", "text/plain")


def main(port=8765, open_browser=True):
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    url = f"http://127.0.0.1:{port}/"
    print("โซนทองเปิดที่", url, "(ปิดหน้าต่างนี้ = ปิดโปรแกรม)")
    if open_browser:
        threading.Timer(1, webbrowser.open, [url]).start()
    server.serve_forever()


if __name__ == "__main__":
    main()
