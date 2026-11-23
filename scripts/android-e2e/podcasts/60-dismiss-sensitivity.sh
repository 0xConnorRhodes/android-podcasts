#!/usr/bin/env bash
# podcasts: the swipe-down dismiss distance is configurable (50/100/150/200dp).
#
#   1. fixture: local RSS + real wav, subscribe, open the podcast
#   2. play episode one -> full player up
#   3. at the 150dp default, a short slow drag (~80dp travel) does NOT
#      dismiss: the player springs back up (asserted + screenshot)
#   4. Home -> Settings -> "Swipe down to dismiss player" -> 50dp (most
#      sensitive) -> back; screenshot Settings showing the options
#   5. reopen the player from the mini bar, repeat the same short slow
#      drag -> the player now dismisses to the podcast screen with the
#      episode in the mini player bar
#
# The same ~80dp travel springs back at 150dp and dismisses at 50dp —
# that contrast is the sensitivity proof.
#
# Standalone run:
#   ANDROID_SERIAL=emulator-5554 E2E_OUT=/tmp/pod-dismiss \
#     bash scripts/android-e2e/podcasts/60-dismiss-sensitivity.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1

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
  <item>
    <title>E2E Episode Two</title>
    <guid>e2e-2</guid>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/e2e-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
# 10 minutes at 8kHz mono: playback must outlast the whole scenario (a 3s
# episode ENDS mid-run and the finished episode leaves the mini player).
python3 - "$FIXTURE_DIR/e2e-1.wav" <<'EOF'
import wave, math, struct, sys
w = wave.open(sys.argv[1], "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(8000)
period = [int(12000 * math.sin(2 * math.pi * i / 40)) for i in range(40)]
frames = struct.pack("<" + "h" * 40, *period) * ((8000 * 600) // 40)
w.writeframes(bytes(frames)); w.close()
EOF
printf 'x' > "$FIXTURE_DIR/e2e-2.mp3"

python3 -m http.server 8123 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8123 tcp:8123

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 30

# --- 1. play episode one -> full player ------------------------------------------
e2e_tap_text "Play"
e2e_wait_text "Collapse" 30
sleep 2
e2e_screenshot 01-player-open

# Screen geometry for the drag: start on the cover, travel ~80dp, slow
# (600ms) — the commit rule is positional at release, so a slow drag
# isolates the distance sensitivity.
SIZE=$(adb_e shell wm size | tr -dc '0-9x')
W=${SIZE%x*}; H=${SIZE#*x}
X=$((W / 2))
Y1=$((H * 35 / 100))
TRAVEL=220   # ~80dp at the AVD's ~2.75 density; 150dp is ~412px
Y2=$((Y1 + TRAVEL))

# --- 2. at the 150dp default the short drag springs back --------------------------
adb_e shell input swipe $X $Y1 $X $Y2 600
sleep 2
if ! e2e_text_on_screen "Collapse"; then
    echo "e2e: FAIL — short drag dismissed the player at the 150dp default (must spring back)" >&2
    e2e_screenshot fail-short-drag-dismissed-at-default
    exit 1
fi
note "default 150dp: short ~80dp drag springs back, player stays up"
e2e_screenshot 02-short-drag-default-springs-back

# --- 3. dismiss properly, back to home, set 50dp in Settings -----------------------
Y3=$((H * 90 / 100))
adb_e shell input swipe $X $Y1 $X $Y3 250
e2e_wait_text "E2E Show" 15
sleep 2                            # let the dismiss slide finish
e2e_tap_text "Back"                # podcast screen's own back arrow -> home
sleep 2
e2e_tap_text "More options"        # Settings moved into the overflow menu
e2e_wait_text "Settings" 10
e2e_tap_text "Settings"
sleep 2
e2e_wait_text "Swipe down to dismiss player" 15 || { echo "e2e: FAIL — dismiss-distance section not found in Settings" >&2; e2e_screenshot fail-no-section; exit 1; }
e2e_tap_text "50 dp — most sensitive"
sleep 1
e2e_screenshot 03-settings-50dp-selected

# --- 4. reopen the player, repeat the short drag -> dismisses at 50dp ---------------
e2e_tap_text "Back"                # settings -> home
sleep 2
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 15
e2e_tap_text "Play"
e2e_wait_text "Collapse" 15
sleep 1
adb_e shell input swipe $X $Y1 $X $Y2 600
sleep 2
if e2e_text_on_screen "Collapse"; then
    echo "e2e: FAIL — short drag still did not dismiss at the 50dp setting" >&2
    e2e_screenshot fail-still-open-at-50dp
    exit 1
fi
e2e_wait_text "E2E Show" 15           # podcast screen is back
e2e_assert_text "E2E Episode One"     # mini bar keeps the episode
note "50dp setting: the same short drag now dismisses to the mini player"
e2e_screenshot 04-short-drag-50dp-dismisses

note "PASS — dismiss distance setting: ~80dp drag springs back at 150dp, dismisses at 50dp; Settings shows the options"
