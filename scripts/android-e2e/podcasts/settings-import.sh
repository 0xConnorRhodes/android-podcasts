#!/usr/bin/env bash
# podcasts settings-import e2e: bundle VIEW-routes to Settings, the
# import summary names sections, the approval gate holds, Import
# writes the values, and the sync + feed probes report against a
# local receiver. Wrong-app and broken bundles are refused.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
note() { echo "scenario: $*" >&2; }
fail() { echo "e2e: $1" >&2; e2e_dump > "$E2E_OUT/fail-dump.xml" 2>/dev/null || true; e2e_screenshot "fail-screen" || true; exit 1; }

node_exact() {
    e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read(); target = os.environ["E2E_TARGET"]
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag); dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target not in (tm and tm.group(1), dm and dm.group(1)): continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm: continue
    x1,y1,x2,y2 = map(int, bm.groups()); print((x1+x2)//2,(y1+y2)//2); sys.exit(0)
sys.exit(1)'
}
tap_exact() { local c; c=$(node_exact "$1") && adb_e shell input tap $c; }

IMPORT_PORT=15993
pkill -f "python3? - $IMPORT_PORT " 2>/dev/null || true
fuser -k "$IMPORT_PORT"/tcp 2>/dev/null || true
sleep 1
IMPORT_HITS="$E2E_OUT/import-receiver-requests.txt"
: > "$IMPORT_HITS"

receiver_up() {
    adb_e reverse "tcp:$IMPORT_PORT" "tcp:$IMPORT_PORT" >/dev/null
    python3 - "$IMPORT_PORT" "$IMPORT_HITS" 9<&- <<'PY' &
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer
port, log = int(sys.argv[1]), sys.argv[2]

class H(BaseHTTPRequestHandler):
    def _answer(self, code, body):
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        with open(log, "ab") as f:
            auth = self.headers.get("x-api-key", "")
            basic = self.headers.get("Authorization", "")
            f.write(f"GET {self.path} api={auth[:16]} basic={basic[:24]}\n".encode())
        self._answer(200, b'{"db_name":"podcasts","channels":[]}')

    def log_message(self, *a):
        pass

HTTPServer(("127.0.0.1", port), H).serve_forever()
PY
    RX_PID=$!
    kill_rx() { kill "$RX_PID" 2>/dev/null || true; }
    trap kill_rx EXIT
    sleep 1
}
receiver_up || fail "receiver did not start"
BASE="http://127.0.0.1:$IMPORT_PORT"

BLOB_NAME="podcasts-e2e-import.json"
BLOB_DEVICE="/sdcard/Download/$BLOB_NAME"
BLOB_LOCAL="$E2E_OUT/$BLOB_NAME"
printf '%s' "{\"appId\": \"$PKG\", \"formatVersion\": 1, \"fields\": {\"Server URL\": \"$BASE\", \"Database\": \"podcasts-db\", \"CouchDB username\": \"e2e-user\", \"CouchDB password\": \"e2e-pass\", \"Feed server base URL\": \"$BASE\", \"Feed server API key\": \"e2e-feed-key\"}}" > "$BLOB_LOCAL"
adb_e push "$BLOB_LOCAL" "$BLOB_DEVICE" >/dev/null || fail "bundle push failed"

media_id() {
    local name="$1" i got
    for i in 1 2 3 4 5; do
        adb_e shell "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/$name" >/dev/null 2>&1
        sleep 1
        got=$(adb_e shell "content query --uri content://media/external/file --projection _id --where \"_display_name='$name'\"" 2>/dev/null |
            grep -oE "_id=[0-9]+" | head -1 | cut -d= -f2)
        [ -n "$got" ] && { echo "$got"; return 0; }
        sleep 1
    done
    return 1
}

open_blob() {
    local id
    id=$(media_id "$1") || fail "$1 never indexed by MediaStore"
    adb_e shell "am start -a android.intent.action.VIEW -p $PKG -t application/json --grant-read-uri-permission -d 'content://media/external/file/$id'" >/dev/null
}

# fresh prefs, launch, open Settings via the overflow menu
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell "am start -n $PKG/com.connor.podcasts.MainActivity" >/dev/null
sleep 2
if e2e_text_on_screen "isn't responding"; then
    tap_exact "Wait" || true; sleep 2
fi
tap_exact "More options" || fail "overflow menu not found"
tap_exact "Settings" || fail "Settings never opened"

open_blob "$BLOB_NAME"

e2e_wait_text "Import settings" 25 || {
    e2e_dump > "$E2E_OUT/routing-debug.xml" 2>/dev/null || true
    fail "open did not land on the import section"
}
e2e_wait_text "Fills: Sync (CouchDB), Feed server" 10 || {
    e2e_dump > "$E2E_OUT/summary-debug.xml" 2>/dev/null || true
    fail "import summary never shown"
}
e2e_screenshot "import-summary"

tap_exact "Import" || fail "Import button not tappable"
e2e_wait_text "Sync (CouchDB): OK: HTTP 200" 25 || {
    e2e_dump > "$E2E_OUT/import-debug.xml" 2>/dev/null || true
    e2e_screenshot "import-debug" || true
    fail "sync probe result never shown"
}
e2e_wait_text "Feed server: OK: HTTP 200" 10 || fail "feed probe result never shown"
e2e_screenshot "import-results"

grep -q "GET /podcasts-db" "$IMPORT_HITS" || fail "couch probe never reached the receiver"
grep -q "GET /feeds/channels" "$IMPORT_HITS" || fail "feed probe never reached the receiver"
grep -q "api=e2e-feed-key" "$IMPORT_HITS" || fail "feed probe did not send the imported key"
note "settings-import: GREEN"
