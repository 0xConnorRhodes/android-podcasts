#!/usr/bin/env bash
# podcasts: mark-played confirm dialog (v204) — the player header's
# Mark-played button opens a confirmation pop-up; Yes marks the loaded
# episode played and advances to the queue head, No dismisses with no
# change. The v202/v203 tap-and-hold gesture (threshold, ring, haptics)
# is gone.
#
# Verifies, on a fresh emulator:
#   1. the button exists on the player header (desc "Mark played"); a tap
#      opens the dialog ("Do you want to mark this episode played?" with
#      Yes/No)
#   2. No: dialog closes, same episode still playing, queue untouched,
#      episode NOT finished in the episodes store
#   3. Yes: the episode is marked finished in the episodes store and
#      playback advanced to the next queued episode; queue sheet reads
#      empty afterwards (no keep-current)
#   4. Yes with an EMPTY queue: end-of-queue behavior — the episode stays
#      loaded, playback pauses, and it is still marked finished
#   5. unfolded posture (wm size override): the button and the dialog
#      render on the wide window, screenshots + status-bar legibility
#
# Fixture: two 90 s tone wavs on port 8127 (8123-8126 belong to other
# scenarios). 90 s so nothing auto-advances under the taps.
#
# Identity markers: player → "Collapse" chevron; mark button → "Mark
# played" desc; dialog → "Do you want to mark" + Yes/No buttons.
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

# finished flag of an episode state from the episodes prefs store. Prints
# true / false / absent. Prefs persist asynchronously (episodes-persist
# worker), so callers poll.
episode_finished() { # GUID
    adb_e shell "run-as $PKG cat shared_prefs/episodes.xml" \
    | E2E_GUID="$1" python3 -c '
import html, json, os, re, sys
guid = os.environ["E2E_GUID"]
data = sys.stdin.buffer.read().decode("utf-8", "replace")
m = re.search(r"name=\"states\"[^>]*>(.*?)</string>", data, re.S)
if not m:
    print("absent"); sys.exit(0)
raw = html.unescape(m.group(1))
try:
    states = json.loads(raw)
except Exception:
    print("absent"); sys.exit(0)
for s in states:
    if s.get("guid") == guid:
        print("true" if s.get("finished") else "false"); sys.exit(0)
print("absent")
'
}

assert_finished() { # GUID WANT(true/false) LABEL — poll past the persist lag
    local guid="$1" want="$2" label="$3" got i
    for i in 1 2 3 4 5 6 7 8 9 10; do
        got=$(episode_finished "$guid" | tr -d '\r')
        [ "$got" = "$want" ] && { note "$label: finished=$got"; return 0; }
        sleep 1
    done
    echo "e2e: FAIL — $label: finished never became $want (last=$got)" >&2
    return 1
}

# Row-scoped play-icon tap ($home_repo/apps/android/learnings/e2e-scenarios-track-ui-behavior.md):
# the Play icons share one column, so take X from the first Play node and
# Y from the target row's title.
play_row() { # TITLE
    local x y
    x=$(e2e_node_center "Play" | cut -d" " -f1)
    y=$(e2e_node_center "$1" | cut -d" " -f2)
    adb_e shell input tap "$x" "$y"
}

# Exact-text dialog button tap ("Yes" / "No"): e2e_node_center's substring
# match would hit any node containing "No", so match text EXACTLY.
tap_dialog_button() { # EXACT_TEXT
    local c
    c=$(e2e_dump | E2E_T="$1" python3 -c '
import os, re, sys
target = os.environ["E2E_T"]
for node in re.finditer(r"<node [^>]*>", sys.stdin.read()):
    tag = node.group(0)
    tm = re.search(r" text=\"([^\"]*)\"", tag)
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if tm and tm.group(1) == target and bm:
        x1, y1, x2, y2 = map(int, bm.groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
else:
    sys.exit("dialog button not found: " + target)')
    [ -n "$c" ] || { echo "e2e: FAIL — dialog button not found: $1" >&2; exit 1; }
    adb_e shell input tap $c
}

open_mark_dialog() { # tap the header button, wait for the dialog
    e2e_tap_text "Mark played"
    e2e_wait_text "Do you want to mark" 10
}

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>Hold Show</title>
  <item>
    <title>Hold Target</title>
    <guid>ht-1</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8127/ht-1.wav" type="audio/wav" length="7938044"/>
  </item>
  <item>
    <title>Hold Next</title>
    <guid>hn-2</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8127/hn-2.wav" type="audio/wav" length="7938044"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/ht-1.wav" "$FIXTURE_DIR/hn-2.wav" <<'EOF'
import wave, math, struct, sys
for path, hz in (sys.argv[1], 520), (sys.argv[2], 660):
    w = wave.open(path, "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * 90):
        frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * hz * i / 44100)))
    w.writeframes(bytes(frames)); w.close()
EOF

python3 -m http.server 8127 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8127 tcp:8127

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
e2e_subscribe_feed_url "http://127.0.0.1:8127/feed.xml"
e2e_wait_text "Hold Show" 30
e2e_tap_text "Hold Show"
e2e_wait_text "Hold Target" 30
e2e_wait_text "Hold Next" 15

