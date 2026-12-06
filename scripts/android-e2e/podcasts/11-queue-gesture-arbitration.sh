#!/usr/bin/env bash
# podcasts: queue-row gesture direction arbitration (2026-12-06).
#
# The queue sheet and the queue rows run competing gesture detectors.
# Before this change a downward swipe starting on a row with slight
# sideways drift was captured by the row's SwipeToDismissBox (claims on
# horizontal movement alone): the sheet never dismissed and the episode
# sometimes got swiped off by accident. The rows now arbitrate
# direction over a 48dp decision distance: only a clearly
# sideways-dominant drag (|dx| > 1.73 * |dy|) becomes a row swipe;
# anything steeper belongs to the sheet / list, and while the drag is
# inside the decision distance both components track the finger (the
# row follows dx unconsumed, the sheet/list follow dy).
#
# Verifies, on the queue sheet:
#   1. a slow DOWN-DOMINANT DIAGONAL swipe starting on a row dismisses
#      the sheet, with mid-gesture screenshots captured inside the
#      arbitration window (both the row and the sheet displaced — the
#      no-dead-zone responsiveness check) and after the lock
#   2. the queue is unchanged after that dismissal (episode NOT removed)
#   3. long-press drag still reorders rows
#   4. a clean horizontal swipe on a row still removes the episode
#   5. a straight-down swipe on a row still dismisses the sheet
#
# Fixture mirrors 10-queue.sh: real 90 s tone wavs over loopback so the
# playing episode never ends mid-scenario.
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
    <title>E2E Queue Third</title>
    <guid>q-3</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/q-3.wav" type="audio/wav" length="7938044"/>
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
python3 - "$FIXTURE_DIR/q-1.wav" "$FIXTURE_DIR/q-2.wav" "$FIXTURE_DIR/q-3.wav" <<'EOF'
import wave, math, struct, sys
for path, hz in (sys.argv[1], 520), (sys.argv[2], 660), (sys.argv[3], 740):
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

e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
e2e_subscribe_feed_url "http://127.0.0.1:8123/feed.xml"
e2e_wait_text "E2E Show" 30

e2e_tap_text "E2E Show"
e2e_wait_text "E2E Queue Second" 30
e2e_wait_text "E2E Queue Third" 15
e2e_wait_text "E2E Queue First" 15

# --- queue Second (top row's menu) and Third (second row's menu) -------------
e2e_tap_text "More options"
e2e_wait_text "Play last" 10
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10
read -r M3X M3Y <<< "$(e2e_node_center_nth "More options" 2)"
adb_e shell input tap "$M3X" "$M3Y"
e2e_wait_text "Play last" 10
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10
note "queued Second and Third"

# --- play First now -----------------------------------------------------------
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Queue First" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30

# --- open the queue sheet -----------------------------------------------------
e2e_swipe_player_up
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "UP NEXT" 10
e2e_wait_text "2 episodes" 10
e2e_screenshot 01-sheet-open

read -r W H <<< "$(e2e_disp_size)"
SECOND_Y=$(e2e_node_center "E2E Queue Second" | cut -d" " -f2)
THIRD_Y=$(e2e_node_center "E2E Queue Third" | cut -d" " -f2)
[ "$SECOND_Y" -lt "$THIRD_Y" ] || { echo "e2e: FAIL — unexpected initial row order" >&2; exit 1; }

# --- 1+2. diagonal-down drag on a row: sheet dismisses, queue intact --------
# dx:dy is about 1:2.6 — clearly down-dominant (the arbitration locks
# horizontal only past 1.73:1 the other way), the shape of Connor's
# failing gesture. Injected as explicit motion events, not `input
# swipe`: the drag needs a slow stepped phase through the arbitration
# window (48dp of travel) so screenshots can land while both components
# are tracking, then a fast tail so the release velocity passes the
# sheet's fling commit (a uniformly slow swipe ends below both commit
# thresholds — fraction ~0.50 < 0.56 and ~0 velocity — and the sheet
# springs back, which says nothing about the arbitration).
SX=$((W * 30 / 100)); EX=$((SX + 414)); EY=$((SECOND_Y + H * 46 / 100))
(
    adb_e shell input motionevent DOWN "$SX" "$SECOND_Y" >/dev/null 2>&1 || true
    for i in 1 2 3 4 5 6; do
        adb_e shell input motionevent MOVE \
            $((SX + 47 * i / 6)) $((SECOND_Y + 123 * i / 6)) >/dev/null 2>&1 || true
        sleep 0.18
    done
    for i in 1 2 3 4 5 6 7; do
        adb_e shell input motionevent MOVE \
            $((SX + 47 + 367 * i / 7)) $((SECOND_Y + 123 + (EY - SECOND_Y - 123) * i / 7)) \
            >/dev/null 2>&1 || true
        sleep 0.03
    done
    adb_e shell input motionevent UP "$EX" "$EY" >/dev/null 2>&1 || true
) &
SWIPE_PID=$!
sleep 1
e2e_screenshot 02-mid-gesture-in-window
sleep 1
e2e_screenshot 03-mid-gesture-after-lock
wait $SWIPE_PID
sleep 1
e2e_assert_text "Collapse"
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — diagonal-down swipe on a row did not dismiss the sheet" >&2
    exit 1
