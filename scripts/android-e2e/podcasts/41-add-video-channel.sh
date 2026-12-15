#!/usr/bin/env bash
# podcasts: add a video channel through the REAL UI, then refresh it — on a
# build installed OVER the previous one (the install-over proof for the
# gated host-routing factor).
#
# The add dialog classifies a pasted channel-page URL (classifyPastedLink,
# HostRoutes.kt) and registers the channel through the configured feed
# server: POST /feeds/channels -> feed_path -> subscribe from that feed.
# This scenario pins that whole path through the UI, in two legs:
#
#   A. build the previous origin/main e2etest APK at V1 and the working
#      tree at V1+1 in the build clone, install V1, then install -r V2 —
#      a real over-install of the factored build over the pre-factor one
#      (same applicationId and signing key).
#   B. on the updated build: configure the feed server through the
#      e2etest command receiver (the SettingsStore setters, the same code
#      path the Settings UI's Save uses), then in the real UI: More
#      options -> Add podcast -> paste a channel-page URL -> Subscribe.
#      The podcast screen must show the fixture feed; the fixture must
#      have received the channels POST (the discriminator: a plain-RSS
#      misroute would GET the pasted URL instead and fail the add); the
#      stored subscription must carry the channel source tag. Then the fixture feed
#      gains an episode on disk and a pull-to-refresh on the podcast
#      screen must reveal it (the refresh refetched the registered feed).
#
# Fully local: the feed server is a loopback httpd on the host behind
# `adb reverse`. The pasted URL is assembled at runtime from the gated
# routing source itself, so this script never carries the host in any
# form (the routing hosts live only in git-crypt gated HostRoutes.kt
# and its test).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }
fail() { echo "e2e: FAIL — $*" >&2; exit 1; }

PKG="${E2E_PKG:?}"
WORK_REPO="${WORK_REPO:-$HOME/code/android-podcasts}"
BUILD_CLONE="${BUILD_CLONE:-$HOME/builds/android-podcasts}"
PORT=8141
FEED_PATH="/channel/ch-e2e.xml"
V1_CODE=341
V2_CODE=$((V1_CODE + 1))

# --- fixture feed (two episodes now, a third appears before the pull) -------
FIXTURE_DIR="$(mktemp -d)"
LOG="$FIXTURE_DIR/requests.log"
mkdir -p "$FIXTURE_DIR/channel"

feed_v1() {
cat > "$FIXTURE_DIR/channel/ch-e2e.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Channel Feed</title>
  <item>
    <title>E2E Channel Episode One</title>
    <guid>c-1</guid>
    <itunes:duration>3725</itunes:duration>
    <enclosure url="http://127.0.0.1:8141/c-1.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>E2E Channel Episode Two</title>
    <guid>c-2</guid>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8141/c-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
}

feed_v2() {
cat > "$FIXTURE_DIR/channel/ch-e2e.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Channel Feed</title>
  <item>
    <title>E2E Channel Episode Three</title>
    <guid>c-3</guid>
    <itunes:duration>600</itunes:duration>
    <enclosure url="http://127.0.0.1:8141/c-3.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>E2E Channel Episode One</title>
    <guid>c-1</guid>
    <itunes:duration>3725</itunes:duration>
    <enclosure url="http://127.0.0.1:8141/c-1.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>E2E Channel Episode Two</title>
    <guid>c-2</guid>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8141/c-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
}

feed_v1
printf 'x' > "$FIXTURE_DIR/c-1.mp3"
printf 'x' > "$FIXTURE_DIR/c-2.mp3"
printf 'x' > "$FIXTURE_DIR/c-3.mp3"

