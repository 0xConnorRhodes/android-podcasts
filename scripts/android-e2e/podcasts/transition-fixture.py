#!/usr/bin/env python3
"""Test media library + local sync server for the podcasts device e2e
(podcasts e2etest build type; scripts/android-e2e/podcasts/
89-transition-focus-stop.sh).

The e2etest APK's sync is configured (through the app's own settings
store, via the test command receiver) to talk to
http://127.0.0.1:5999/podcasts-sync-test — loopback, reached over
`adb reverse tcp:5999 tcp:5999`, so this process on the host is the
only server the app can reach. It

  - serves the synthesized test library under /fixture/: an RSS feed plus
    N tone episodes of a known duration (continuous tone — the app's skip-
    silence never drops it), so an episode transition happens on demand and
    nothing real is ever played;
  - IS the sync database: a small in-memory CouchDB-shaped fake that
    enforces the documented doc-id contract (every _id starts with
    sub:/ep:/player:, the same rule the production validator applies),
    starts empty, and answers _all_docs (GET and POST with keys),
    GET/PUT <db>/<id>, and POST _bulk_docs with CouchDB-shaped bodies;
  - injects the incident's network conditions on demand through
    OUT/control.json (see `write-control`): delay_ms on every sync write,
    fail_ratio of sync writes answered 503, down=1 answering 503 at once;
  - records what crossed: OUT/requests.jsonl (method, path, status, how
    long, what was injected) and OUT/player_puts.jsonl (every player:state
    body the app pushed, so a scenario can hand back the device's own doc
    with another device's current pointer). Diagnostics events are NOT
    recorded here: the app appends them to its own events file on the
    device, and the scenario streams that file into OUT/telemetry.jsonl
    (the same docs this proxy's telemetry stream used to hold), so the
    `telemetry` / `wait-telemetry` readers work unchanged.
  - carries one test-only write endpoint, POST /_fixture/player-doc: a
    scenario hands it a JSON body which is stored as the player: doc, the
    same thing another device's client push would do.

Usage:
  transition-fixture.py serve OUT_DIR [options]
      --port 5999  --episodes 5  --episode-sec 50
      --sync-db podcasts-sync-test
  transition-fixture.py write-control OUT_DIR [delay_ms=N] [fail_ratio=F] [down=0|1]
  transition-fixture.py telemetry OUT_DIR [--session S] [--since ISO] [--types a,b] [--json]
      one line per diagnostics event: `ts type key=value ...` (or the raw doc)
  transition-fixture.py last-player-doc OUT_DIR
      the newest player:state body the device pushed (JSON), exit 1 if none
  transition-fixture.py wait-telemetry OUT_DIR --type T [--field k=v] [--count N] [--timeout S]
                                     [--since ISO]   (field values compare case-insensitively:
                                      playWhenReady=false, suppression=NONE)
      block until N diagnostics events of type T (optionally with payload
      field k equal to v) exist; prints the matching events; exit 1 on timeout
"""
import argparse
import json
import math
import os
import random
import struct
import sys
import threading
import time
import wave
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, urlparse

CONTROL = "control.json"
REQUESTS = "requests.jsonl"
TELEMETRY = "telemetry.jsonl"
PLAYER_PUTS = "player_puts.jsonl"
FIXTURE = "fixture"
VALID_PREFIXES = ("sub:", "ep:", "player:")

_lock = threading.Lock()


def now_iso():
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def append_jsonl(path, obj):
    with _lock:
        with open(path, "a") as f:
            f.write(json.dumps(obj) + "\n")


def read_control(out):
    try:
        with open(os.path.join(out, CONTROL)) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


# ---------------------------------------------------------------- library

def write_episode(path, seconds, index):
    """A continuous two-tone episode: 220+40*i Hz with a slow beat, well
    above the skip-silence threshold for its whole length."""
    rate = 22050
    f1 = 220.0 + 40.0 * index
    f2 = f1 * 1.5
    frames = bytearray()
    two_pi = 2.0 * math.pi
    for n in range(rate * seconds):
        t = n / rate
        beat = 0.6 + 0.4 * math.sin(two_pi * 2.0 * t)
        v = 7000.0 * beat * (0.7 * math.sin(two_pi * f1 * t) + 0.3 * math.sin(two_pi * f2 * t))
        frames += struct.pack("<h", int(v))
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(bytes(frames))
    return rate * seconds * 2