fi
note "diagonal-down swipe on a row dismissed the sheet"

e2e_swipe_player_up
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "2 episodes" 10
e2e_assert_text "E2E Queue Second"
e2e_assert_text "E2E Queue Third"
e2e_screenshot 04-queue-intact
note "queue unchanged after the diagonal dismissal"

# --- 3. long-press drag still reorders ---------------------------------------
# The reorder detector needs the press held past the long-press timeout
# BEFORE any movement; `input draganddrop`'s built-in hold is shorter
# than that here (its drag then goes to the sheet and can dismiss it),
# so lead with explicit motion events (deterministic hold), re-open the
# sheet and re-measure before every attempt.
ensure_sheet_open() {
    if ! e2e_text_on_screen "NOW PLAYING"; then
        e2e_swipe_player_up
        e2e_wait_text "NOW PLAYING" 10
    fi
}
third_above_second() {
    local ty sy
    ty=$(e2e_node_center "E2E Queue Third" 2>/dev/null | cut -d" " -f2) || return 1
    sy=$(e2e_node_center "E2E Queue Second" 2>/dev/null | cut -d" " -f2) || return 1
    [ -n "$ty" ] && [ -n "$sy" ] && [ "$ty" -lt "$sy" ]
}
reorder_motionevent() { # HOLD_S
    ensure_sheet_open
    local sy ty cx target
    sy=$(e2e_node_center "E2E Queue Second" | cut -d" " -f2)
    ty=$(e2e_node_center "E2E Queue Third" | cut -d" " -f2)
    cx=$((W / 2)); target=$((sy - 40))
    adb_e shell input motionevent DOWN "$cx" "$ty" >/dev/null 2>&1 || true
    sleep "$1"
    local i my
    for i in $(seq 1 12); do
        my=$(( ty + (target - ty) * i / 12 ))
        adb_e shell input motionevent MOVE "$cx" "$my" >/dev/null 2>&1 || true
        sleep 0.12
    done
    adb_e shell input motionevent UP "$cx" "$target" >/dev/null 2>&1 || true
    sleep 2
    third_above_second
}
reorder_draganddrop() {
    ensure_sheet_open
    local sy ty cx target
    sy=$(e2e_node_center "E2E Queue Second" | cut -d" " -f2)
    ty=$(e2e_node_center "E2E Queue Third" | cut -d" " -f2)
    cx=$((W / 2)); target=$((sy - 40))
    adb_e shell input draganddrop "$cx" "$ty" "$cx" "$target" 2000 >/dev/null 2>&1 || true
    sleep 2
    third_above_second
}
DRAG_OK=0
reorder_motionevent 1.0 && DRAG_OK=1
if [ "$DRAG_OK" != "1" ]; then
    note "motionevent reorder failed; trying draganddrop"
    reorder_draganddrop && DRAG_OK=1
fi
if [ "$DRAG_OK" != "1" ]; then
    note "draganddrop reorder failed; retrying motionevent with a longer hold"
    reorder_motionevent 1.4 && DRAG_OK=1
fi
[ "$DRAG_OK" = "1" ] || { echo "e2e: FAIL — long-press drag did not reorder the queue" >&2; exit 1; }
ensure_sheet_open
e2e_screenshot 05-reordered
note "long-press drag reordered Third above Second"

# --- 4. clean horizontal swipe removes the episode ----------------------------
ensure_sheet_open
THIRD_Y=$(e2e_node_center "E2E Queue Third" | cut -d" " -f2)
adb_e shell input swipe $((W * 83 / 100)) "$THIRD_Y" $((W * 14 / 100)) "$THIRD_Y" 300
sleep 1
e2e_wait_text "1 episode" 10
if e2e_text_on_screen "E2E Queue Third"; then
    echo "e2e: FAIL — horizontal swipe did not remove the episode" >&2
    exit 1
fi
e2e_assert_text "E2E Queue Second"
e2e_screenshot 06-after-remove
note "horizontal swipe removed the episode"

# --- 5. straight-down swipe on the remaining row dismisses --------------------
SECOND_Y=$(e2e_node_center "E2E Queue Second" | cut -d" " -f2)
adb_e shell input swipe $((W / 2)) "$SECOND_Y" $((W / 2)) $((SECOND_Y + H * 46 / 100)) 300
sleep 1
e2e_assert_text "Collapse"
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — straight-down swipe on a row did not dismiss the sheet" >&2
    exit 1
fi
note "straight-down swipe on a row dismissed the sheet"

echo "e2e: PASS — diagonal-down dismiss with queue intact, reorder, horizontal remove, straight-down dismiss" >&2
