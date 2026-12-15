"""Remote tuning server for Artemis Gill. Python 3 standard library only."""
import argparse
import hashlib
import ipaddress
import json
import os
import sys
import threading
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MAX_BODY = 1024 * 1024
CGNAT = ipaddress.ip_network("100.64.0.0/10")
lock = threading.Lock()


def is_allowed_ip(text):
    """True for private, loopback, link-local and CGNAT peers."""
    try:
        ip = ipaddress.ip_address(text.split("%")[0])
    except ValueError:
        return False
    if ip.version == 6 and ip.ipv4_mapped:
        ip = ip.ipv4_mapped
    if ip.is_private or ip.is_loopback or ip.is_link_local:
        return True
    return ip.version == 4 and ip in CGNAT


def default_dir():
    parent = Path(__file__).resolve().parents[3]
    if parent.exists():
        return parent / "artemis-research" / "tuning"
    return Path("tuning-data")


def append_line(path, obj):
    with lock, open(path, "a", encoding="utf-8", newline="\n") as f:
        f.write(json.dumps(obj, ensure_ascii=False) + "\n")
        f.flush()


def summary_ack(d):
    return "ack rev=%s ok=%s applied=%d rejected=%s" % (
        str(d.get("rev", ""))[:8], d.get("ok"),
        len(d.get("applied") or []), list((d.get("rejected") or {}).keys()))


def summary_stats(d):
    if "event" in d:
        return "EVENT %s code=%s" % (d["event"], d.get("code"))
    keys = ("rxFps", "renderFps", "netDropPct", "decodeMs", "rttMs", "bandwidthKBps")
    return "stats " + " ".join("%s=%s" % (k, d[k]) for k in keys if k in d)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    data_dir = Path(".")

    def log_message(self, fmt, *args):
        pass

    def reply(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        if code >= 400:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        self.wfile.write(body)

    def allowed(self):
        if is_allowed_ip(self.client_address[0]):
            return True
        self.reply(403, {"error": "forbidden"})
        return False

    def do_GET(self):
        try:
            if not self.allowed():
                return
            if self.path.split("?")[0] != "/tuning/config":
                return self.reply(404, {"error": "not found"})
            path = self.data_dir / "config.json"
            raw = path.read_bytes() if path.exists() else b""
            if not raw.strip():
                return self.reply(200, {"rev": ""})
            try:
                cfg = json.loads(raw.decode("utf-8"))
                if not isinstance(cfg, dict):
                    raise ValueError("config.json must be a JSON object")
            except ValueError as e:
                print("config.json error: %s" % e, file=sys.stderr, flush=True)
                return self.reply(500, {"error": "invalid config.json: %s" % e})
            cfg["rev"] = hashlib.sha1(raw).hexdigest()
            self.reply(200, cfg)
        except Exception as e:
            self.fail(e)

    def do_POST(self):
        try:
            if not self.allowed():
                return
            route = self.path.split("?")[0]
            if route not in ("/tuning/state", "/tuning/ack", "/tuning/stats"):
                return self.reply(404, {"error": "not found"})
            length = self.headers.get("Content-Length")
            if length is None:
                return self.reply(411, {"error": "Content-Length required"})
            try:
                length = int(length)
            except ValueError:
                length = -1
            if length < 0:
                return self.reply(400, {"error": "bad Content-Length"})
            if length > MAX_BODY:
                return self.reply(413, {"error": "body too large"})
            try:
                obj = json.loads(self.rfile.read(length).decode("utf-8"))
            except ValueError:
                return self.reply(400, {"error": "bad JSON"})
            if not isinstance(obj, dict):
                return self.reply(400, {"error": "body must be a JSON object"})
            if route == "/tuning/state":
                self.write_state(obj)
            else:
                obj["serverTime"] = datetime.now().astimezone().isoformat(timespec="milliseconds")
                obj["client"] = self.client_address[0]
                if route == "/tuning/ack":
                    append_line(self.data_dir / "events.jsonl", obj)
                    print(summary_ack(obj), flush=True)
                else:
                    append_line(self.data_dir / "stats.jsonl", obj)
                    print(summary_stats(obj), flush=True)
            self.reply(200, {"ok": True})
        except Exception as e:
            self.fail(e)

    def write_state(self, obj):
        path = self.data_dir / "state.json"
        tmp = self.data_dir / ("state.json.%d.tmp" % threading.get_ident())
        tmp.write_text(json.dumps(obj, indent=2, ensure_ascii=False), encoding="utf-8", newline="\n")
        os.replace(tmp, path)

    def fail(self, e):
        print("request error: %r" % e, file=sys.stderr, flush=True)
        try:
            self.reply(500, {"error": "server error"})
        except Exception:
            pass


def make_server(host, port, data_dir):
    data_dir = Path(data_dir)
    data_dir.mkdir(parents=True, exist_ok=True)
    handler = type("BoundHandler", (Handler,), {"data_dir": data_dir})
    return ThreadingHTTPServer((host, port), handler)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=47900)
    ap.add_argument("--dir", default=str(default_dir()))
    args = ap.parse_args()
    server = make_server(args.host, args.port, args.dir)
    print("listening on %s:%d, data dir %s" % (server.server_address[0], server.server_address[1],
                                               Path(args.dir).resolve()), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
