#!/usr/bin/env bash
# podcasts: clip sheet layout regression probe.
#
# Opens the player, taps the clip (scissors) button, and screenshots the
# clip sheet both on the default emulator form factor and on a near-square
# (unfolded foldable-ish) window, mirroring the on-device report. Screenshots
# are the artifact; no pass/fail beyond "the sheet opens".
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
# Guaranteed-clean portrait start: a prior failed run may have left the
# unfolded wm override in place.
adb_e shell wm size reset || true
adb_e shell wm density reset || true

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Episode One</title>
    <guid>e2e-1</guid>
    <itunes:duration>3725</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/e2e-1.wav" type="audio/wav" length="264600"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/e2e-1.wav" <<'EOF'
import wave, math, struct, sys
w = wave.open(sys.argv[1], "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 60):
    frames += struct.pack("<h", int(8000 * math.sin(2 * math.pi * 440 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF

python3 -m http.server 8123 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8123 tcp:8123

adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 30
# Row tap opens the episode sheet; playback goes through the row's Play icon
# (same as home.sh since d6eb1146f).
e2e_tap_text "Play"
e2e_wait_text "Collapse" 30
sleep 2
e2e_screenshot 01-player

SIZE=$(adb_e shell wm size | tr -dc '0-9x')
note "device size: $SIZE"

# Open the clip sheet via the scissors button (content-desc "Clip").
e2e_tap_text "Clip"
sleep 1
e2e_screenshot 02-clip-open
adb_e logcat -d -b crash > "$E2E_OUT/crash-portrait.log" 2>&1 || true
e2e_assert_text "Use current position"
e2e_dump > "$E2E_OUT/clip-dump.xml"
adb_e logcat -d -s Geo > "$E2E_OUT/geo.log" || true

# --- unfolded (near-square foldable-inner) pass ------------------------------
# The on-device report came from a ~square screen where the same sheet
# squeezed the cover pane to zero and the art painted over everything.
# Resize the emulator to that form factor and redo the flow. wm size/density
# recreates the activity, so re-navigate via the mini player bar.
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "E2E Episode One" 30      # mini bar is up (episode still current)
sleep 2
e2e_tap_text "E2E Episode One"
e2e_wait_text "Collapse" 30
sleep 1
e2e_screenshot 03-player-unfolded
e2e_tap_text "Clip"
sleep 1
adb_e logcat -d -b crash > "$E2E_OUT/crash.log" 2>&1 || true
adb_e shell "logcat -d -s AndroidRuntime:E" > "$E2E_OUT/runtime.log" 2>&1 || true
e2e_assert_text "Use current position"
e2e_screenshot 04-clip-unfolded
e2e_dump > "$E2E_OUT/clip-dump-unfolded.xml"

adb_e shell wm size reset
adb_e shell wm density reset
note "clip sheet open; artifacts written"
