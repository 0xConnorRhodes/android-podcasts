#!/usr/bin/env bash
# podcasts: player drag REVERSAL in one continuous touch (regression).
#
# Connor, 2026-11-11: on the full player, swipe PARTIALLY down (starting
# the collapse drag), then swipe back UP past the start point, all
# without lifting the finger. The UI ended up broken: the player stayed
# stuck partway down the screen and the queue sheet sat partway over it;
# dismissing the sheet left the player still stuck, and only another
# down-then-up swipe recovered it.
#
# Root cause (PlayerScreen's Scaffold drag detector): the gesture target
# was NOT latched — `sheetDrag` was re-evaluated on every move
# (`dragAmount < 0` flips a player drag into a sheet drag mid-touch), so
# the reversal retargeted the gesture to the sheet, stranding dragY at
# its partial offset (onDragEnd settled only the sheet) while sheetY
# rose from parked and its settle raced the abandoned state.
#
# This scenario drives the exact gesture with a single motionevent
# stream (DOWN, MOVE steps down 350px, MOVE steps up 550px, UP — no lift
# in between) and asserts the consistent end state: player fully back at
# rest (Collapse chevron at its baseline y), queue sheet NOT on screen
# at all. Then it re-checks the normal gestures still work: swipe up
# opens the sheet fully, swipe down dismisses it, swipe down on the
# player collapses to the list.
#
# Fixture mirrors 10-queue.sh (two 90 s tone wavs over adb reverse).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Queue Second</title>
    <guid>q-2</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/q-2.wav" type="audio/wav" length="7938044"/>
  </item>
  <item>
    <title>E2E Queue First</title>
    <guid>q-1</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/q-1.wav" type="audio/wav" length="7938044"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/q-1.wav" "$FIXTURE_DIR/q-2.wav" <<'EOF'
import wave, math, struct, sys
for path, hz in (sys.argv[1], 520), (sys.argv[2], 660):
    w = wave.open(path, "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * 90):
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

e2e_tap_text "Add feed"
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30

e2e_tap_text "E2E Show"
e2e_wait_text "E2E Queue Second" 30
e2e_wait_text "E2E Queue First" 15

# Queue episode two, then play episode one (same steps as 10-queue).
e2e_tap_text "More options"
e2e_wait_text "Play last" 10
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10

PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Queue First" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
sleep 1
e2e_screenshot 01-player

# Top y of the Collapse chevron = the player's vertical offset baseline.
collapse_top() {
    e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
m = re.search(r"content-desc=\"Collapse\"[^>]*bounds=\"\[\d+,(\d+)\]\[\d+,\d+\]\"", xml)
print(m.group(1) if m else "ABSENT")
'
}
BASE_TOP=$(collapse_top)
if [ "$BASE_TOP" = "ABSENT" ]; then
    echo "e2e: FAIL — Collapse chevron not found on the player" >&2
    exit 1
fi
note "baseline: Collapse top y = $BASE_TOP"

# --- THE REVERSAL GESTURE: one touch, down 350px then up 550px --------------
# A single adb shell invocation chains the motionevents, so the finger
# never lifts between the down-drag and the up-drag. Start on the cover
# art (540,1200): drags there reach the Scaffold's vertical detector.
GESTURE=$(python3 - <<'EOF'
x, y0, down, up = 540, 1200, 350, 550
cmds = [f"input motionevent DOWN {x} {y0}"]
y = y0
while y < y0 + down:
    y = min(y + 50, y0 + down)
    cmds.append(f"input motionevent MOVE {x} {y} && sleep 0.12")
target = y0 + down - up
while y > target:
    y = max(y - 50, target)
    cmds.append(f"input motionevent MOVE {x} {y} && sleep 0.12")
cmds.append("sleep 0.4")
cmds.append(f"input motionevent UP {x} {y}")
print(" && ".join(cmds))
EOF
)
adb_e shell "$GESTURE"
sleep 2
e2e_screenshot 02-after-reversal

# The sheet must not be on screen in ANY position: parked sheet nodes
# are invisibleToUser, so NOW PLAYING present at all = sheet (partly) up.
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — reversal left the queue sheet (partly) covering the player" >&2
    exit 1
fi
TOP=$(collapse_top)
if [ "$TOP" = "ABSENT" ]; then
    echo "e2e: FAIL — player gone after reversal (Collapse absent)" >&2
    exit 1
fi
DIFF=$((TOP - BASE_TOP)); DIFF=${DIFF#-}
if [ "$DIFF" -gt 24 ]; then
    echo "e2e: FAIL — reversal stranded the player ${DIFF}px from its rest position (Collapse top $TOP vs baseline $BASE_TOP)" >&2
    exit 1
fi
note "reversal in one touch: player back at rest (Collapse top $TOP vs baseline $BASE_TOP), sheet fully parked"

# --- normal gestures still work afterwards ----------------------------------
# Swipe up opens the sheet fully.
adb_e shell input swipe 540 2250 540 700 300
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "UP NEXT" 10
e2e_screenshot 03-sheet-open
note "swipe up opens the sheet after the reversal"

# Swipe down on the sheet chrome dismisses it; player still at rest.
HDR_Y=$(e2e_node_center "NOW PLAYING" | cut -d" " -f2)
adb_e shell input swipe 200 "$HDR_Y" 200 $((HDR_Y + 1300)) 300
sleep 1
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — swipe down did not dismiss the sheet after the reversal" >&2
    exit 1
fi
TOP=$(collapse_top)
if [ "$TOP" = "ABSENT" ]; then
    echo "e2e: FAIL — player gone after sheet dismissal (Collapse absent)" >&2
    exit 1
fi
DIFF=$((TOP - BASE_TOP)); DIFF=${DIFF#-}
if [ "$DIFF" -gt 24 ]; then
    echo "e2e: FAIL — player not at rest after sheet dismissal (Collapse top $TOP vs baseline $BASE_TOP)" >&2
    exit 1
fi
e2e_screenshot 04-sheet-dismissed
note "swipe down dismisses the sheet; player at rest"

# Swipe down on the player collapses to the list.
adb_e shell input swipe 540 900 540 2250 300
sleep 1
if e2e_text_on_screen "Collapse"; then
    echo "e2e: FAIL — swipe down on the player did not collapse to the list" >&2
    exit 1
fi
e2e_screenshot 05-collapsed-to-list
note "swipe down on the player collapsed to the list"

echo "e2e: PASS — mid-drag reversal ends consistent (player at rest, sheet parked); swipe-up sheet, swipe-down dismiss, swipe-down collapse all still work" >&2