# Feed server: POST /feeds/channels registers a channel and returns its
# feed_path; GET /channel/<name> serves the feed. Every request line is
# logged so the scenario can prove WHICH path the add dialog took.
python3 - "$FIXTURE_DIR" "$LOG" "$PORT" >/dev/null 2>&1 <<'PYEOF' &
import json, sys
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
root, log, port = sys.argv[1], sys.argv[2], int(sys.argv[3])
FEED_PATH = "/channel/ch-e2e.xml"
class H(BaseHTTPRequestHandler):
    def _log(self, extra=""):
        with open(log, "a") as f:
            f.write(f"{self.command} {self.path} {extra}\n")
    def _serve_feed(self):
        with open(f"{root}{FEED_PATH}", "rb") as f:
            body = f.read()
        self.send_response(200)
        self.send_header("Content-Type", "application/xml")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def do_GET(self):
        self._log()
        if self.path.startswith("/channel/"):
            self._serve_feed()
        else:
            self.send_error(404)
    def do_POST(self):
        n = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(n).decode() if n else ""
        self._log(body)
        if self.path == "/feeds/channels":
            payload = json.dumps({"feed_path": FEED_PATH}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        else:
            self.send_error(404)
    def log_message(self, *a):
        pass
ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()
PYEOF
HTTPD_PID=$!
cleanup() {
    kill "$HTTPD_PID" 2>/dev/null || true
    adb_e reverse --remove "tcp:$PORT" >/dev/null 2>&1 || true
}
trap cleanup EXIT
for _ in 1 2 3 4 5; do curl -sf "http://127.0.0.1:$PORT/channel/ch-e2e.xml" | grep -q "c-1" && break; sleep 0.5; done
adb_e reverse "tcp:$PORT" "tcp:$PORT"

# --- leg A: build V1 (origin/main) and V2 (working tree), over-install -----
BRANCH=$(git -C "$WORK_REPO" branch --show-current 2>/dev/null || true)
[ -n "$BRANCH" ] || fail "could not read the current branch from $WORK_REPO"

if [ "${REUSE_APKS:-0}" = 1 ] && [ -f "/tmp/podcasts-41-v$V1_CODE.apk" ] && [ -f "/tmp/podcasts-41-v$V2_CODE.apk" ]; then
    note "REUSE_APKS=1: reusing the /tmp APKs from the last build (same tree)"
else
    (
        set -e
        exec 9>"$HOME/builds/android-podcasts.lock"
        flock -x 9
        cd "$BUILD_CLONE"

    # V1: previous public main at the pinned base version.
    git fetch -q origin main
    git checkout --force --detach origin/main >/dev/null 2>&1
    git fetch -q "$WORK_REPO" "$BRANCH"
    sed -i "s/^versionCode=.*/versionCode=$V1_CODE/; s/^versionName=.*/versionName=$V1_CODE/" version.properties
    ./gradlew :app:assembleE2etest --no-daemon >/tmp/podcasts-41-v1.log 2>&1
    cp app/build/outputs/apk/e2etest/app-e2etest.apk "/tmp/podcasts-41-v$V1_CODE.apk"

    # V2: the working tree under test.
    git checkout --force --detach FETCH_HEAD >/dev/null 2>&1
    sed -i "s/^versionCode=.*/versionCode=$V2_CODE/; s/^versionName=.*/versionName=$V2_CODE/" version.properties
    ./gradlew :app:assembleE2etest --no-daemon >/tmp/podcasts-41-v2.log 2>&1
    cp app/build/outputs/apk/e2etest/app-e2etest.apk "/tmp/podcasts-41-v$V2_CODE.apk"
    ) || fail "build clone leg failed (see /tmp/podcasts-41-v1.log / -v2.log)"
fi

adb_e install -r "/tmp/podcasts-41-v$V1_CODE.apk" >/dev/null || {
    # A previous run (or another scenario) left a higher versionCode on the
    # AVD: start the over-install proof from a clean base. Disposable test
    # data only — the production app is a different applicationId.
    adb_e uninstall "$PKG" >/dev/null 2>&1 || true
    adb_e install "/tmp/podcasts-41-v$V1_CODE.apk" >/dev/null || fail "base install of the pre-factor build failed"
}
adb_e shell pm clear "$PKG" >/dev/null
adb_e install -r "/tmp/podcasts-41-v$V2_CODE.apk" >/dev/null || fail "over-install of the factored build failed"
GOT=$(adb_e shell dumpsys package "$PKG" | grep -oE 'versionCode=[0-9]+' | head -1 | cut -d= -f2)
[ "$GOT" = "$V2_CODE" ] || fail "after the over-install versionCode is $GOT, expected $V2_CODE"
note "over-install: versionCode $V1_CODE -> $GOT (same applicationId + signing key)"

# Move first-launch dexopt off the critical path: on a loaded host the
# uncompiled cold start crosses the ANR threshold before the UI settles
# (the ANR trace shows the main thread waiting on the starved render
# thread in HardwareRenderer.setStopped, not any app code).
adb_e shell cmd package compile -m speed -f "$PKG" >/dev/null 2>&1 || true

# Warmup launch: the very first start of a freshly installed debug APK is
# the slow one (JIT/dexopt spillover + first draw); on a loaded build host
# it can sit on the ANR dialog for minutes. Get that out of the way here
# ("Wait" keeps it alive), so the timed flow below starts from a warm app.
adb_e shell am start -n "$PKG/$E2E_NS.MainActivity" >/dev/null 2>&1 || true
for _ in $(seq 1 90); do
    if e2e_text_on_screen "isn't responding"; then
        adb_e shell "input tap $(e2e_node_center 'Wait')" 2>/dev/null || true
        sleep 3
    fi
    if e2e_text_on_screen "No subscriptions yet"; then break; fi
    sleep 2
done
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
sleep 1

# --- leg B: the real-UI add + refresh on the updated build -----------------
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
adb_e logcat -c
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
# A loaded build host can still stretch a cold start past the ANR
# threshold: dismiss with "Wait", never "Close app", and keep waiting for
# the app's first screen.
for _ in $(seq 1 60); do
    if e2e_text_on_screen "No subscriptions yet"; then break; fi
    if e2e_text_on_screen "isn't responding"; then
        note "cold start hit the ANR dialog (host under load); tapping Wait"
        adb_e shell "input tap $(e2e_node_center 'Wait')" 2>/dev/null || true
        sleep 3
    else
        sleep 2
    fi
done
e2e_wait_text "No subscriptions yet" 30

# Feed server config through the receiver (SettingsStore setters — the
# same code path the Settings UI's Save button uses). The loopback base
# is what makes the whole flow local.
cmd() { adb_e shell am broadcast -W -n "$PKG/com.connor.podcasts.e2e.E2eReceiver" -a com.connor.podcasts.e2e.COMMAND "$@" >/dev/null 2>&1 || true; }

# (Re-)establish the reverse tunnel and VERIFY it from the device side.
# On a freshly booted AVD an early reverse can be silently dropped by an
# adbd reset, and an unverified tunnel fails the add with only the
# dialog's generic message (the fixture never sees the POST).
verify_reverse() {
    local i out
    for i in 1 2 3 4 5; do
        adb_e reverse --remove "tcp:$PORT" >/dev/null 2>&1 || true
        adb_e reverse "tcp:$PORT" "tcp:$PORT"
        out=$(adb_e shell "(printf 'GET /channel/ch-e2e.xml HTTP/1.0\\r\\n\\r\\n'; sleep 1) | nc 127.0.0.1 $PORT 2>/dev/null | head -1" | tr -d '\r')
        case "$out" in HTTP*) note "reverse verified: $out"; return 0;; esac
        sleep 2
    done
    fail "device cannot reach the fixture over the reverse tunnel (last: '$out')"
}
verify_reverse
cmd --es cmd configure_feed --es url "http://127.0.0.1:$PORT"
sleep 1

