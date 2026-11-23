#!/usr/bin/env bash
# podcasts: background playback smoke for the media3-native build (v89).
#
# v89 removed the app's custom audio-focus handling (the v82 controller
# and the v88 stall watchdog) and restored media3's own handling
# (setAudioAttributes(attrs, /* handleAudioFocus = */ true) — the
# Audiobook Player pattern). This scenario replaces
# 86-background-focus-stall, which existed solely to verify that custom
# handling. It asserts the behavior media3 gives for free:
#
#   1  playback starts from the episode row's play icon.
#   2  backgrounded + screen off, playback keeps advancing (session
#      position read twice across a screen-off window, must move).
#   3  a simulated focus event — an incoming GSM call through the
#      emulator console, which takes transient telephony focus — pauses
#      playback, and cancelling the call (holder releases focus)
#      auto-resumes it: stock media3's transient loss → gain path.
#
# A PERMANENT focus claim now pauses until the user presses play
# (media3 abandons focus on a permanent loss, so no gain can arrive).
# That is the accepted v89 behavior: Connor runs the media3-native build
# and watches on-device whether background stops recur; custom focus
# handling returns only if the issue proves long-running in practice
# (see $home_repo/apps/android/learnings/
# background-playback-stops-on-focus-loss.md).
#
# Posture: runs as-is on the phone AVD and via --device-class fold for
# the fold posture. Asserts read dumpsys media_session PlaybackState,
# which works with the screen off.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
PORT=8126
ADVANCE_WINDOW_S=22          # screen-off window for the advance check
ADVANCE_MIN_MS=8000          # session position must move at least this much
trap 'adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true' EXIT

adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

# --- fixture: one long episode (360 s — must outlast the whole run) ----------
FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>Focus Show</title>
  <item>
    <title>Focus Episode</title>
    <guid>fx-1</guid>
    <itunes:duration>360</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/long.wav" type="audio/wav" length="31752000"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/long.wav" <<'EOF'
import wave, math, struct, sys
w = wave.open(sys.argv[1], "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 10):
    frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * 520 * i / 44100)))
block = bytes(frames)
for _ in range(36):
    w.writeframes(block)
w.close()
EOF
python3 -m http.server $PORT --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true; adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true' EXIT
adb_e reverse tcp:$PORT tcp:$PORT

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

# The fold AVD's IME occasionally drops the last typed character; instead
# of micro-repairing the field, retry the whole add (Subscribe validates:
# the episode list only appears on a successful fetch).
add_feed_ok=0
for attempt in 1 2 3; do
    if [ "$attempt" -gt 1 ]; then
        if e2e_text_on_screen "Cancel"; then
            e2e_tap_text "Cancel"
            sleep 1
        fi
    fi
    e2e_tap_text "More options"
    e2e_wait_text "Add podcast" 10
    e2e_tap_text "Add podcast"
    e2e_wait_text "Paste an RSS feed URL" 15 || continue
    adb_e shell "input text 'http://127.0.0.1:$PORT/'"
    sleep 1
    adb_e shell "input text 'feed.xml'"
    sleep 1
    SUB_XY=$(e2e_node_center "Subscribe") || continue
    adb_e shell input tap $SUB_XY
    if e2e_wait_text "Focus Episode" 25; then
        add_feed_ok=1
        break
    fi
done
[ "$add_feed_ok" = 1 ] || {
    echo "e2e: FAIL - fixture feed could not be added in 3 attempts" >&2
    exit 1
}
note "fixture feed added (attempt $attempt)"

# --- session-state helpers (dumpsys works with the screen off) ---------------
sess_state() {
    adb_e shell dumpsys media_session | grep -m1 "state=PlaybackState" |
        sed -E 's/.*state=([A-Z_]+\([0-9]\)).*/\1/'
}
sess_pos() {
    adb_e shell dumpsys media_session | grep -m1 "state=PlaybackState" |
        sed -E 's/.*position=([0-9]+).*/\1/'
}
wait_state() { # STATE TIMEOUT_S LABEL
    local want="$1" timeout="$2" label="$3" t=0 s=x
    while [ "$t" -lt "$timeout" ]; do
        s=$(sess_state)
        if [ "$s" = "$want" ]; then
            note "$label after ${t}s"
            return 0
        fi
        sleep 2; t=$((t + 2))
    done
    echo "e2e: FAIL - $label: never reached $want within ${timeout}s (last=$s)" >&2
    return 1
}
wait_not_playing() { # TIMEOUT_S LABEL — transient focus loss may pause via
    # playWhenReady (PAUSED) or suppression-only (state still PLAYING in the
    # session record until its next refresh); accept anything but PLAYING.
    local timeout="$1" label="$2" t=0 s
    while [ "$t" -lt "$timeout" ]; do
        s=$(sess_state)
        if [ "$s" != "PLAYING(3)" ]; then
            note "$label after ${t}s (state=$s)"
            return 0
        fi
        sleep 2; t=$((t + 2))
    done
    echo "e2e: FAIL - $label: still PLAYING(3) after ${timeout}s" >&2
    return 1
}

# play from the row's play icon, then background + screen off
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "Focus Episode" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
adb_e shell input keyevent 3        # HOME: app to background
sleep 2
adb_e shell input keyevent 26       # screen off
sleep 1

e2e_screenshot 01-playing-before || true
if [ "$(sess_state)" != "PLAYING(3)" ]; then
    echo "e2e: FAIL - playback did not start (state=$(sess_state))" >&2
    exit 1
fi
note "episode playing in background, screen off"

# --- background + screen-off advance -----------------------------------------
P0=$(sess_pos)
sleep $ADVANCE_WINDOW_S
P1=$(sess_pos)
DELTA=$((P1 - P0))
if [ "$DELTA" -lt "$ADVANCE_MIN_MS" ]; then
    echo "e2e: FAIL - background screen-off advance: position moved ${DELTA}ms in ${ADVANCE_WINDOW_S}s (need >=${ADVANCE_MIN_MS}) pos0=$P0 pos1=$P1 state=$(sess_state)" >&2
    exit 1
fi
note "screen-off advance: +${DELTA}ms over ${ADVANCE_WINDOW_S}s"

# --- focus event: incoming GSM call takes transient telephony focus ----------
adb_e shell input keyevent 224      # WAKEUP (app stays backgrounded)
adb_e shell wm dismiss-keyguard >/dev/null 2>&1 || true
sleep 2
adb_e emu gsm call 15551234 >/dev/null || {
    echo "e2e: FAIL - emulator console gsm call failed" >&2
    exit 1
}
wait_not_playing 20 "focus event: paused by incoming call"
adb_e emu gsm cancel 15551234 >/dev/null || {
    echo "e2e: FAIL - emulator console gsm cancel failed" >&2
    exit 1
}
wait_state "PLAYING(3)" 30 "focus event: auto-resumed after the holder released"
note "stock media3 pause/resume across the simulated focus event OK"

# --- foreground sanity: manual control still works ---------------------------
adb_e shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
if e2e_wait_text "Focus Episode" 25 || e2e_text_on_screen "Collapse"; then
    note "foreground: app UI up with the episode"
else
    echo "e2e: FAIL - foreground: app UI not visible" >&2
    exit 1
fi
e2e_screenshot 99-foreground-after || true

note "smoke passed"