def write_feed(out, base_url, episodes, seconds):
    items = []
    for i in range(1, episodes + 1):
        size = 44 + 22050 * seconds * 2
        items.append(f"""  <item>
    <title>Transition Episode {i}</title>
    <guid isPermaLink="false">e2e-trans-{i}</guid>
    <pubDate>Mon, 0{i % 9 + 1} Jan 2025 0{i % 9 + 1}:00:00 GMT</pubDate>
    <itunes:duration>{seconds}</itunes:duration>
    <description>E2E transition fixture episode {i}: a {seconds} s tone.</description>
    <enclosure url="{base_url}/fixture/ep{i}.wav" type="audio/wav" length="{size}"/>
  </item>""")
    xml = f"""<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Transition Fixture</title>
  <link>{base_url}/fixture/feed.xml</link>
  <description>Synthesized episodes for the podcasts device e2e.</description>
{chr(10).join(items)}
</channel>
</rss>
"""
    with open(os.path.join(out, FIXTURE, "feed.xml"), "w") as f:
        f.write(xml)


# ------------------------------------------------------------- sync store

class SyncStore:
    """The in-memory sync database: CouchDB-shaped answers, the documented
    doc-id contract, per-write revs, and a mutex around every mutation."""

    def __init__(self, db_name):
        self.db_name = db_name
        self.docs = {}
        self.revs = {}
        self.lock = threading.Lock()

    def _next_rev(self, doc_id):
        n = self.revs.get(doc_id, 0) + 1
        self.revs[doc_id] = n
        return f"{n}-e2e"

    def _valid_id(self, doc_id):
        return isinstance(doc_id, str) and doc_id.startswith(VALID_PREFIXES)

    def all_docs(self):
        with self.lock:
            rows = [
                {"id": i, "key": i, "value": {"rev": self.revs.get(i, "1-e2e")}, "doc": d}
                for i, d in self.docs.items()
            ]
        return {"total_rows": len(rows), "offset": 0, "rows": rows}

    def all_docs_by_keys(self, keys):
        with self.lock:
            rows = [
                {"id": i, "key": i, "value": {"rev": self.revs.get(i, "1-e2e")}, "doc": d}
                for i, d in self.docs.items() if i in set(keys)
            ]
        return {"total_rows": len(rows), "offset": 0, "rows": rows}

    def get(self, doc_id):
        with self.lock:
            d = self.docs.get(doc_id)
        return dict(d) if d is not None else None

    def rev_of(self, doc_id):
        with self.lock:
            return self.revs.get(doc_id)

    def put(self, doc_id, body):
        if not self._valid_id(doc_id):
            return 403, {"error": "forbidden",
                         "reason": "doc id must start with sub:/ep:/player:"}
        doc = dict(body or {})
        doc["_id"] = doc_id
        with self.lock:
            old = self.docs.get(doc_id)
            if old is not None and doc.get("_rev") not in (None, old.get("_rev")):
                return 409, {"error": "conflict", "reason": "document update conflict"}
            rev = self._next_rev(doc_id)
            doc["_rev"] = rev
            self.docs[doc_id] = doc
        return 201, {"ok": True, "id": doc_id, "rev": rev}

    def bulk(self, docs):
        results = []
        for d in docs:
            doc_id = d.get("_id")
            if not self._valid_id(doc_id):
                results.append({"id": doc_id, "error": "forbidden",
                                "reason": "doc id must start with sub:/ep:/player:"})
                continue
            code, _ = self.put(doc_id, d)
            if code == 201:
                results.append({"ok": True, "id": doc_id, "rev": self.revs.get(doc_id, "1-e2e")})
            else:
                results.append({"id": doc_id, "error": "conflict" if code == 409 else "forbidden"})
        return results

    def put_fixture_player_doc(self, body):
        """Test-only write path: store a handed-over player: doc (what another
        device's client push would do), bypassing nothing but the transport."""
        doc = dict(body or {})
        doc["_id"] = "player:state"
        doc.pop("_rev", None)
        with self.lock:
            rev = self._next_rev("player:state")
            doc["_rev"] = rev
            self.docs["player:state"] = doc
        return 201, {"ok": True, "id": "player:state", "rev": rev}