# The pasted URL, assembled at runtime from the gated routing source, so
# the script never carries the host in any form (see the header
# comment): the build checkout is unlocked for the build, so read the
# first routed host from HostRoutes.kt and build the URL from it.
HOSTROUTES="$WORK_REPO/app/src/main/java/com/connor/podcasts/ui/HostRoutes.kt"
[ -f "$HOSTROUTES" ] || fail "gated routing source not found at $HOSTROUTES"
HOST=$(grep -o '"[a-z][a-z.]*"' "$HOSTROUTES" | head -1 | tr -d '"')
[ -n "$HOST" ] || fail "no routed host in $HOSTROUTES — unlock the checkout first"
CHANNEL_URL="https://www.${HOST}/@E2EFixtureChannel"

e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
e2e_subscribe_feed_url "$CHANNEL_URL"

# Success = the podcast screen for the registered feed (the channel POST
# returned feed_path, the app fetched it, the subscription exists).
RC=0
if e2e_wait_text "E2E Channel Feed" 45; then
    note "channel added: podcast screen shows E2E Channel Feed"
    e2e_screenshot 01-channel-added
    e2e_wait_text "E2E Channel Episode One" 30
    e2e_wait_text "E2E Channel Episode Two" 15
else
    RC=1
    note "ADD FAILED — dialog error text:"
    e2e_text_on_screen "Couldn't register that video channel" && note "  'Couldn't register that video channel' shown"
    e2e_text_on_screen "Couldn't fetch that feed" && note "  'Couldn't fetch that feed' shown"
    e2e_screenshot 02-failed
