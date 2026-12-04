#!/usr/bin/env python3
"""Test media library + sync/telemetry proxy for the podcasts device e2e
(podcasts e2etest build type; scripts/android-e2e/podcasts/
89-transition-focus-stop.sh).

The e2etest APK talks to CouchDB at http://127.0.0.1:5999 (app/
build.gradle.kts) — loopback, reached over `adb reverse tcp:5999 tcp:5999`,
so this process on the host is the only server the app can reach. It

  - serves the synthesized test library under /fixture/: an RSS feed plus
    N tone episodes of a known duration (continuous tone — the app's skip-
    silence never drops it), so an episode transition happens on demand and
    nothing real is ever played;
  - proxies everything else to the real local CouchDB, where the app's
    test-named databases live (BuildConfig.SYNC_DB_NAME /
    TELEMETRY_DB_NAME): `podcasts-sync-test` (seeded with the production
    db's _design docs so the validator is the real one, and nothing else)
    and `podcasts-telemetry-test` (recreated empty on every serve);
  - injects the incident's network conditions on demand through
    OUT/control.json (see `write-control`): delay_ms on every sync write,
    fail_ratio of sync writes answered 503, down=1 answering 503 at once;
  - records what crossed: OUT/requests.jsonl (method, path, status, how
    long, what was injected), OUT/telemetry.jsonl (every telemetry doc the
    app posted — the run's evidence stream, no CouchDB query needed) and
    OUT/player_puts.jsonl (every player:state body the app pushed, so a
    scenario can hand back the device's own doc with another device's
    current pointer).

Production is never written: the app's build variant names the databases,
and this proxy would forward only to those names anyway. Reads the local
CouchDB admin password for the one-time database setup, from
COUCH_PASSWORD or /run/secrets/couchdb/adminPassword.

Usage:
  transition-fixture.py serve OUT_DIR [options]
      --port 5999  --episodes 5  --episode-sec 50  --couch http://127.0.0.1:5984
      --sync-db podcasts-sync-test  --telemetry-db podcasts-telemetry-test
      --design-from podcasts-sync   (the production db to copy _design/* from)
      --no-reset   keep the existing test databases (default: recreate both)
  transition-fixture.py write-control OUT_DIR [delay_ms=N] [fail_ratio=F] [down=0|1]
  transition-fixture.py telemetry OUT_DIR [--session S] [--since ISO] [--types a,b] [--json]
      one line per telemetry event: `ts type key=value ...` (or the raw doc)
  transition-fixture.py last-player-doc OUT_DIR
      the newest player:state body the device pushed (JSON), exit 1 if none
  transition-fixture.py wait-telemetry OUT_DIR --type T [--field k=v] [--count N] [--timeout S]
                                     [--since ISO]   (field values compare case-insensitively:
                                      playWhenReady=false, suppression=NONE)
      block until N telemetry events of type T (optionally with payload
      field k equal to v) exist; prints the matching events; exit 1 on timeout
"""
import argparse
import base64
import json
import math
import os
import random
import struct
import sys
import threading
import time
import urllib.error
import urllib.request
import wave
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, urlparse

CONTROL = "control.json"
REQUESTS = "requests.jsonl"
TELEMETRY = "telemetry.jsonl"
PLAYER_PUTS = "player_puts.jsonl"
FIXTURE = "fixture"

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


def couch_password():
    pw = os.environ.get("COUCH_PASSWORD", "")
    if pw:
        return pw
    try:
        with open("/run/secrets/couchdb/adminPassword") as f:
            return f.read().strip()
    except OSError:
        return ""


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


# ------------------------------------------------------------- couch setup

def couch(url, auth, method, path, body=None, ctype="application/json"):
    req = urllib.request.Request(url.rstrip("/") + path, data=body, method=method)
    req.add_header("Authorization", "Basic " + base64.b64encode(auth.encode()).decode())
    if body is not None:
        req.add_header("Content-Type", ctype)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()