# ----------------------------------------------------------------- server

class Handler(BaseHTTPRequestHandler):
    # HTTP/1.0 semantics: one request per connection, Content-Length on
    # every response. Same as the `python -m http.server` the other
    # scenarios stream through adb reverse; ExoPlayer's keep-alive reuse
    # over the reverse tunnel stalled at ~100 KB buffered with a 1.1
    # server (first device run, 2026-12-03).
    protocol_version = "HTTP/1.0"
    out = None
    args = None
    store = None

    def log_message(self, *a):
        pass

    def _send(self, code, body=b"", ctype="application/json", extra=None):
        if isinstance(body, (dict, list)):
            body = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def _log(self, method, path, status, duration_ms, nbytes, injected=None, **extra):
        rec = {"ts": now_iso(), "method": method, "path": path, "status": status,
               "duration_ms": duration_ms, "bytes": nbytes, "injected": injected}
        rec.update(extra)
        append_jsonl(os.path.join(self.out, REQUESTS), rec)

    def _fixture(self, method):
        path = unquote(urlparse(self.path).path)
        full = os.path.normpath(os.path.join(self.out, path.lstrip("/")))
        if not full.startswith(os.path.join(self.out, FIXTURE)) or not os.path.isfile(full):
            return self._send(404, b"not found", "text/plain")
        size = os.path.getsize(full)
        ctype = "audio/wav" if full.endswith(".wav") else "application/xml"
        rng = self.headers.get("Range")
        start, end = 0, size - 1
        status = 200
        if rng and rng.startswith("bytes="):
            spec = rng[6:].split(",")[0].strip()
            s, _, e = spec.partition("-")
            if s:
                start = int(s)
                end = int(e) if e else size - 1
            elif e:
                start = max(0, size - int(e))
            end = min(end, size - 1)
            status = 206
            if start > end:
                return self._send(416, b"", "text/plain", {"Content-Range": f"bytes */{size}"})
        with open(full, "rb") as f:
            f.seek(start)
            body = f.read(end - start + 1)
        extra = {"Accept-Ranges": "bytes"}
        if status == 206:
            extra["Content-Range"] = f"bytes {start}-{end}/{size}"
        self._send(status, body, ctype, extra)
        if method != "HEAD":
            self._log(method, path, status, 0, len(body))

    def _sync(self, method):
        args = self.args
        parsed = urlparse(self.path)
        path = parsed.path
        query = f"?{parsed.query}" if parsed.query else ""
        body = self._body() if method not in ("GET", "HEAD") else None
        ctl = read_control(self.out)
        is_sync = path.startswith("/" + args.sync_db)
        injected = None
        t0 = time.time()
        if ctl.get("down") and is_sync:
            self._send(503, b'{"error":"e2e_down"}')
            self._log(method, path, 503, int((time.time() - t0) * 1000), len(body or b""), "down")
            return
        if is_sync and method in ("PUT", "POST") and "_fixture" not in path:
            if ctl.get("delay_ms"):
                injected = "delay"
                time.sleep(int(ctl["delay_ms"]) / 1000.0)
            if ctl.get("fail_ratio") and random.random() < float(ctl["fail_ratio"]):
                self._send(503, b'{"error":"e2e_injected_failure"}')
                self._log(method, path, 503, int((time.time() - t0) * 1000), len(body or b""), "fail")
                return
        status, rbody = self._fake_couch(method, path, query, body)
        self._send(status, rbody)
        duration_ms = int((time.time() - t0) * 1000)
        self._log(method, path, status, duration_ms, len(body or b""), injected,
                  response_bytes=len(rbody or b""))
        # Evidence stream: every player:state push (to hand back as
        # "another device"). Diagnostics events stream from the device's
        # own events file instead (see the module docstring).
        if status < 300 and body and is_sync:
            try:
                doc = json.loads(body)
            except ValueError:
                doc = None
            if isinstance(doc, dict) and doc.get("type") == "player":
                rec = {"ts": now_iso(), "body": doc}
                append_jsonl(os.path.join(self.out, PLAYER_PUTS), rec)

    def _fake_couch(self, method, path, query, body):
        parts = unquote(path).strip("/").split("/")
        db = parts[0] if parts else ""
        if db != self.args.sync_db:
            return 404, {"error": "not_found", "reason": "unknown database"}
        if len(parts) == 1:
            if method == "PUT":
                return 201, {"ok": True}  # create database
            if method == "DELETE":
                with self.store.lock:
                    self.store.docs.clear()
                    self.store.revs.clear()
                return 200, {"ok": True}
            return 200, {"db_name": db, "doc_count": len(self.store.docs)}
        rest = parts[1:]
        if rest == ["_all_docs"]:
            if method == "POST":
                try:
                    keys = json.loads(body or b"{}").get("keys") or []
                except ValueError:
                    keys = []
                return 200, self.store.all_docs_by_keys(keys)
            return 200, self.store.all_docs()
        if rest == ["_bulk_docs"] and method == "POST":
            try:
                docs = json.loads(body or b"{}").get("docs", [])
            except ValueError:
                docs = []
            return 201, self.store.bulk(docs)
        doc_id = rest[0]
        if method == "GET":
            doc = self.store.get(doc_id)
            if doc is None:
                return 404, {"error": "not_found", "reason": "missing"}
            return 200, doc
        if method == "PUT":
            try:
                payload = json.loads(body) if body else {}
            except ValueError:
                payload = {}
            return self.store.put(doc_id, payload)
        if method == "DELETE":
            with self.store.lock:
                self.store.docs.pop(doc_id, None)
            return 200, {"ok": True}
        return 405, {"error": "method_not_allowed"}

    def _fixture_api(self, method):
        """Test-only endpoints, never reached by production code paths."""
        if method == "POST" and urlparse(self.path).path == "/_fixture/player-doc":
            try:
                body = json.loads(self._body() or b"{}")
            except ValueError:
                return self._send(400, {"error": "bad json"})
            code, resp = self.store.put_fixture_player_doc(body)
            return self._send(code, resp)
        return self._send(404, {"error": "not_found"})

    def _dispatch(self, method):
        path = urlparse(self.path).path
        if path.startswith("/fixture/"):
            return self._fixture(method)
        if path == "/health":
            return self._send(200, b'{"ok":true}')
        if path.startswith("/_fixture/"):
            return self._fixture_api(method)
        return self._sync(method)

    def do_GET(self):
        self._dispatch("GET")

    def do_HEAD(self):
        self._dispatch("HEAD")

    def do_PUT(self):
        self._dispatch("PUT")

    def do_POST(self):
        self._dispatch("POST")

    def do_DELETE(self):
        self._dispatch("DELETE")


