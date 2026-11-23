#!/usr/bin/env bash
# podcasts: pressing Play on a new episode keeps the loaded episode queued
# (v90 keep-current).
#
# Verifies, on a fresh emulator:
#   1. baseline: with an episode playing, the queue sheet reads empty
#      (the loaded episode is NOT in the queue — it left when it started)
#   2. playing a NEW episode while one is loaded queues the loaded episode
#      right after the one just pressed ("1 episode", KC Current present)
#   3. keep-current also lands correctly on a NON-empty queue: pressed
#      episode leaves, outgoing current sits at the head, previously queued
#      rows stay behind it — each title exactly once (no duplicates)
#   4. the queued previous episode RESUMES at its saved position: Next
#      episode past the pressed one lands back on the first episode well
#      past 0:00 (its position was kept, not reset)
#   5. replaying the loaded episode (Play on the same episode) changes no
#      queue state (no self-duplicate)
#
# The strict already-queued-current MOVES-to-head matrix (mid-list move,
# no duplicate) is covered at unit level in QueueStoreTest.
#
# Fixture: three 90 s tone wavs on port 8126 (8123-8125 belong to other
# scenarios). Feed order puts KC Third on top. All 90 s so nothing
# auto-advances under the taps; the flow consumes the queue manually via
# the player's Next-episode button.
#
# Identity markers ($home_repo/apps/android/learnings/e2e-assert-stable-page-markers-not-draining-
# headers.md): player → "Collapse" chevron; queue sheet → "NOW PLAYING".
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
trap 'adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true' EXIT

shot() { # NAME — screenshot + status-bar legibility in one step
    e2e_screenshot "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1"
}

# First m:ss clock text on the player screen is the current position
# (same parse as 70-skip-and-speed.sh).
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

assert_position_at_least() { # SECONDS LABEL
    local want="$1" label="$2" p=""
    for _ in 1 2 3 4 5 6; do
        p=$(player_pos_sec || true)
        if [ -n "$p" ] && [ "$p" -ge "$want" ]; then
            note "$label: position ${p}s >= ${want}s"
            return 0
        fi
        sleep 1
    done
    echo "e2e: FAIL - $label: position never reached ${want}s (last=${p:-none})" >&2
    return 1
}

# Row-scoped play-icon tap: the Play icons share one column, so take the
# X from the first Play node and the Y from the target row's title
# ($home_repo/apps/android/learnings/e2e-scenarios-track-ui-behavior.md).
play_row() { # TITLE
    local x y
    x=$(e2e_node_center "Play" | cut -d" " -f1)
    y=$(e2e_node_center "$1" | cut -d" " -f2)
    adb_e shell input tap "$x" "$y"
}

sheet_open() { # swipe up on the player strip below the controls
    e2e_swipe_player_up
    e2e_wait_text "NOW PLAYING" 10
}

sheet_dismiss_to_player() { # swipe down on the sheet header chrome
    local hdr
    hdr=$(e2e_node_center "NOW PLAYING" | cut -d" " -f2)
    adb_e shell input swipe 200 "$hdr" 200 $((hdr + 1300)) 300
    sleep 1
    if e2e_text_on_screen "NOW PLAYING"; then
        echo "e2e: FAIL — queue sheet did not dismiss" >&2
        exit 1
    fi
    e2e_assert_text "Collapse"
}

player_collapse_to_list() { # swipe down on the player cover
    e2e_swipe_player_down
    sleep 1
    if e2e_text_on_screen "Collapse"; then
        echo "e2e: FAIL — player did not collapse to the list" >&2
        exit 1
    fi
}

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>KC Show</title>
  <item>
    <title>KC Third</title>
    <guid>kc-3</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/kc-3.wav" type="audio/wav" length="7938044"/>
  </item>
  <item>
    <title>KC New</title>
    <guid>kc-2</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/kc-2.wav" type="audio/wav" length="7938044"/>
  </item>
  <item>
    <title>KC Current</title>
    <guid>kc-1</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/kc-1.wav" type="audio/wav" length="7938044"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/kc-1.wav" "$FIXTURE_DIR/kc-2.wav" "$FIXTURE_DIR/kc-3.wav" <<'EOF'
