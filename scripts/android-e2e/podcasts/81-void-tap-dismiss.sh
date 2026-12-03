#!/usr/bin/env bash
# podcasts: tapping void space or the cover artwork dismisses the open
# in-place player panel, and the panels are mutually exclusive.
#
# Port of the audiobook player's 80-void-tap-dismiss, adapted to the
# podcasts player (its panels are in-column surfaces, not a popup):
#   1. no panel open: a single artwork tap keeps prior behavior (paused
#      stays paused, no panel opens)
#   2. speed panel: dragging the speed slider and tapping its chevron
#      act and do NOT dismiss it
#   3. speed panel dismissed by a tap on the cover artwork, then again
#      by a tap on void space below the panel (the "Skip silence" label);
#      each dismiss leaves playback paused
#   4. mutual exclusivity (single openOverlay state): preamp -> speed,
#      speed -> preamp, preamp -> clip, clip -> speed; each switch
#      asserts the first panel closed as the second opened. Since the
#      toolbar takeover (85-toolbar-overlays), the speed and preamp
#      pills hide each other while one is open, so those two switches
#      go through a dismiss tap first; clip is a header button and
#      still switches straight from preamp, and the speed pill stays
#      visible under the clip panel.
#   5. unfolded (2076x2152 @ 480dpi): speed panel opens and an artwork
#      tap dismisses it; status bar legible in both postures
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }
PKG="${E2E_PKG:?}"

adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
trap 'adb_e shell wm size reset >/dev/null 2>&1 || true; adb_e shell wm density reset >/dev/null 2>&1 || true; kill ${HTTPD_PID:-} 2>/dev/null || true' EXIT

speed_label() {
    e2e_dump | python3 -c '
import re, sys
m = re.search(r"text=\"(\d+\.\d{2}x)\"", sys.stdin.read())
print(m.group(1) if m else "")'
}

# Horizontal drag along the FIRST SeekBar in the tree (the speed slider
# sits above the seek slider): 20% -> 60% of its track.
drag_speed_slider() {
    local bounds x1 y1 x2 y2 y
    bounds=$(e2e_dump | tr '>' '\n' | grep 'android.widget.SeekBar' | head -1 | grep -oE '[0-9]+' | tail -4 | tr '\n' ' ')
    [ -n "$bounds" ] || { echo "e2e: FAIL - no SeekBar found for speed slider drag" >&2; exit 1; }
    read -r x1 y1 x2 y2 <<< "$bounds"
    y=$(( (y1 + y2) / 2 ))
    adb_e shell input swipe $(( x1 + (x2 - x1) * 20 / 100 )) "$y" $(( x1 + (x2 - x1) * 60 / 100 )) "$y" 300
    sleep 2
}

# The fixture feed has no cover image, so there is no "Cover art" node in
# the dump (the artwork box shows the podcast's initial letter instead).
# Tap by screen fraction, like the audiobook scenario: folded the art is
# centered in the top pane; unfolded (side-by-side) it is centered in the
# left pane. A tap anywhere in the pane region dismisses via the artwork
# layer or the pane void, and touches no control in either posture.
tap_cover_art() {
    local w h
    read -r w h <<< "$(e2e_disp_size)"
    if [ "$w" -gt 1500 ]; then
        adb_e shell input tap $(( w * 220 / 1000 )) $(( h * 400 / 1000 ))
    else
        adb_e shell input tap $(( w * 500 / 1000 )) $(( h * 300 / 1000 ))
    fi
    sleep 1
}

# --- fixture: served 300 s tone episode --------------------------------------
if [ ! -f /tmp/e2e_tone300.wav ]; then
    python3 - <<'EOF'
