#!/usr/bin/env bash
# podcasts: pull-to-refresh on a single podcast screen.
#
# Verifies, on a fresh emulator:
#   1. dragging down on the podcast screen shows the standard M3 pull
#      indicator (screenshot mid-drag) and releases into the refresh
#      spinner ("Refreshing…" label in the top bar, screenshot while up)
#   2. the refresh refetches THAT feed: the fixture feed gains a third
#      episode on disk between subscribe and pull, and only after
#      pull-to-refresh does it appear in the list
#   3. a screenrecord of the whole gesture is saved for the
#      animation-quality pass (frame decode, see the skill's jank notes)
#
# Fixture: an RSS file served over the emulator's loopback via adb
# reverse by a tiny python httpd that delays /feed.xml by ~2.5 s so the
# refresh state is observable and screenshot-able. Sync is disabled via
# a global settings flag the app checks at launch (hermetic).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }
PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1

FIXTURE_DIR="$(mktemp -d)"

feed_v1() {
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Episode One</title>
    <guid>e2e-1</guid>
    <itunes:duration>3725</itunes:duration>
    <enclosure url="http://127.0.0.1:8124/e2e-1.wav" type="audio/wav" length="264600"/>
  </item>
  <item>
    <title>E2E Episode Two</title>
    <guid>e2e-2</guid>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8124/e2e-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
}

feed_v2() {
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Episode Three</title>
    <guid>e2e-3</guid>
    <itunes:duration>600</itunes:duration>
    <enclosure url="http://127.0.0.1:8124/e2e-3.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>E2E Episode One</title>
    <guid>e2e-1</guid>
    <itunes:duration>3725</itunes:duration>
    <enclosure url="http://127.0.0.1:8124/e2e-1.wav" type="audio/wav" length="264600"/>
  </item>
  <item>
    <title>E2E Episode Two</title>
    <guid>e2e-2</guid>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8124/e2e-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
}
feed_v1
printf 'x' > "$FIXTURE_DIR/e2e-1.wav"
printf 'x' > "$FIXTURE_DIR/e2e-2.mp3"
printf 'x' > "$FIXTURE_DIR/e2e-3.mp3"

# httpd: plain file server, but /feed.xml sleeps ~6 s first so the
# refresh spinner stays up long enough to assert and screenshot (the
# uiautomator dump alone takes ~1-2 s).
python3 - "$FIXTURE_DIR" >/dev/null 2>&1 <<'PYEOF' &
import sys, time
from http.server import ThreadingHTTPServer, SimpleHTTPRequestHandler
root = sys.argv[1]
class H(SimpleHTTPRequestHandler):
    def __init__(self, *a, **kw):
        super().__init__(*a, directory=root, **kw)
    def do_GET(self):
        if self.path.startswith("/feed.xml"):
            time.sleep(6.0)
        super().do_GET()
    def log_message(self, *a):
        pass
ThreadingHTTPServer(("127.0.0.1", 8124), H).serve_forever()
PYEOF
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8124 tcp:8124

# Fresh app state every run (the per-app AVD persists data across runs).
# Also reset wm size/density overrides: a previously-stuck fold-profile
# override makes `wm size` print two lines and breaks the display parse
# below, and silently flips this run's portrait leg (see the skill's
# foldable notes).
adb_e shell wm size reset >/dev/null
adb_e shell wm density reset >/dev/null
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

# Subscribe, land on the podcast screen.
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
adb_e shell "input text 'http://127.0.0.1:8124/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 30
e2e_wait_text "E2E Episode Two" 15
e2e_screenshot 01-podcast-before

# Screenrecord spans both gesture legs; 20 s covers everything below.
adb_e shell "screenrecord --time-limit 20 /sdcard/pull.mp4" >/dev/null 2>&1 &
sleep 1

# --- leg 1: drag down, screenshot mid-drag, release -> refresh #1 ---------
# The fixture hasn't changed yet, so this refresh is a visible no-op; the
# point is the indicator/animation, captured on video and in 02/03.
SIZE=$(adb_e shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)
W=${SIZE%x*}; H=${SIZE#*x}
X=$((W / 2)); Y1=$((H * 40 / 100)); Y2=$((H * 88 / 100))
adb_e shell "input swipe $X $Y1 $X $Y2 900" &
SWIPE_PID=$!
sleep 0.5
e2e_screenshot 02-mid-drag
wait $SWIPE_PID
# released -> refresh #1 against the delayed fixture
e2e_wait_text "Refreshing…" 15
e2e_screenshot 03-refreshing
# Wait for refresh #1 to FINISH before mutating the fixture: the wait
# above can't use "E2E Episode One" (it never left the screen), and if
# the fetch is still in flight when feed_v2 lands on disk, the server's
# post-sleep read serves v2 into refresh #1 and leg 2's pre-pull guard
# trips on a list that updated without a pull.
DONE=0
for i in $(seq 1 30); do
    if ! e2e_text_on_screen "Refreshing…"; then DONE=1; break; fi
    sleep 0.5
done
[ "$DONE" = 1 ] || { echo "e2e: refresh #1 never finished" >&2; exit 1; }

# --- leg 2: functional — feed changed on disk, pull reveals episode three -
feed_v2
# pre-pull guard: the new episode must not be on screen before we pull
if e2e_text_on_screen "E2E Episode Three"; then
    echo "e2e: episode three visible before refresh — stale fixture or snapshot bug" >&2
    exit 1
fi
adb_e shell "input swipe $X $Y1 $X $Y2 900"
e2e_wait_text "E2E Episode Three" 30
e2e_screenshot 04-after-refresh

# --- leg 3: unfolded (near-square foldable-inner) form factor --------------
# Any layout-touching change gets a second pass at 2076x2152 @480dpi;
# wm size recreates the activity, so re-find the podcast screen first.
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
e2e_wait_text "E2E Show" 30
if ! e2e_text_on_screen "E2E Episode One"; then
    e2e_tap_text "E2E Show"
    e2e_wait_text "E2E Episode One" 30
fi
SIZE=$(adb_e shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)
W=${SIZE%x*}; H=${SIZE#*x}
X=$((W / 2)); Y1=$((H * 40 / 100)); Y2=$((H * 88 / 100))
adb_e shell "input swipe $X $Y1 $X $Y2 900"
e2e_wait_text "Refreshing…" 15
DONE=0
for i in $(seq 1 30); do
    if ! e2e_text_on_screen "Refreshing…"; then DONE=1; break; fi
    sleep 0.5
done
[ "$DONE" = 1 ] || { echo "e2e: unfolded refresh never finished" >&2; exit 1; }
e2e_screenshot 05-unfolded-after-refresh
adb_e shell wm size reset
adb_e shell wm density reset

sleep 4   # let the screenrecord hit its time limit
adb_e pull /sdcard/pull.mp4 "$E2E_OUT/pull-to-refresh.mp4" >/dev/null
adb_e shell rm -f /sdcard/pull.mp4

note "pull-to-refresh: all assertions passed"
