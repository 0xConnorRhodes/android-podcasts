#!/usr/bin/env bash
# podcasts: queue-row gesture direction arbitration (2026-12-06).
#
# The queue sheet and the queue rows run competing gesture detectors.
# Before this change a downward swipe starting on a row with slight
# sideways drift was captured by the row's SwipeToDismissBox (claims on
# horizontal movement alone): the sheet never dismissed and the episode
# sometimes got swiped off by accident. The rows now arbitrate direction
# over a 48dp decision distance: only a clearly sideways-dominant drag
# (|dx| > 1.73 * |dy|) becomes a row swipe; anything steeper belongs to
# the sheet / list, and while the drag is inside the decision distance
# both components track the finger (the row follows dx unconsumed, the
# sheet/list follow dy).
#
# Runs on the emulator pool and on a real device (the e2etest build type
# there: own applicationId, test databases, nothing of the production
# install is touched):
#   scripts/bin/android-e2e podcasts 11-queue-gesture-arbitration --serial <adb serial> --build-type e2etest
#
# Gestures with a point of interest before the release are explicit
# `input motionevent` streams, so the finger can be HELD DOWN at an exact
# position while the scenario screenshots and measures it (uiautomator
# bounds follow the row's and the sheet's offsets). Holding is safe: the
# reorder long press only arms while the finger stays within touch slop,
# so a held drag never turns into a reorder. `input swipe` is used only
# where nothing needs measuring before the release.
#
# Verifies, on the queue sheet:
#   1. a slow DOWN-DOMINANT DIAGONAL drag on a row: inside the decision
#      window the row has followed dx and the sheet has followed dy (no
#      dead zone); past it the row is back at rest while the sheet keeps
#      following (the loser springs back on lock); released, the sheet
#      dismisses
#   2. the queue is unchanged after that dismissal (episode NOT removed)
#   3. long-press drag still reorders rows
#   4. a clean horizontal swipe on a row still removes the episode
#   5. a straight-down swipe on a row still dismisses the sheet
#   6. a slow horizontal drag (held past the long-press timeout inside the
#      window) is a swipe, not a reorder: the row follows and is removed
#
# Fixture mirrors 10-queue.sh: real 90 s tone wavs over loopback, played
# then paused, so the now-playing episode never ends mid-scenario and the
# UI sits still for uiautomator between gestures.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }
PKG="${E2E_PKG:?}"

# --- helpers ------------------------------------------------------------------
touch_down() { adb_e shell input motionevent DOWN "$1" "$2" >/dev/null 2>&1 || true; }
touch_move() { adb_e shell input motionevent MOVE "$1" "$2" >/dev/null 2>&1 || true; }
touch_up()   { adb_e shell input motionevent UP "$1" "$2" >/dev/null 2>&1 || true; }

# Step the one down pointer from (X, Y) to (X2, Y2) in N injected moves.
touch_glide() { # X Y X2 Y2 N [PAUSE_S]
    local x="$1" y="$2" x2="$3" y2="$4" n="${5:-4}" pause="${6:-0.05}" i
    for i in $(seq 1 "$n"); do
        touch_move $(( x + (x2 - x) * i / n )) $(( y + (y2 - y) * i / n ))
        sleep "$pause"
    done
}

ensure_sheet_open() {
    if ! e2e_text_on_screen "NOW PLAYING"; then
        e2e_swipe_player_up
        e2e_wait_text "NOW PLAYING" 10
    fi
}

# Every measurement goes to the artifact dir as well as the log: the
# numbers are the evidence, the screenshots the picture of them.
MEAS="$E2E_OUT/measurements.txt"
: > "$MEAS"
measure() { echo "measure: $*" | tee -a "$MEAS" >&2; }
center_of() { e2e_node_center "$1" 2>/dev/null || true; }
x_of() { cut -d" " -f1 <<< "$1"; }
y_of() { cut -d" " -f2 <<< "$1"; }

shot() { # NAME
    e2e_screenshot "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1"
}


# Fold-posture emulation is an emulator thing: a phone may carry a
# user-set wm size / density that must survive the run.
if ! e2e_on_real_device; then
    adb_e shell wm size reset >/dev/null 2>&1 || true
    adb_e shell wm density reset >/dev/null 2>&1 || true
