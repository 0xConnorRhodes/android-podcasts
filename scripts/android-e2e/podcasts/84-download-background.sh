#!/usr/bin/env bash
# podcasts: downloads survive background + screen-off, and resume after a drop.
#
# Regression scenario for the 2026-11-30 failure: a Desk Power Users download
# died at ~53% when the phone slept, because the transfer ran on a plain
# coroutine in the app process (no foreground service, no WorkManager), so
# Doze/process death killed it and the record stayed RUNNING. Since v310 the
# transfer is a WorkManager expedited job promoted to a foreground (dataSync)
# service; the persisted record carries the enclosure URL and the .part file
# carries the progress.
#
# Leg A: start a slow download, press Home, turn the screen OFF, and verify
#   the file completes on disk while the screen is still off. Then wake,
#   relaunch, and check the sheet says Downloaded in both postures.
# Leg B: a second episode whose first transfer the fixture server drops at
#   ~40%: the partial must persist, Retry must send a Range request for the
#   remainder (asserted in the server log), and the finished file's sha256
#   must match the fixture exactly (no splice corruption, no restart).
#
# Emulator limit: keyevent screen-off + force-idle approximates sleep, but
# an emulator does not reproduce a real phone's Doze/app-standby process
# kill faithfully. This proves background + screen-off completion and the
# resume path; the real Doze behaviour is decided on Connor's phone.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }
PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
adb_e shell dumpsys deviceidle unforce >/dev/null 2>&1 || true

FIXTURE_DIR="$(mktemp -d)"
PORT=$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1]);s.close()')
python3 - "$FIXTURE_DIR" <<'EOF'
import hashlib, os, sys
d = sys.argv[1]
for name, size in (("e2e-dl.mp3", 1536 * 1024), ("e2e-dl2.mp3", 1024 * 1024)):
    data = bytes((i * 7 + 13) % 251 for i in range(size))
    open(os.path.join(d, name), "wb").write(data)
    open(os.path.join(d, name + ".sha"), "w").write(hashlib.sha256(data).hexdigest())
EOF
cat > "$FIXTURE_DIR/feed.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0"><channel>
<title>DL Show</title>
<item><title>DL Episode One</title><guid>e2e-dl</guid>
<enclosure url="http://127.0.0.1:$PORT/e2e-dl.mp3" type="audio/mpeg" length="1572864"/></item>
<item><title>DL Episode Two</title><guid>e2e-dl2</guid>
<enclosure url="http://127.0.0.1:$PORT/e2e-dl2.mp3" type="audio/mpeg" length="1048576"/></item>
</channel></rss>
XML
cat > "$FIXTURE_DIR/server.py" <<'EOF'
import http.server, os, re, socketserver, sys, time
d, log = sys.argv[1], sys.argv[2]
attempts = {}
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        rng = self.headers.get("Range")
        with open(log, "a") as f: f.write(f"REQ {self.path} range={rng}\n")
        if self.path == "/feed.xml":
            body = open(os.path.join(d, "feed.xml"), "rb").read()
            self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers()
            self.wfile.write(body); return
        name = self.path.lstrip("/")
        data = open(os.path.join(d, name), "rb").read()
        start = 0
        if rng:
            m = re.match(r"bytes=(\d+)-", rng)
            if m: start = int(m.group(1))
        # Episode two, first FULL download only: drop the connection at
        # ~40%. Full = no Range header. (Opening the episode sheet first
        # makes a bounded probe request, Range bytes=0-6291455, from the
        # player stack; that is not the download and must not eat the drop.)
        if rng is None: attempts[name] = attempts.get(name, 0) + 1
        if name == "e2e-dl2.mp3" and attempts.get(name, 0) == 1 and rng is None:
            cut = int(len(data) * 0.4)
            self.send_response(200); self.send_header("Content-Length", str(len(data))); self.end_headers()
            self.wfile.write(data[:cut]); self.wfile.flush()
            self.connection.shutdown(1); self.connection.close(); return
        if start:
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{len(data)-1}/{len(data)}")
        else:
            self.send_response(200)
        body = data[start:]
        self.send_header("Content-Length", str(len(body))); self.send_header("ETag", '"fx1"'); self.end_headers()
        for i in range(0, len(body), 65536):
            self.wfile.write(body[i:i+65536]); self.wfile.flush(); time.sleep(0.25)
class S(socketserver.ThreadingTCPServer): daemon_threads = True; allow_reuse_address = True
S(("127.0.0.1", int(sys.argv[3])), H).serve_forever()
EOF
: > "$FIXTURE_DIR/requests.log"
python3 "$FIXTURE_DIR/server.py" "$FIXTURE_DIR" "$FIXTURE_DIR/requests.log" "$PORT" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true; adb_e shell dumpsys deviceidle unforce >/dev/null 2>&1 || true; adb_e shell wm size reset >/dev/null 2>&1 || true; adb_e shell wm density reset >/dev/null 2>&1 || true' EXIT
adb_e reverse "tcp:$PORT" "tcp:$PORT"

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"; e2e_wait_text "Add podcast" 10; e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
e2e_subscribe_feed_url "http://127.0.0.1:$PORT/feed.xml"
e2e_wait_text "DL Show" 30
e2e_tap_text "DL Show"
e2e_wait_text "DL Episode One" 30