def serve(args):
    os.makedirs(os.path.join(args.out, FIXTURE), exist_ok=True)
    for name in (REQUESTS, PLAYER_PUTS):
        p = os.path.join(args.out, name)
        if os.path.exists(p):
            os.remove(p)
    write_control(args, {"delay_ms": 0, "fail_ratio": 0.0, "down": 0})
    base = f"http://127.0.0.1:{args.port}"
    for i in range(1, args.episodes + 1):
        t0 = time.time()
        n = write_episode(os.path.join(args.out, FIXTURE, f"ep{i}.wav"), args.episode_sec, i)
        print(f"[fixture] ep{i}.wav: {n} bytes in {time.time() - t0:.1f}s", flush=True)
    write_feed(args.out, base, args.episodes, args.episode_sec)
    print(f"[fixture] feed.xml: {args.episodes} episodes x {args.episode_sec}s at {base}/fixture/feed.xml", flush=True)
    Handler.out = args.out
    Handler.args = args
    Handler.store = SyncStore(args.sync_db)
    httpd = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    httpd.daemon_threads = True
    print(f"[fixture] serving on {base} (sync={args.sync_db}, local in-memory store)", flush=True)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass


# --------------------------------------------------------------- commands

def write_control(args, values=None):
    if values is None:
        values = {}
        for kv in args.set:
            k, _, v = kv.partition("=")
            values[k] = json.loads(v)
    with open(os.path.join(args.out, CONTROL), "w") as f:
        json.dump(values, f)
    print(json.dumps(values))