fi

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
trap 'e2e_device_session_end; kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8123 tcp:8123
e2e_device_session_begin "$PKG"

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
# (The Undo snackbar is indefinite; it stays on the podcast page until
# dismissed and is left alone. It is not on the player or the sheet.)
note "queued Second and Third"

# --- pause: nothing in the sheet depends on the episode advancing ---------------
# While an episode plays, the position ticker changes the seek bar and the
# time labels twice a second, and a uiautomator dump on the Pixel 8a then
# takes ~11s or gives up with "could not get idle state"; paused it takes
# 2s. The first queue add already put the first queued episode on the
# player, so pause whatever is playing before the dump-heavy steps
# (nothing is paused twice: the button reads Play once paused).
pause_if_playing() {
    # The media session first: it needs no dump, and a dump is exactly what
    # a running ticker starves. Sent until the session stops playing: a
    # player still preparing its item has no active session to receive it
    # yet. The API 35 pool image ignores the dispatch for a Media3 session,
    # so a Pause button still on screen is tapped too.
    local i
    for i in 1 2 3 4 5 6; do
        case "$(e2e_session_state)" in
            PLAYING) adb_e shell cmd media_session dispatch pause >/dev/null 2>&1 || true ;;
            *) break ;;
        esac
        sleep 1
    done
    sleep 1
    if e2e_text_on_screen "Pause" 2>/dev/null; then
        e2e_tap_text "Pause"
        e2e_wait_gone "Pause" 10
    fi
    sleep 3
}
pause_if_playing

# --- play First now, then pause ------------------------------------------------
ROW_Y=$(y_of "$(center_of "E2E Queue First")")
PLAY_X=$(x_of "$(e2e_node_center_at_y "Play" "$ROW_Y")")
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
pause_if_playing

read -r W H <<< "$(e2e_disp_size)"
DPI="$(e2e_density)"
DECISION=$(( DPI * 48 / 160 ))   # the row's arbitration decision distance
SLOP=$(( DPI * 8 / 160 ))        # platform touch slop
measure "display ${W}x${H} @ ${DPI}dpi: decision ${DECISION}px, touch slop ${SLOP}px"

# --- open the queue sheet -----------------------------------------------------
e2e_swipe_player_up
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "UP NEXT" 10
e2e_wait_text "2 episodes" 10
shot 01-sheet-open

SECOND_Y=$(y_of "$(center_of "E2E Queue Second")")
THIRD_Y=$(y_of "$(center_of "E2E Queue Third")")
[ "$SECOND_Y" -lt "$THIRD_Y" ] || { echo "e2e: FAIL — unexpected initial row order" >&2; exit 1; }

# --- 1+2. diagonal-down drag on a row: sheet dismisses, queue intact --------
# dx:dy is 1:2.8, down-dominant (the arbitration locks horizontal only past
# 1.73:1 the other way), the shape of Connor's failing gesture.
SX=$(( W * 30 / 100 )); SY="$SECOND_Y"
read -r ROW0 <<< "$(center_of "E2E Queue Second")"
UPNEXT0="$(y_of "$(center_of "UP NEXT")")"
measure "rest: row Second at $(x_of "$ROW0"),$SECOND_Y; UP NEXT y=$UPNEXT0"