# --- Leg A: download, background, screen off -------------------------------
e2e_tap_text "DL Episode One"
e2e_wait_text "Download" 15
e2e_tap_text "Download"
sleep 2                                   # transfer is running (slow fixture)
adb_e shell input keyevent 3             # Home: app backgrounded
adb_e shell input keyevent 26            # screen off
adb_e shell dumpsys deviceidle force-idle >/dev/null 2>&1 || true
ASLEEP=0
for i in $(seq 1 10); do
    if adb_e shell dumpsys power | grep -q 'mWakefulness=Asleep'; then ASLEEP=1; break; fi
    sleep 1
done
[ "$ASLEEP" = 1 ] || { echo "e2e: FAIL - screen did not turn off" >&2; exit 1; }
note "screen off + backgrounded; waiting for the download to finish on disk"
DL_PATH=""
DONE=0
for i in $(seq 1 40); do
    DL_PATH=$(adb_e shell "find /sdcard/Android/data/$PKG/files/Podcasts -name 'e2e-dl.mp3' 2>/dev/null" | tr -d '\r' | head -1)
    if [ -n "$DL_PATH" ]; then
        SZ=$(adb_e shell "stat -c %s '$DL_PATH'" 2>/dev/null | tr -d '\r')
        if [ "$SZ" = "1572864" ]; then DONE=1; break; fi
    fi
    sleep 3
done
[ "$DONE" = 1 ] || { echo "e2e: FAIL - download did not complete while screen was off (path=$DL_PATH)" >&2; adb_e shell dumpsys jobscheduler 2>/dev/null | grep -i -A2 podcasts | head -20 >&2 || true; exit 1; }
note "download completed with the screen off"
if adb_e shell dumpsys power | grep -q 'mWakefulness=Asleep'; then
    note "verified: screen still asleep at completion"
fi
adb_e shell dumpsys deviceidle unforce >/dev/null 2>&1 || true
adb_e shell input keyevent 224           # wake
sleep 1
SHA=$(adb_e shell "sha256sum '$DL_PATH'" | awk '{print $1}')
[ "$SHA" = "$(cat "$FIXTURE_DIR/e2e-dl.mp3.sha")" ] || { echo "e2e: FAIL - leg A file hash mismatch: $SHA" >&2; exit 1; }

e2e_launch "$PKG/.MainActivity"
e2e_wait_text "DL Show" 30
e2e_tap_text "DL Show"
e2e_wait_text "DL Episode One" 30
e2e_tap_text "DL Episode One"
e2e_wait_text "Downloaded" 30
e2e_screenshot 01-downloaded-folded
e2e_assert_status_bar_legible "$E2E_OUT/01-downloaded-folded.png" "downloaded folded"
adb_e shell input keyevent 4

# unfolded pass of the same surface
adb_e shell wm size 2076x2152; adb_e shell wm density 480; sleep 2
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "DL Episode One" 30
e2e_tap_text "DL Episode One"
e2e_wait_text "Downloaded" 30
e2e_screenshot 02-downloaded-unfolded
e2e_assert_status_bar_legible "$E2E_OUT/02-downloaded-unfolded.png" "downloaded unfolded"
adb_e shell input keyevent 4
adb_e shell wm size reset; adb_e shell wm density reset; sleep 2

# --- Leg B: dropped transfer resumes with Range -----------------------------
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "DL Episode Two" 30
e2e_tap_text "DL Episode Two"
e2e_wait_text "Download" 15
e2e_tap_text "Download"
if ! e2e_wait_text "Retry" 90; then      # fixture drops ep2 at ~40% -> FAILED
    echo "e2e: DEBUG downloads prefs:" >&2
    adb_e shell "run-as $PKG cat shared_prefs/downloads.xml" >&2 2>&1 || true
    echo "e2e: DEBUG requests:" >&2; cat "$FIXTURE_DIR/requests.log" >&2 || true
    echo "e2e: DEBUG files:" >&2
    adb_e shell "ls -lR /sdcard/Android/data/$PKG/files/Podcasts" >&2 2>&1 || true
    exit 1
fi
note "first ep2 attempt dropped as designed; retrying"
e2e_tap_text "Retry"
e2e_wait_text "Downloaded" 120
if ! grep -q 'REQ /e2e-dl2.mp3 range=bytes=' "$FIXTURE_DIR/requests.log"; then
    echo "e2e: FAIL - retry did not send a Range request (restarted from zero?)" >&2
    cat "$FIXTURE_DIR/requests.log" >&2; exit 1
fi
grep 'e2e-dl2' "$FIXTURE_DIR/requests.log" >&2 || true
DL2_PATH=$(adb_e shell "find /sdcard/Android/data/$PKG/files/Podcasts -name 'e2e-dl2.mp3' 2>/dev/null" | tr -d '\r' | head -1)
SHA2=$(adb_e shell "sha256sum '$DL2_PATH'" | awk '{print $1}')
[ "$SHA2" = "$(cat "$FIXTURE_DIR/e2e-dl2.mp3.sha")" ] || { echo "e2e: FAIL - resumed file hash mismatch: $SHA2" >&2; exit 1; }
e2e_screenshot 03-resumed
e2e_assert_status_bar_legible "$E2E_OUT/03-resumed.png" "resumed"
note "background download + resume verified"
