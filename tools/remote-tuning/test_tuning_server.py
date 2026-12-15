import hashlib
import http.client
import json
import sys
import tempfile
import threading
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import tuning_server as ts


class ServerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.server = ts.make_server("127.0.0.1", 0, self.dir)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.tmp.cleanup()

    def req(self, method, path, body=None, headers=None):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        c.request(method, path, body=body, headers=headers or {})
        r = c.getresponse()
        data = json.loads(r.read())
        ctype = r.getheader("Content-Type")
        c.close()
        self.assertEqual(ctype, "application/json; charset=utf-8")
        return r.status, data

    def post(self, path, obj):
        return self.req("POST", path, json.dumps(obj), {"Content-Type": "application/json"})

    def lines(self, name):
        text = (self.dir / name).read_text(encoding="utf-8")
        return [json.loads(x) for x in text.splitlines()]

    def test_missing_config(self):
        self.assertEqual(self.req("GET", "/tuning/config"), (200, {"rev": ""}))

    def test_blank_config(self):
        (self.dir / "config.json").write_text("  \n")
        self.assertEqual(self.req("GET", "/tuning/config"), (200, {"rev": ""}))

    def test_config_rev_changes(self):
        p = self.dir / "config.json"
        p.write_text('{"global": {"bitrate": 20000}, "rev": "old"}')
        code, a = self.req("GET", "/tuning/config")
        self.assertEqual(code, 200)
        self.assertEqual(a["rev"], hashlib.sha1(p.read_bytes()).hexdigest())
        self.assertEqual(a["global"], {"bitrate": 20000})
        p.write_text('{"global": {"bitrate": 30000}}')
        _, b = self.req("GET", "/tuning/config")
        self.assertNotEqual(a["rev"], b["rev"])

    def test_invalid_config(self):
        (self.dir / "config.json").write_text("{nope")
        code, data = self.req("GET", "/tuning/config")
        self.assertEqual(code, 500)
        self.assertIn("error", data)
        (self.dir / "config.json").write_text("[1]")
        self.assertEqual(self.req("GET", "/tuning/config")[0], 500)

    def test_state(self):
        self.assertEqual(self.post("/tuning/state", {"device": "tab"}), (200, {"ok": True}))
        self.assertEqual(json.loads((self.dir / "state.json").read_text()), {"device": "tab"})

    def test_ack_and_stats(self):
        self.post("/tuning/ack", {"rev": "abcdef123456", "ok": True, "applied": ["a"], "rejected": {"b": "x"}})
        self.post("/tuning/stats", {"rxFps": 60, "rttMs": 4})
        ack = self.lines("events.jsonl")[0]
        stats = self.lines("stats.jsonl")[0]
        for d in (ack, stats):
            self.assertIn("serverTime", d)
            self.assertEqual(d["client"], "127.0.0.1")
        self.assertEqual(ack["rev"], "abcdef123456")
        self.assertEqual(stats["rxFps"], 60)

    def test_too_large(self):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        c.putrequest("POST", "/tuning/stats")
        c.putheader("Content-Length", str(2 * 1024 * 1024))
        c.endheaders()
        self.assertEqual(c.getresponse().status, 413)
        c.close()

    def test_bad_json(self):
        self.assertEqual(self.req("POST", "/tuning/stats", "{bad")[0], 400)
        self.assertEqual(self.req("POST", "/tuning/stats", "[1]")[0], 400)

    def test_missing_length(self):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        c.putrequest("POST", "/tuning/stats")
        c.endheaders()
        self.assertEqual(c.getresponse().status, 411)
        c.close()

    def test_not_found(self):
        self.assertEqual(self.req("GET", "/nope")[0], 404)
        self.assertEqual(self.req("POST", "/tuning/nope", "{}")[0], 404)


class IpTest(unittest.TestCase):
    def test_ip(self):
        self.assertFalse(ts.is_allowed_ip("8.8.8.8"))
        for ip in ("192.168.0.5", "10.1.2.3", "100.64.1.1", "127.0.0.1", "::1", "::ffff:192.168.0.5", "169.254.1.1"):
            self.assertTrue(ts.is_allowed_ip(ip), ip)
        self.assertFalse(ts.is_allowed_ip("::ffff:8.8.8.8"))


if __name__ == "__main__":
    unittest.main()