def reset_databases(args, auth):
    url, sync, tel = args.couch, args.sync_db, args.telemetry_db
    for db in (sync, tel):
        couch(url, auth, "DELETE", "/" + db)  # 404 on a first run is fine
        status, _ = couch(url, auth, "PUT", "/" + db)
        print(f"[fixture] recreated /{db}: {status}", flush=True)
    # The production validator (doc-id prefixes) is part of the contract
    # under test; copy the design docs, nothing else.
    status, body = couch(url, auth, "GET", f"/{args.design_from}/_all_docs?startkey=%22_design/%22&endkey=%22_design0%22&include_docs=true")
    copied = 0
    if status == 200:
        for row in json.loads(body).get("rows", []):
            doc = row.get("doc")
            if not doc:
                continue
            doc.pop("_rev", None)
            s, _ = couch(url, auth, "PUT", f"/{sync}/{urllib.request.quote(doc['_id'], safe='')}",
                         json.dumps(doc).encode())
            copied += s in (200, 201, 202)
    print(f"[fixture] copied {copied} design doc(s) from {args.design_from} into {sync}", flush=True)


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

    def log_message(self, *a):
        pass

    def _send(self, code, body=b"", ctype="application/json", extra=None):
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

    def _proxy(self, method):
        args = self.args
        parsed = urlparse(self.path)
        path = parsed.path
        query = f"?{parsed.query}" if parsed.query else ""
        body = self._body() if method not in ("GET", "HEAD") else None
        ctl = read_control(self.out)
        is_sync = path.startswith("/" + args.sync_db)
        is_tel = path.startswith("/" + args.telemetry_db)
        injected = None
        t0 = time.time()
        if ctl.get("down"):
            self._send(503, b'{"error":"e2e_down"}')
            self._log(method, path, 503, int((time.time() - t0) * 1000), len(body or b""), "down")
            return
        if is_sync and method in ("PUT", "POST"):
            if ctl.get("delay_ms"):
                injected = "delay"
                time.sleep(int(ctl["delay_ms"]) / 1000.0)
            if ctl.get("fail_ratio") and random.random() < float(ctl["fail_ratio"]):
                self._send(503, b'{"error":"e2e_injected_failure"}')
                self._log(method, path, 503, int((time.time() - t0) * 1000), len(body or b""), "fail")
                return
        req = urllib.request.Request(self.args.couch.rstrip("/") + path + query, data=body, method=method)
        for h in ("Authorization", "Content-Type", "Accept", "If-Match", "If-None-Match"):
            if self.headers.get(h):
                req.add_header(h, self.headers[h])
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                status, rbody = r.status, r.read()
                ctype = r.headers.get("Content-Type", "application/json")
        except urllib.error.HTTPError as e:
            status, rbody = e.code, e.read()
            ctype = e.headers.get("Content-Type", "application/json") if e.headers else "application/json"
        except Exception as e:  # CouchDB down: say so to the app, log it here
            self._send(502, json.dumps({"error": str(e)}).encode())
            self._log(method, path, 502, int((time.time() - t0) * 1000), 0, injected)
            return
        self._send(status, rbody, ctype)
        duration_ms = int((time.time() - t0) * 1000)
        self._log(method, path, status, duration_ms, len(body or b""), injected,
                  response_bytes=len(rbody))
        # Evidence stream: everything the app posted to its telemetry db, and
        # every player:state push (to hand back as "another device").
        if status < 300 and body:
            try:
                doc = json.loads(body)
            except ValueError:
                doc = None
            if is_tel and doc is not None:
                docs = doc.get("docs", []) if isinstance(doc, dict) and "docs" in doc else [doc]
                for d in docs:
                    if isinstance(d, dict) and "type" in d:
                        d["_proxied_ts"] = now_iso()
                        append_jsonl(os.path.join(self.out, TELEMETRY), d)
            if is_sync and isinstance(doc, dict) and doc.get("type") == "player":
                rec = {"ts": now_iso(), "body": doc}
                append_jsonl(os.path.join(self.out, PLAYER_PUTS), rec)

    def _dispatch(self, method):
        path = urlparse(self.path).path
        if path.startswith("/fixture/"):
            return self._fixture(method)
        if path == "/health":
            return self._send(200, b'{"ok":true}')
        return self._proxy(method)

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
    for name in (REQUESTS, TELEMETRY, PLAYER_PUTS):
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
    auth = "connor:" + couch_password()
    if not args.no_reset:
        reset_databases(args, auth)
    Handler.out = args.out
    Handler.args = args
    httpd = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    httpd.daemon_threads = True
    print(f"[fixture] serving on {base} -> {args.couch} (sync={args.sync_db}, telemetry={args.telemetry_db})", flush=True)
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
    s.add_argument("--couch", default="http://127.0.0.1:5984")
    s.add_argument("--sync-db", default="podcasts-sync-test")
    s.add_argument("--telemetry-db", default="podcasts-telemetry-test")
    s.add_argument("--design-from", default="podcasts-sync")
    s.add_argument("--no-reset", action="store_true")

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
    status = {"serve": serve, "write-control": write_control, "telemetry": telemetry,
              "wait-telemetry": wait_telemetry, "last-player-doc": last_player_doc}[args.cmd](args)
    return status if isinstance(status, int) else 0  # sys.exit(non-int) prints it and exits 1


if __name__ == "__main__":
    sys.exit(main())
