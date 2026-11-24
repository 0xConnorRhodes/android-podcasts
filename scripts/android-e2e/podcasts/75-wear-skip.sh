#!/usr/bin/env bash
# podcasts: Wear OS media controls' forward/back arrows = ±30 s skip.
#
# The Wear player dispatches the session's skip-to-next/previous (compat
# ACTION_SKIP_TO_NEXT/PREVIOUS); a single-item ExoPlayer timeline advertised
# neither command, so the Wear arrows were dead. PlaybackService now wraps
# the session player in WearSkipPlayer: it advertises the commands and maps
# them to ±30 s skips through PlayerConnection. This scenario verifies the
# wiring through the REAL compat path — no in-app button is touched:
#   1. dumpsys media_session shows the podcasts session's PlaybackState
#      advertising ACTION_SKIP_TO_PREVIOUS (16) and ACTION_SKIP_TO_NEXT
#      (32) — the bits Wear reads to enable and dispatch the arrows;
#   2. dispatching the media-key "next" jumps the position ~+30 s (a Wear
#      next-arrow tap takes the same route: media button → compat stub
#      onSkipToNext → COMMAND_SEEK_TO_NEXT → WearSkipPlayer.seekToNext);
#   3. media-key "previous" jumps back (position below where it was,
#      same episode — episode navigation is NOT wired here);
#   4. player screenshots in folded AND unfolded posture (wm override).
#
# Dispatch tool: `cmd media_session dispatch next|previous` — the `media`
# shell command does not exist on the API 35 emulator image, and the cmd
# form takes lowercase key names, not KEYCODE_* names.
#
# Fixture: 300 s tone wav over loopback via adb reverse. Port 8126.
# (300 s: the unfolded leg’s dump-driven polls are slow and playback
# keeps running — a 120 s fixture ended mid-assertion once.)
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

# First m:ss clock text on the player screen is the current position
# (the duration clock follows it; titles do not match the anchored
# pattern).
player_pos_sec() {
    e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
for m in re.finditer(r"text=\"(\d+):(\d{2})\"", xml):
    print(int(m.group(1)) * 60 + int(m.group(2)))
    sys.exit(0)
sys.exit(1)
' 2>/dev/null
}

require_pos() { # ARITH-EXPR(on $p) LABEL [POLLS] — poll the player clock
    local label="$2" polls="${3:-8}" p="" i
    for i in $(seq 1 "$polls"); do
        p=$(player_pos_sec || true)
        if [ -n "$p" ] && eval "(( $1 ))"; then
            note "$label: position ${p}s"
            return 0
        fi
        sleep 1
    done
    echo "e2e: FAIL - $label: position never satisfied ($1), last=${p:-none}" >&2
    return 1
}

# Position read retrying until it lands in [MIN,MAX]; P0 holds the value.
read_pos_in_range() { # MIN MAX LABEL
    P0=""
    local min="$1" max="$2" label="$3" i
    for i in $(seq 1 8); do
        P0=$(player_pos_sec || true)
        if [ -n "$P0" ] && [ "$P0" -ge "$min" ] && [ "$P0" -le "$max" ]; then
            note "$label: position ${P0}s"
            return 0
        fi
        sleep 1
    done
    echo "e2e: FAIL - $label: position never in [$min,$max] (last=${P0:-none})" >&2
    return 1
}

# PlaybackState actions of the podcasts media session, decimal on stdout.
# dumpsys format on API 35 lists sessions under "sessions stack:"; the
# podcasts block carries state=PlaybackState {... actions=N ...}.
session_actions() {
    adb_e shell dumpsys media_session | python3 -c '
import re, sys
txt = sys.stdin.read()
stack = txt.split("sessions stack")
tail = stack[1] if len(stack) > 1 else txt
m = re.search(
    r"com\.connor\.podcasts2[\s\S]*?state=PlaybackState \{[^}]*actions=(0x[0-9a-fA-F]+|\d+)",
    tail,
)
if not m:
    sys.exit(2)
v = m.group(1)
print(int(v, 16) if v.startswith("0x") else int(v))
'
}

# Compat queue size of the podcasts media session, decimal on stdout.
# The Wear companion derives the card's arrow support from the bridged
# TIMELINE (native next/previous window facts), so the sentinel windows
# around the episode are what makes the arrows enable — assert the shape:
# a previous window, the episode, a next window (size >= 3).
session_queue_size() {
    adb_e shell dumpsys media_session | python3 -c '
import re, sys
txt = sys.stdin.read()
stack = txt.split("sessions stack")
tail = stack[1] if len(stack) > 1 else txt
m = re.search(
    r"com\.connor\.podcasts2[\s\S]*?queueTitle=[^,]*, size=(\d+)",
    tail,
)
print(m.group(1) if m else "")
'
}