fi
adb_e logcat -d -s FeedFetcher:* 2>/dev/null | tail -30 | sed 's/^/  /' >&2 || true
[ "$RC" = 0 ] || exit 1

# Discriminator 1: the fixture saw the channels POST carrying the pasted
# URL, and the app fetched the REGISTERED feed path — not the pasted URL.
grep -q "POST /feeds/channels" "$LOG" || fail "fixture never saw the channel registration POST"
grep -q "GET $FEED_PATH" "$LOG" || fail "fixture never saw the registered feed fetched"
if grep -qE "GET /@|GET https" "$LOG"; then
    fail "the pasted URL was fetched directly (plain-RSS misroute)"
fi
note "fixture log: $(grep -c 'POST /feeds/channels' "$LOG") channel POST, feed served from $FEED_PATH"

# Discriminator 2: the stored subscription carries the channel source tag
# (the JSON lives HTML-escaped inside the prefs XML).
adb_e shell run-as "$PKG" cat shared_prefs/subs.xml 2>/dev/null | tr -d '\r' | python3 -c '
import sys, re, html, json
raw = sys.stdin.read()
m = re.search(r"<string name=\"subs\">(.*?)</string>", raw, re.S)
subs = json.loads(html.unescape(m.group(1))) if m else []
raise SystemExit(0 if any(s.get("source") == "channel" for s in subs) else 1)
' || fail "subscription source tag is not the channel one"
note "subscription stored with the channel source tag"

# --- refresh: fixture gains an episode, pull-to-refresh reveals it ---------
feed_v2
if e2e_text_on_screen "E2E Channel Episode Three"; then
    fail "episode three visible before the refresh — stale fixture or cache bug"
fi
GETS_BEFORE=$(grep -c "GET $FEED_PATH" "$LOG")
SIZE=$(adb_e shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)
W=${SIZE%x*}; H=${SIZE#*x}
X=$((W / 2)); Y1=$((H * 40 / 100)); Y2=$((H * 88 / 100))
adb_e shell "input swipe $X $Y1 $X $Y2 900"
e2e_wait_text "E2E Channel Episode Three" 30
e2e_screenshot 03-after-refresh
GETS_AFTER=$(grep -c "GET $FEED_PATH" "$LOG")
[ "$GETS_AFTER" -gt "$GETS_BEFORE" ] || fail "refresh did not refetch the registered feed from the fixture"
note "pull-to-refresh refetched the channel feed (fixture GETs $GETS_BEFORE -> $GETS_AFTER), episode three shown"

note "PASS: channel link registered through the feed server and refreshed, over-install $V1_CODE -> $V2_CODE"
exit 0