# (a) inside the window: 66% of the decision distance, still down.
WX=$(( DECISION * 22 / 100 )); WY=$(( DECISION * 62 / 100 ))
touch_down "$SX" "$SY"
touch_glide "$SX" "$SY" $(( SX + WX )) $(( SY + WY )) 3 0.2
# Held here well past the long-press timeout: this drag moved past slop
# before the timeout, so it must NOT turn into a reorder.
sleep 1.5
shot 02-diagonal-in-window
ROW1="$(center_of "E2E Queue Second")"
UPNEXT1="$(y_of "$(center_of "UP NEXT")")"
if [ -n "$ROW1" ] && [ -n "$UPNEXT1" ]; then
    RX=$(( $(x_of "$ROW1") - $(x_of "$ROW0") )); RY=$(( $(y_of "$ROW1") - SECOND_Y ))
    SY1=$(( UPNEXT1 - UPNEXT0 ))
    measure "in-window: row dx=$RX dy=$RY (drag ${WX},${WY}); sheet dy=$SY1"
    if [ "$RX" -lt $(( WX - 10 )) ] || [ "$RX" -gt $(( WX + 10 )) ]; then
        echo "e2e: FAIL — inside the window the row did not follow dx (moved $RX, drag $WX)" >&2; exit 1
    fi
    # The sheet gets dy less the slop it took to claim the drag (whether
    # the claim's overshoot is counted differs by detector), so accept a
    # slop-wide band either side; a dead zone would leave it near 0.
    if [ "$SY1" -lt $(( WY - 2 * SLOP - 12 )) ] || [ "$SY1" -gt $(( WY + 12 )) ]; then
        echo "e2e: FAIL — inside the window the sheet did not follow dy (moved $SY1, drag $WY)" >&2; exit 1
    fi
    if [ "$RY" -lt $(( WY - 2 * SLOP - 20 )) ]; then
        echo "e2e: FAIL — the row did not ride down with the sheet (moved $RY)" >&2; exit 1
    fi
else
    echo "e2e: FAIL — no dump while the finger is held inside the window" >&2; exit 1
fi

# (b) past the decision distance, still down-dominant: the lock is VERTICAL.
LX=$(( DECISION * 56 / 100 )); LY=$(( DECISION * 260 / 100 ))
touch_glide $(( SX + WX )) $(( SY + WY )) $(( SX + LX )) $(( SY + LY )) 4 0.12
sleep 1.5   # the row's spring-back settles while the finger stays down
shot 03-diagonal-after-lock
ROW2="$(center_of "E2E Queue Second")"
UPNEXT2="$(y_of "$(center_of "UP NEXT")")"
if [ -n "$ROW2" ] && [ -n "$UPNEXT2" ]; then
    RX2=$(( $(x_of "$ROW2") - $(x_of "$ROW0") ))
    SY2=$(( UPNEXT2 - UPNEXT0 ))
    measure "after lock: row dx=$RX2 (drag ${LX}); sheet dy=$SY2 (drag $LY)"
    if [ "$RX2" -lt -10 ] || [ "$RX2" -gt 10 ]; then
        echo "e2e: FAIL — after the vertical lock the row did not spring back (still at dx=$RX2)" >&2; exit 1
    fi
    if [ "$SY2" -lt $(( LY - 2 * SLOP - 24 )) ]; then
        echo "e2e: FAIL — after the lock the sheet stopped following (moved $SY2, drag $LY)" >&2; exit 1
    fi
else
    echo "e2e: FAIL — no dump while the finger is held after the lock" >&2; exit 1
fi

# (c) the committing tail and the release.
EX=$(( SX + LX + 20 )); EY=$(( SY + H * 46 / 100 ))
touch_glide $(( SX + LX )) $(( SY + LY )) "$EX" "$EY" 3 0.03
touch_up "$EX" "$EY"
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
SECOND_Y=$(y_of "$(center_of "E2E Queue Second")")
THIRD_Y=$(y_of "$(center_of "E2E Queue Third")")
[ "$SECOND_Y" -lt "$THIRD_Y" ] || { echo "e2e: FAIL — the diagonal drag reordered the queue" >&2; exit 1; }
shot 04-queue-intact
note "queue unchanged after the diagonal dismissal"

# --- 3. long-press drag still reorders ---------------------------------------
# The reorder needs the press held past the long-press timeout BEFORE any
# movement, then a drag of more than one row height: explicit motion events
# (deterministic hold), re-open the sheet and re-measure before every attempt.
third_above_second() {
    local ty sy
    ty=$(y_of "$(center_of "E2E Queue Third")"); sy=$(y_of "$(center_of "E2E Queue Second")")
    [ -n "$ty" ] && [ -n "$sy" ] && [ "$ty" -lt "$sy" ]
}
reorder() { # HOLD_S
    ensure_sheet_open
    local sy ty cx target
    sy=$(y_of "$(center_of "E2E Queue Second")")
    ty=$(y_of "$(center_of "E2E Queue Third")")
    cx=$(( W / 2 )); target=$(( sy - 40 ))
    touch_down "$cx" "$ty"
    sleep "$1"
    touch_glide "$cx" "$ty" "$cx" "$target" 6 0.15
    sleep 1
    shot 05-reorder-mid-drag
    touch_up "$cx" "$target"
    sleep 2
    third_above_second
}
REORDERED=0
reorder 1.0 && REORDERED=1
if [ "$REORDERED" != "1" ]; then
    note "reorder failed with a 1.0 s hold; retrying with 1.4 s"
    reorder 1.4 && REORDERED=1