assert_timeline_has_windows() { # LABEL
    local label="$1" q="" i
    for i in $(seq 1 10); do
        q=$(session_queue_size || true)
        if [ -n "$q" ] && [ "$q" -ge 3 ] 2>/dev/null; then
            note "$label: timeline exposes $q windows (prev + episode + next)"
            return 0
        fi
        sleep 1
    done
    echo "e2e: FAIL - $label: timeline never exposed 3+ windows (size=${q:-none})" >&2
    return 1
}

assert_skip_actions_advertised() { # LABEL
    local label="$1" a="" i
    for i in $(seq 1 10); do
        a=$(session_actions || true)
        if [ -n "$a" ]; then
            # ACTION_SKIP_TO_PREVIOUS = 16 (bit 4), ACTION_SKIP_TO_NEXT = 32 (bit 5)
            if python3 -c "import sys; sys.exit(0 if int('$a') & 48 == 48 else 1)" 2>/dev/null; then
                note "$label: actions=$a advertise SKIP_TO_NEXT|SKIP_TO_PREVIOUS"
                return 0
            fi
            note "$label: session up but actions=$a lack skip bits yet; retrying"
        fi
        sleep 1
    done
    echo "e2e: FAIL - $label: skip actions never advertised (actions=${a:-none})" >&2
    return 1
}

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/wear.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>Wear Skip Show</title>
  <item>
    <title>E2E Wear Episode</title>
    <guid>we-1</guid>
    <itunes:duration>300</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/we-1.wav" type="audio/wav" length="26460000"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR" <<'EOF'
import wave, math, struct, sys, os
w = wave.open(os.path.join(sys.argv[1], "we-1.wav"), "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 300):
    frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * 520 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF

python3 -m http.server 8126 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8126 tcp:8126

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'http://127.0.0.1:8126/wear.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "Wear Skip Show" 30
e2e_tap_text "Back"
e2e_wait_text "More options" 15

# --- start playback: single episode, no skips, 1.00x -----------------------
e2e_tap_text "Wear Skip Show"
e2e_wait_text "E2E Wear Episode" 30
e2e_tap_text "More options"
e2e_wait_text "Play last" 10
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10
# Row Play icon (content-desc "Play") + the episode row's Y — same start
# the other scenarios use; tapping the row itself opens the episode sheet.
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Wear Episode" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
require_pos 'p >= 2 && p <= 12' "playback started"
note "playback started on the wear fixture"

# --- 1. the session advertises the skip actions ----------------------------
assert_skip_actions_advertised "folded playback"
# The timeline shape is what actually flips the Wear card's arrows: the
# companion reads next/previous-window facts off the bridged queue.
assert_timeline_has_windows "folded playback"
e2e_screenshot 01-player-folded-playing

# --- 2. media-key next = +30 s ---------------------------------------------
# Strict jump check: within 3 polls a +30 skip must put the position at
# least P0+25; dump-driven polls drift ~4 s each, so plain playback cannot
# reach that bar. (A loose p>=25 assertion can be satisfied by playback
# crawling upward and prove nothing.)
read_pos_in_range 5 120 "position before next-dispatch" || exit 1
adb_e shell cmd media_session dispatch next >/dev/null
require_pos "p >= $((P0 + 25))" "next-dispatch jumped forward" 3
e2e_screenshot 02-player-folded-after-next
assert_skip_actions_advertised "folded after next"

# --- 3. media-key previous = -30 s ------------------------------------------
# Position only moves up between dispatches (playing), so any reading below
# P1-15 can only be the skip landing; drift alone can never go down.
read_pos_in_range 16 150 "steady before previous-dispatch" || exit 1
adb_e shell cmd media_session dispatch previous >/dev/null
require_pos "p <= $((P0 - 15))" "previous-dispatch jumped back" 3
# Still the same episode: the arrows must NOT have navigated episodes.
e2e_assert_text "E2E Wear Episode"
e2e_screenshot 03-player-folded-after-previous
note "media next/previous both mapped to ±30 s within the same episode"

# --- 4. unfolded posture: session survives the activity recreation ---------
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
assert_skip_actions_advertised "unfolded playback"
read_pos_in_range 5 150 "position before unfolded next-dispatch" || exit 1
adb_e shell cmd media_session dispatch next >/dev/null
require_pos "p >= $((P0 + 25))" "unfolded next-dispatch jumped forward" 3
e2e_assert_text "E2E Wear Episode"
e2e_screenshot 04-player-unfolded-after-next
read_pos_in_range 16 240 "steady before unfolded previous-dispatch" || exit 1
adb_e shell cmd media_session dispatch previous >/dev/null
require_pos "p <= $((P0 - 15))" "unfolded previous-dispatch jumped back" 3
e2e_assert_text "E2E Wear Episode"
e2e_screenshot 05-player-unfolded-after-previous
note "unfolded posture: session still advertises and skips"

adb_e shell wm size reset
adb_e shell wm density reset
sleep 3

echo "e2e: PASS - skip actions advertised, 3-window timeline exposed, media next/previous dispatches jumped ±30 s in the same episode, folded + unfolded screenshots captured" >&2