def load_jsonl(out, name):
    p = os.path.join(out, name)
    if not os.path.exists(p):
        return []
    with open(p) as f:
        return [json.loads(line) for line in f if line.strip()]


def telemetry(args):
    docs = load_jsonl(args.out, TELEMETRY)
    types = set(args.types.split(",")) if args.types else None
    rows = [d for d in docs
            if (not args.session or d.get("session") == args.session)
            and (not args.since or d.get("ts", "") >= args.since)
            and (not types or d.get("type") in types)]
    rows.sort(key=lambda d: d.get("ts", ""))
    for d in rows:
        if args.json:
            print(json.dumps(d))
        else:
            payload = d.get("payload") if isinstance(d.get("payload"), dict) else {}
            fields = " ".join(f"{k}={v}" for k, v in payload.items())
            print(f"{d.get('ts', '')[11:23]} {d.get('type', ''):22} {fields}")
    return 0


def wait_telemetry(args):
    deadline = time.time() + args.timeout
    want_field = dict(kv.split("=", 1) for kv in args.field) if args.field else {}
    while True:
        docs = load_jsonl(args.out, TELEMETRY)
        rows = [d for d in docs
                if d.get("type") == args.type
                and (not getattr(args, "since", None) or d.get("ts", "") >= args.since)
                and all(str((d.get("payload") or {}).get(k)).lower() == v.lower()
                        for k, v in want_field.items())]
        if len(rows) >= args.count:
            for d in rows:
                print(json.dumps(d))
            return 0
        if time.time() >= deadline:
            print(f"timeout waiting for {args.count} x {args.type} {want_field} (have {len(rows)})", file=sys.stderr)
            return 1
        time.sleep(1.0)


def last_player_doc(args):
    puts = load_jsonl(args.out, PLAYER_PUTS)
    if not puts:
        print("no player:state push seen", file=sys.stderr)
        return 1
    print(json.dumps(puts[-1]["body"]))
    return 0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("serve")
    s.add_argument("out")
    s.add_argument("--port", type=int, default=5999)
    s.add_argument("--episodes", type=int, default=5)
    s.add_argument("--episode-sec", type=int, default=50)
    s.add_argument("--sync-db", default="podcasts-sync-test")

    w = sub.add_parser("write-control")
    w.add_argument("out")
    w.add_argument("set", nargs="*", help="key=json-value, e.g. delay_ms=25000 fail_ratio=0.4 down=0")

    t = sub.add_parser("telemetry")
    t.add_argument("out")
    t.add_argument("--session")
    t.add_argument("--since")
    t.add_argument("--types")
    t.add_argument("--json", action="store_true")

    q = sub.add_parser("wait-telemetry")
    q.add_argument("out")
    q.add_argument("--type", required=True)
    q.add_argument("--field", action="append", default=[], help="payload k=v (repeatable)")
    q.add_argument("--count", type=int, default=1)
    q.add_argument("--timeout", type=int, default=120)
    q.add_argument("--since", help="only events with ts >= this ISO instant")

    l = sub.add_parser("last-player-doc")
    l.add_argument("out")

    args = ap.parse_args()
    if args.cmd == "serve":
        serve(args)
    elif args.cmd == "write-control":
        write_control(args)
    elif args.cmd == "telemetry":
        sys.exit(telemetry(args))
    elif args.cmd == "wait-telemetry":
        sys.exit(wait_telemetry(args))
    elif args.cmd == "last-player-doc":
        sys.exit(last_player_doc(args))


if __name__ == "__main__":
    main()
