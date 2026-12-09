#!/usr/bin/env python3
"""Fake CouchDB for podcasts e2e scenarios that need sync against a
server-side history (17-new-page-cold.sh): the e2e build points
COUCH_URL at http://127.0.0.1:5984 (build.gradle.kts, -Papp.e2e=true), and
`adb reverse tcp:5984 tcp:PORT` lands every request here.

Serves the `_all_docs` snapshot coldstart-seed.py wrote
(<seed>/fixture/couch/all_docs.json: the sub: and ep: docs shaped like the
real podcasts-sync db — see its PROFILE=real notes), answers GET <db>/<id>
from the same set (404 when missing, like CouchDB), commits every PUT /
POST _bulk_docs in memory with a CouchDB-shaped 201, and appends every
telemetry doc it receives (crash, anr, app_open, ... — anything with a
`session` field) to EVENTS_LOG as JSON lines: that is where an e2e run's
telemetry lands instead of the real db.

Usage: couch-fixture.py ALL_DOCS_JSON PORT EVENTS_LOG
"""
import json
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import unquote, urlparse

DOCS_PATH, PORT, EVENTS_LOG = sys.argv[1], int(sys.argv[2]), sys.argv[3]
with open(DOCS_PATH) as f:
    docs = json.load(f)
by_id = {d["_id"]: dict(d) for d in docs}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _send(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _path_parts(self):
        return unquote(urlparse(self.path).path).strip("/").split("/")

    def _record(self, body):
        try:
            doc = json.loads(body) if body else None
        except ValueError:
            return
        if isinstance(doc, dict) and "session" in doc:
            with open(EVENTS_LOG, "a") as f:
                f.write(json.dumps(doc) + "\n")

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def do_GET(self):
        path = urlparse(self.path).path
        if path.endswith("_all_docs"):
            rows = [
                {"id": i, "key": i, "value": {"rev": d.get("_rev", "1-x")}, "doc": d}
                for i, d in by_id.items()
            ]
            return self._send(200, {"total_rows": len(rows), "offset": 0, "rows": rows})
        if path.endswith("_fixture_dump"):
            # Test-only: everything the fixture holds, so a scenario can
            # assert a WRITE landed (e.g. an ep doc's starred flag) without
            # knowing CouchDB's transport encoding.
            return self._send(200, {"docs": list(by_id.values())})
        if path.endswith("_changes"):
            return self._send(200, {"results": [], "last_seq": "0", "pending": 0})
        parts = self._path_parts()
        if len(parts) >= 2:
            doc = by_id.get(parts[1])
            if doc is not None:
                return self._send(200, doc)
            return self._send(404, {"error": "not_found", "reason": "missing"})
        return self._send(200, {"db_name": parts[-1] if parts else "", "doc_count": len(by_id)})

    def do_PUT(self):
        body = self._body()
        self._record(body)
        parts = self._path_parts()
        if len(parts) >= 2:
            try:
                doc = json.loads(body)
            except ValueError:
                doc = {}
            doc["_id"] = parts[1]
            by_id[parts[1]] = doc
            return self._send(201, {"ok": True, "id": parts[1], "rev": "2-x"})
        return self._send(201, {"ok": True})  # ensureDb (PUT /<db>)

    def do_POST(self):
        body = self._body()
        self._record(body)
        if urlparse(self.path).path.endswith("_bulk_docs"):
            try:
                results = [
                    {"ok": True, "id": d.get("_id"), "rev": "1-x"}
                    for d in json.loads(body).get("docs", [])
                ]
            except (ValueError, AttributeError):
                results = []
            return self._send(201, results)
        if urlparse(self.path).path.endswith("_all_docs"):
            return self.do_GET()  # keys + include_docs
        return self._send(200, {})


if __name__ == "__main__":
    HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