# --- 0. queue Hold Next via its row menu (Play last) --------------------------
# Yes must have a queue head to advance to; play Hold Target directly
# afterwards. Queue sheet checks later assert the advance CONSUMED the entry.
# Rows are two-line: the row's More options sits on the META line below its
# own title, so pick the first options button whose Y is at or below the
# Hold Next title's Y — the Play icon shares the title line's Y band and a
# title-line tap there starts playback instead of opening the menu.
read -r QX QY <<< "$(e2e_dump | E2E_T="Hold Next" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_T"]
ty = None
opts = []
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r" text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    t = (tm.group(1) if tm else "") + (dm.group(1) if dm else "")
    if target in t and tm and ty is None:
        ty = y1
    if "More options" in t:
        opts.append(((y1 + y2) // 2, (x1 + x2) // 2))
if ty is None:
    sys.exit("title not found")
below = [cy for cy, cx in opts if cy >= ty]
if not below:
    sys.exit("no More options below the title")
for cy, cx in opts:
    if cy == min(below):
        print(cx, cy)
        break
')" || { echo "e2e: FAIL — could not locate Hold Next row menu" >&2; exit 1; }
adb_e shell input tap "$QX" "$QY"
e2e_wait_text "Play last" 10
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10

# --- 1. play Hold Target; the Mark-played button is on the header -------------
play_row "Hold Target"
e2e_wait_text "Collapse" 30
e2e_wait_text "Mark played" 15
shot 01-player-with-button
note "player up with the Mark-played button in the header"

# baseline: the queue holds exactly Hold Next (it is what Yes advances to)
e2e_swipe_player_up
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "1 episode" 10
sheet_dismiss() {
    HDR=$(e2e_node_center "NOW PLAYING" | cut -d" " -f2)
    adb_e shell input swipe 200 "$HDR" 200 $((HDR + 1300)) 300
    sleep 1
    if e2e_text_on_screen "NOW PLAYING"; then
        echo "e2e: FAIL — queue sheet did not dismiss" >&2
        exit 1
    fi
}
sheet_dismiss
note "baseline: queue holds 1 episode (Hold Next)"

# --- 2. tap opens the dialog; No closes it with no change ---------------------
open_mark_dialog
shot 02-confirm-dialog
tap_dialog_button "No"
sleep 1
if e2e_text_on_screen "Do you want to mark"; then
    echo "e2e: FAIL — dialog did not close on No" >&2
    exit 1
fi
e2e_assert_text "Hold Target"          # still the loaded episode
e2e_assert_text "Pause"                # still playing (nothing fired)
if e2e_text_on_screen "Play"; then
    echo "e2e: FAIL — No toggled playback (Pause gone)" >&2
    exit 1
fi
assert_finished "ht-1" "false" "after No"
shot 03-after-no
note "No: dialog closed, no mark, no advance, still playing"

# --- 3. Yes: mark played + advance to the queue head --------------------------
open_mark_dialog
tap_dialog_button "Yes"
sleep 1                                # advance settles
e2e_wait_text "Hold Next" 15           # queue head took over
e2e_assert_text "Pause"                # next episode playing
assert_finished "ht-1" "true" "after Yes (old episode)"
assert_finished "hn-2" "false" "after Yes (new episode)"
shot 04-advanced-to-next
note "Yes: Hold Target marked played, playback advanced to Hold Next"

# --- 4. queue sheet: empty (the played episode did NOT queue back) ------------
e2e_swipe_player_up
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "0 episodes" 10
e2e_wait_text "Nothing queued" 10
shot 05-empty-queue-after-advance
note "queue sheet empty after the advance (no keep-current)"
sheet_dismiss
e2e_assert_text "Collapse"

# --- 5. Yes with an empty queue: end-of-queue behavior ------------------------
open_mark_dialog
tap_dialog_button "Yes"
sleep 1
e2e_assert_text "Hold Next"            # no next: episode stays loaded
e2e_assert_text "Play"                 # paused by the end-of-queue path
if e2e_text_on_screen "Pause"; then
    echo "e2e: FAIL — empty-queue Yes did not pause playback" >&2
    exit 1
fi
assert_finished "hn-2" "true" "end of queue"
shot 06-end-of-queue-paused
note "empty-queue Yes: paused on the finished episode, mark stuck"

# --- 6. unfolded posture: button and dialog on the wide window ----------------
# The player is OPEN when the size override lands, so the recreated activity
# restores it — no re-navigation needed.
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
e2e_wait_text "Collapse" 15         # player restored on the recreated activity
e2e_wait_text "Mark played" 15
open_mark_dialog
shot 07-unfolded-dialog
tap_dialog_button "No"
adb_e shell wm size reset
adb_e shell wm density reset
note "unfolded posture renders the button and the dialog"

echo "e2e: PASS — tap opens the confirm dialog, No changes nothing, Yes marks played and advances to the queue head, empty-queue Yes pauses on the finished episode, both postures screenshotted" >&2
