#!/usr/bin/env bash
# podcasts: seek history — the "previous positions" dropdown on the player
# screen (port of the audiobook player's seek history).
#
# Regression coverage for the new feature + the paused-seek persistence it
# rides on:
#   1. play ~3 s, pause, drag the seek bar to ~60% (paused seek) → the seek
#      target is persisted immediately (it used to save the stale pre-seek
#      position; paused seeks got no later save to correct it)
#   2. the pre-seek position (~0:03) is snapshotted into the seek history
#   3. open the "Previous positions" dropdown → it lists the snapshot →
#      tap it → playback jumps back to 0:03 (label on the seek bar)
#   4. the jump itself snapshots the pre-jump position → reopening the menu
#      shows both entries, newest first (chain semantics: every jump is
#      itself undoable, same as the audiobook player)
#
# Fixture: one 120 s wav over loopback via `adb reverse` (streaming, same
# as 10-queue / 35-remember-last).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E History</title>
  <item>
    <title>E2E History Episode</title>
    <guid>hist-1</guid>
    <itunes:duration>120</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/hist-1.wav" type="audio/wav" length="10584044"/>
  </item>
</channel>
</rss>
XML

python3 - "$FIXTURE_DIR/hist-1.wav" <<'EOF'
import wave, math, struct, sys
path, hz, sec = sys.argv[1], 520, 120
w = wave.open(path, "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * sec):
    frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * hz * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF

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
adb_e shell input text 'http://127.0.0.1:8123/feed.xml'
e2e_tap_text "Subscribe"
e2e_wait_text "E2E History" 30

e2e_tap_text "E2E History"
e2e_wait_text "E2E History Episode" 30

# Center of the Nth node whose text/content-desc contains TARGET (row play
# icons vs the miniplayer button share content-desc "Play").
e2e_node_center_nth() { # TARGET N
    e2e_dump | E2E_TARGET="$1" E2E_N="$2" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
nth = int(os.environ["E2E_N"])
seen = 0
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target not in (tm and tm.group(1), dm and dm.group(1)):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    seen += 1
    if seen < nth:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    sys.exit(0)
sys.exit(f"node not found: {target} #{nth}")
'
}

# --- 1: play ~3 s, pause ------------------------------------------------------
ROW_Y=$(e2e_node_center "E2E History Episode" | cut -d" " -f2)
for N in 1 2 3; do
    PLAY_X=$(e2e_node_center_nth "Play" "$N" | cut -d" " -f1)
    adb_e shell input tap "$PLAY_X" "$ROW_Y"
    if e2e_wait_text "Collapse" 10; then break; fi
    [ "$N" = 3 ] && {
        echo "e2e: FAIL — could not start playback" >&2
        exit 1
    }
done
e2e_wait_text "Previous positions" 10  # player screen chrome is up
sleep 4                                # play ≈ 4–5 s, then pause freezes it
e2e_tap_text "Pause"
e2e_wait_text "Play" 10                # paused; position saved at pause

# --- 2: paused seek to ~60% via the seek bar ----------------------------------
# Compose Slider exposes a SeekBar node. A tap on the track sets the value
# to the tap point and fires onValueChangeFinished → seekTo(target).
SEEKBAR_BOUNDS=$(e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
for node in re.finditer(r"<node [^>]*>", xml):
    if "android.widget.SeekBar" not in node.group(0):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node.group(0))
    if bm:
        print(" ".join(bm.groups())); sys.exit(0)
sys.exit("no SeekBar node on screen")
')
[ -n "$SEEKBAR_BOUNDS" ] || { echo "e2e: FAIL — seek bar not found" >&2; exit 1; }
read -r BX1 BY1 BX2 BY2 <<< "$SEEKBAR_BOUNDS"
TAP_X=$((BX1 + (BX2 - BX1) * 60 / 100))
TAP_Y=$(((BY1 + BY2) / 2))
adb_e shell input tap "$TAP_X" "$TAP_Y"
sleep 2                                # seek save lands

# The seek target must be persisted (paused seek: nothing else saves it).
SEEK_MS=""
for i in $(seq 1 10); do
    P=$(adb_e shell run-as "$PKG" cat shared_prefs/episodes.xml 2>/dev/null \
        | grep -oE 'positionMs[^0-9]+[0-9]+' | head -1 | grep -oE '[0-9]+$' || true)
    if [ -n "$P" ] && [ "$P" -gt 30000 ]; then SEEK_MS=$P; break; fi
    sleep 1
done
[ -n "$SEEK_MS" ] || {
    echo "e2e: FAIL — paused seek did not persist its target" >&2
    exit 1
}
SEEK_LABEL=$(python3 -c "ms=$SEEK_MS//1000; print(f'{ms//60}:{ms%60:02d}')")
e2e_assert_text "$SEEK_LABEL"
note "paused seek persisted target $SEEK_LABEL (positionMs=$SEEK_MS)"

# --- 3: history snapshot exists and jumping back works ------------------------
# The pre-seek snapshot (~4 s) is in the history; read its exact value from
# the seek_history prefs (one JSON array per episode, newest first).
SNAP_MS=$(adb_e shell run-as "$PKG" cat shared_prefs/seek_history.xml 2>/dev/null \
    | grep -oE '\[[0-9, ]*\]' | head -1 | tr -d '[] ' | awk -F, '{print $1}' || true)
[ -n "$SNAP_MS" ] && [ "$SNAP_MS" -gt 0 ] 2>/dev/null || {
    echo "e2e: FAIL — no seek-history snapshot persisted" >&2
    exit 1
}
SNAP_LABEL=$(python3 -c "ms=$SNAP_MS//1000; print(f'{ms//60}:{ms%60:02d}')")
note "history snapshot: $SNAP_LABEL (positionMs=$SNAP_MS)"

e2e_tap_text "Previous positions"
e2e_wait_text "$SNAP_LABEL" 10         # dropdown lists the snapshot
e2e_screenshot 01-history-dropdown
e2e_tap_text "$SNAP_LABEL"             # jump back
sleep 2                                # jump + save land
e2e_wait_text "Previous positions" 5
e2e_assert_text "$SNAP_LABEL"          # seek bar label shows the jumped-to time
JUMP_MS=$(adb_e shell run-as "$PKG" cat shared_prefs/episodes.xml 2>/dev/null \
    | grep -oE 'positionMs[^0-9]+[0-9]+' | head -1 | grep -oE '[0-9]+$' || true)
DELTA=$((JUMP_MS - SNAP_MS))
[ -n "$JUMP_MS" ] && [ "$DELTA" -ge -2000 ] && [ "$DELTA" -le 2000 ] 2>/dev/null || {
    echo "e2e: FAIL — jump did not land at $SNAP_LABEL (positionMs=$JUMP_MS)" >&2
    exit 1
}
note "jumped back to $SNAP_LABEL (positionMs=$JUMP_MS)"

# --- 4: the jump itself is undoable (chain semantics) --------------------------
e2e_tap_text "Previous positions"
e2e_wait_text "$SEEK_LABEL" 10         # the pre-jump position is now in the list too
e2e_screenshot 02-history-chain
adb_e shell input keyevent 4           # close the popup (back dismisses DropdownMenu)
sleep 1

echo "e2e: PASS — seek history snapshots, jumps back, and chains"