fi
[ "$REORDERED" = "1" ] || { echo "e2e: FAIL — long-press drag did not reorder the queue" >&2; exit 1; }
ensure_sheet_open
shot 06-reordered
note "long-press drag reordered Third above Second"

# --- 4. clean horizontal swipe removes the episode ----------------------------
ensure_sheet_open
THIRD_Y=$(y_of "$(center_of "E2E Queue Third")")
adb_e shell input swipe $((W * 83 / 100)) "$THIRD_Y" $((W * 14 / 100)) "$THIRD_Y" 300
sleep 1
e2e_wait_text "1 episode" 10
if e2e_text_on_screen "E2E Queue Third"; then
    echo "e2e: FAIL — horizontal swipe did not remove the episode" >&2
    exit 1
fi
e2e_assert_text "E2E Queue Second"
shot 07-after-remove
note "horizontal swipe removed the episode"

# --- 5. straight-down swipe on the remaining row dismisses --------------------
SECOND_Y=$(y_of "$(center_of "E2E Queue Second")")
adb_e shell input swipe $((W / 2)) "$SECOND_Y" $((W / 2)) $((SECOND_Y + H * 46 / 100)) 300
sleep 1
e2e_assert_text "Collapse"
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — straight-down swipe on a row did not dismiss the sheet" >&2
    exit 1
fi
note "straight-down swipe on a row dismissed the sheet"

# --- 6. a slow horizontal drag is a swipe, not a reorder ---------------------
# The finger crosses touch slop early, then crawls: the long-press timeout
# passes with the row displaced inside the window. The stock long-press
# detector would lift the row for a reorder here and eat the swipe.
ensure_sheet_open
e2e_wait_text "1 episode" 10
SX=$(( W * 30 / 100 )); SY=$(y_of "$(center_of "E2E Queue Second")")
ROW0="$(center_of "E2E Queue Second")"
touch_down "$SX" "$SY"
touch_glide "$SX" "$SY" $(( SX + DECISION * 33 / 100 )) "$SY" 3 0.5
sleep 0.5
shot 08-slow-swipe-in-window
ROW1="$(center_of "E2E Queue Second")"
e2e_wait_text "1 episode" 5
if [ -n "$ROW1" ]; then
    RX=$(( $(x_of "$ROW1") - $(x_of "$ROW0") ))
    measure "slow swipe in-window: row dx=$RX (drag $(( DECISION * 33 / 100 )))"
    if [ "$RX" -lt $(( DECISION * 33 / 100 - 10 )) ] || [ "$RX" -gt $(( DECISION * 33 / 100 + 10 )) ]; then
        echo "e2e: FAIL — the slow drag did not keep the row following (dx=$RX)" >&2; exit 1
    fi
fi
# On, slowly, past the dismiss distance (a quarter of the row width).
EX=$(( SX + W * 55 / 100 ))
touch_glide $(( SX + DECISION * 33 / 100 )) "$SY" "$EX" "$SY" 6 0.15
touch_up "$EX" "$SY"
sleep 1
e2e_wait_text "Nothing queued up" 10
if e2e_text_on_screen "E2E Queue Second"; then
    echo "e2e: FAIL — the slow horizontal drag did not remove the episode" >&2
    exit 1
fi
shot 09-after-slow-swipe
note "slow horizontal drag removed the episode (no reorder hijack)"

echo "e2e: PASS — diagonal-down dismiss with queue intact, reorder, horizontal remove, straight-down dismiss, slow-swipe no hijack" >&2