import wave, math, struct
w = wave.open("/tmp/e2e_tone300.wav", "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 300):
    frames += struct.pack("<h", int(22000 * math.sin(2 * math.pi * 440 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF
fi
FIXTURE_DIR="$(mktemp -d)"
cp /tmp/e2e_tone300.wav "$FIXTURE_DIR/tone.wav"
PORT=$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1]);s.close()')
cat > "$FIXTURE_DIR/feed.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>Void Show</title>
  <item>
    <title>Void Episode One</title>
    <guid>void-1</guid>
    <itunes:duration>300</itunes:duration>
    <enclosure url="http://127.0.0.1:$PORT/tone.wav" type="audio/wav" length="26460044"/>
  </item>
</channel>
</rss>
XML
python3 -m http.server "$PORT" --bind 127.0.0.1 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
adb_e reverse "tcp:$PORT" "tcp:$PORT"

# --- fresh app, subscribe, open the player, pause -----------------------------
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
# Typed through the verifying helper: under concurrent e2e load the IME
# drops characters (2026-12-02: the field read "http://12", subscribe
# never completed) and the bare input text below timed out.
e2e_subscribe_feed_url "http://127.0.0.1:$PORT/feed.xml"
e2e_wait_text "Void Show" 30
e2e_tap_text "Void Show"
e2e_wait_text "Void Episode One" 30
e2e_tap_text "Void Episode One"
e2e_wait_text "Up next" 10
e2e_tap_text "Play"
e2e_wait_text "Collapse" 30
e2e_wait_text "1.00x" 15
if e2e_text_on_screen "Pause"; then e2e_tap_text "Pause"; fi
e2e_wait_text "Play" 15
note "player open and paused"

# --- 1. no panel open: artwork tap keeps prior behavior -----------------------
tap_cover_art
if e2e_text_on_screen "Increase speed"; then
    echo "e2e: FAIL - artwork tap with no panel open opened the speed panel" >&2; exit 1
fi
e2e_assert_text "Play"
note "no-panel artwork tap: still paused, no panel"

# --- 2. speed panel: slider drag and chevron act, neither dismisses -----------
e2e_tap_text "1.00x"
e2e_wait_text "Increase speed" 10
e2e_screenshot 01-speed-open-folded
e2e_assert_status_bar_legible "$E2E_OUT/01-speed-open-folded.png" folded || exit 1
drag_speed_slider
SPD=$(speed_label)
[ -n "$SPD" ] && [ "$SPD" != "1.00x" ] || {
    echo "e2e: FAIL - dragging the speed slider did not change the speed (label: ${SPD:-none})" >&2; exit 1; }
e2e_assert_text "Increase speed"
note "slider drag changed speed to $SPD, panel stayed open"
e2e_tap_text "Increase speed"
sleep 1
e2e_assert_text "Increase speed"
note "in-panel chevron tap: panel stayed open"

# --- 3a. artwork tap dismisses --------------------------------------------------
SPD=$(speed_label)
tap_cover_art
e2e_wait_gone "Increase speed" 10
e2e_assert_text "Play"
note "artwork tap dismissed the speed panel, still paused"
e2e_screenshot 02-speed-dismissed-folded
e2e_assert_status_bar_legible "$E2E_OUT/02-speed-dismissed-folded.png" folded || exit 1

# --- 3b. void below the panel dismisses -----------------------------------------
e2e_tap_text "$SPD"
e2e_wait_text "Increase speed" 10
XY=$(e2e_node_center "Skip silence")
adb_e shell input tap $XY
sleep 1
e2e_wait_gone "Increase speed" 10
e2e_assert_text "Play"
note "void tap below the panel dismissed it, still paused"

# --- 4. mutual exclusivity -------------------------------------------------------
# preamp -> speed (dismiss preamp first: the speed pill is hidden
# while the preamp overlay takes over the toolbar)
e2e_tap_text "dB"
e2e_wait_text "Preamp" 10
if e2e_text_on_screen "Increase speed"; then
    echo "e2e: FAIL - speed panel still open under preamp" >&2; exit 1
fi
tap_cover_art
e2e_wait_gone "Preamp" 10
SPD=$(speed_label)
e2e_tap_text "$SPD"
e2e_wait_text "Increase speed" 10
e2e_wait_gone "Preamp" 10
note "preamp -> speed: preamp closed, speed opened"
e2e_screenshot 03-switched-to-speed
# speed -> preamp (dismiss speed first: the dB pill is hidden while
# the speed overlay takes over the toolbar)
tap_cover_art
e2e_wait_gone "Increase speed" 10
e2e_tap_text "dB"
e2e_wait_text "Preamp" 10
e2e_wait_gone "Increase speed" 10
note "speed -> preamp: speed closed, preamp opened"
# preamp -> clip
e2e_tap_text "Clip"
e2e_wait_text "Set the end point" 10
e2e_wait_gone "Preamp" 10
note "preamp -> clip: preamp closed, clip opened"
e2e_screenshot 04-switched-to-clip
# clip -> speed
SPD=$(speed_label)
e2e_tap_text "$SPD"
e2e_wait_text "Increase speed" 10
e2e_wait_gone "Set the end point" 10
note "clip -> speed: clip closed, speed opened"

# --- 5. unfolded -------------------------------------------------------------------
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
e2e_wait_text "Increase speed" 20
e2e_screenshot 05-speed-open-unfolded
e2e_assert_status_bar_legible "$E2E_OUT/05-speed-open-unfolded.png" unfolded || exit 1
tap_cover_art
e2e_wait_gone "Increase speed" 10
e2e_screenshot 06-dismissed-unfolded
e2e_assert_status_bar_legible "$E2E_OUT/06-dismissed-unfolded.png" unfolded || exit 1
note "unfolded: artwork tap dismissed the speed panel"

echo "e2e: PASS - void/artwork taps dismiss the open panel with no side effects, slider drag and in-panel taps do not dismiss, panels are mutually exclusive (preamp/speed/clip), folded and unfolded" >&2