import wave, math, struct, sys
for path, hz in (sys.argv[1], 520), (sys.argv[2], 660), (sys.argv[3], 800):
    w = wave.open(path, "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * 90):
        frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * hz * i / 44100)))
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
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
e2e_subscribe_feed_url "http://127.0.0.1:8126/feed.xml"
e2e_wait_text "KC Show" 30
e2e_tap_text "KC Show"
e2e_wait_text "KC Current" 30
e2e_wait_text "KC New" 15
e2e_wait_text "KC Third" 15

# --- 1. KC Current plays ~8 s; the queue is empty (baseline) -----------------
play_row "KC Current"
e2e_wait_text "Collapse" 30           # full player is up, KC Current playing
sleep 8                               # ~8-10 s in: past a 5 s position tick
shot 01-current-playing
sheet_open
e2e_wait_text "0 episodes" 10
e2e_wait_text "Nothing queued" 10
shot 02-baseline-empty-queue
note "baseline: loaded episode is not in the queue"

# --- 2. Play KC NEW: KC Current must land in the queue right after it --------
sheet_dismiss_to_player
player_collapse_to_list
play_row "KC New"
e2e_wait_text "Collapse" 30           # KC New now playing, player up
sleep 2
sheet_open
e2e_wait_text "1 episode" 10          # exactly one queued row — no duplicate
e2e_assert_text "KC Current"          # the outgoing episode, at the head
shot 03-keep-current-queued
note "playing a new episode queued the loaded one right after it"

# --- 3. keep-current on a NON-empty queue ------------------------------------
# Queue KC Third behind it, then press play ON QUEUED KC Third: it leaves
# the queue, KC New (current) inserts at the head above the already-queued
# KC Current — and no title may appear twice.
sheet_dismiss_to_player
player_collapse_to_list
e2e_tap_text "More options"           # top row = KC Third (feed order)
e2e_wait_text "Play last" 10
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10
play_row "KC Third"
e2e_wait_text "Collapse" 30
sleep 2
sheet_open
e2e_wait_text "2 episodes" 10         # [KC New, KC Current]
# After the press the NOW PLAYING card shows KC Third; the queue rows are
# KC New + KC Current — each title exactly once, no duplicates anywhere.
for t in "KC Third" "KC New" "KC Current"; do
    n=$(e2e_dump | grep -o "text=\"$t\"" | wc -l)
    [ "$n" -eq 1 ] || {
        echo "e2e: FAIL — \"$t\" appears $n times on the sheet (want 1)" >&2
        exit 1
    }
done
NEW_Y=$(e2e_node_center "KC New" | cut -d" " -f2)
CUR_Y=$(e2e_node_center "KC Current" | cut -d" " -f2)
if [ "$NEW_Y" -ge "$CUR_Y" ]; then
    echo "e2e: FAIL — outgoing current not at the head (KC New y=$NEW_Y, KC Current y=$CUR_Y)" >&2
    exit 1
fi
shot 04-keep-no-duplicates
note "keep-current on a non-empty queue: pressed leaves, current at head, no duplicates"

# --- 4. Next, Next: KC Current resumes at its SAVED position -----------------
sheet_dismiss_to_player
e2e_tap_text "Next episode"
e2e_wait_text "KC New" 15             # queue head played
e2e_tap_text "Next episode"
e2e_wait_text "KC Current" 15         # back on the first episode
assert_position_at_least 7 "KC Current resumed where it left off"
shot 05-position-kept
note "queued previous episode resumed past its saved position"

# --- 5. replaying the loaded episode queues nothing --------------------------
adb_e shell input keyevent 4          # player -> list
sleep 1
play_row "KC Current"                 # pressed == loaded: no-op for the queue
e2e_wait_text "Collapse" 15
sleep 2
sheet_open
e2e_wait_text "0 episodes" 10
e2e_wait_text "Nothing queued" 10
shot 06-replay-no-self-queue
note "replaying the loaded episode did not queue it"

# --- 6. unfolded posture: keep-current UI still sane -------------------------
sheet_dismiss_to_player
player_collapse_to_list
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
e2e_wait_text "KC Current" 15         # activity recreated, list is back
shot 07-unfolded-list
e2e_tap_text "Up Next queue"
e2e_wait_text "NOW PLAYING" 15
e2e_wait_text "Nothing queued" 15
shot 08-unfolded-sheet
adb_e shell wm size reset
adb_e shell wm density reset
note "unfolded posture renders fine"

echo "e2e: PASS — play keeps the loaded episode queued right after the pressed one, keep-current holds on a non-empty queue without duplicates, resume position kept, replay is a queue no-op, both postures screenshotted" >&2
