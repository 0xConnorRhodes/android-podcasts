#!/usr/bin/env bash
# podcasts: the currently playing episode is highlighted in its podcast's
# episode list (mockup option B, approved 2026-11-22): accent-blue title
# plus a "NOW PLAYING" label above the date line. No fill, no border.
#
# Verifies, on a fresh emulator:
#   1. baseline: nothing loaded -> no "NOW PLAYING" label anywhere in the list
#   2. play NP Bravo, collapse back to the list: exactly one "NOW PLAYING"
#      label, sitting between NP Bravo's title and the next row's title
#   3. pause from the mini player: the loaded (paused) episode keeps the
#      highlight — current means loaded, not audibly playing
#   4. play NP Alpha instead: the label MOVES to NP Alpha's row (still
#      exactly one)
#   5. unfolded posture (wm size override, cycled twice): label still on
#      the right row, screenshots + status-bar legibility in both postures
#
# Title COLOR is not dump-assertable (uiautomator carries no colors); the
# screenshots are the color evidence and are read in the layout pass.
#
# Fixture: three 90 s tone wavs on port 8130 (8123-8129 belong to other
# scenarios). Feed order is document order: NP Alpha, NP Bravo, NP Charlie.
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

# Row-scoped play-icon tap ($home_repo/apps/android/learnings/e2e-scenarios-track-ui-behavior.md):
# the Play icons share one column, so take X from the first Play node and
# Y from the target row's title.
play_row() { # TITLE
    local x y
    x=$(e2e_node_center "Play" | cut -d" " -f1)
    y=$(e2e_node_center "$1" | cut -d" " -f2)
    adb_e shell input tap "$x" "$y"
}

label_count() {
    # grep exits 1 on zero matches; with pipefail that would kill the
    # scenario at the baseline (zero-label) check, so swallow it.
    { e2e_dump | grep -o 'text="NOW PLAYING"' || true; } | wc -l
}

assert_label_count() { # WANT LABEL
    local want="$1" label="$2" got i
    for i in 1 2 3 4 5 6 7 8; do
        got=$(label_count | tr -d ' ')
        [ "$got" = "$want" ] && { note "$label: NOW PLAYING count=$got"; return 0; }
        sleep 1
    done
    echo "e2e: FAIL — $label: NOW PLAYING count never became $want (last=$got)" >&2
    return 1
}

# The label must sit below TITLE's list-row title and above NEXT's title.
# Title nodes are picked in the top 85% of the screen so the mini player's
# duplicate title (bottom bar) never wins.
assert_label_for() { # TITLE NEXT LABEL
    e2e_dump | E2E_TITLE="$1" E2E_NEXT="$2" E2E_LABEL="$3" python3 -c '
import os, re, sys
xml = sys.stdin.read()
title, nxt, label = os.environ["E2E_TITLE"], os.environ["E2E_NEXT"], os.environ["E2E_LABEL"]
disp = re.search(r"bounds=\"\[0,0\]\[(\d+),(\d+)\]\"", xml)
max_y = int(disp.group(2)) * 0.85 if disp else 10**9
def centers(text):
    out = []
    for node in re.finditer(r"<node [^>]*>", xml):
        tag = node.group(0)
        tm = re.search(r"text=\"([^\"]*)\"", tag)
        if not tm or tm.group(1) != text:
            continue
        bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
        if bm:
            x1, y1, x2, y2 = map(int, bm.groups())
            out.append(((y1 + y2) // 2, y1))
    return sorted(out)
labels = centers("NOW PLAYING")
titles = [c for c in centers(title) if c[0] < max_y]
nexts = [c for c in centers(nxt) if c[0] < max_y]
if len(labels) != 1:
    sys.exit(f"FAIL {label}: {len(labels)} NOW PLAYING nodes (want 1)")
if not titles or not nexts:
    sys.exit(f"FAIL {label}: row titles not found ({title}={titles}, {nxt}={nexts})")
ly, ty, ny = labels[0][0], titles[0][0], nexts[0][0]
if not (ty < ly < ny):
    sys.exit(f"FAIL {label}: label y={ly} not between {title} y={ty} and {nxt} y={ny}")
print(f"ok {label}: label y={ly} between {title} y={ty} and {nxt} y={ny}")
'
}

player_collapse_to_list() { # back: player -> podcast list
    adb_e shell input keyevent 4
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
  <title>NP Show</title>
  <item>
    <title>NP Alpha</title>
    <guid>np-1</guid>
    <pubDate>Mon, 20 Oct 2026 12:00:00 GMT</pubDate>
    <itunes:duration>90</itunes:duration>
    <enclosure url="http://127.0.0.1:8130/np-1.wav" type="audio/wav" length="7938044"/>
  </item>
  <item>
    <title>NP Bravo</title>
    <guid>np-2</guid>
    <pubDate>Mon, 13 Oct 2026 12:00:00 GMT</pubDate>
    <itunes:duration>90</itunes:duration>
    <enclosure url="http://127.0.0.1:8130/np-2.wav" type="audio/wav" length="7938044"/>
  </item>
  <item>
    <title>NP Charlie</title>
    <guid>np-3</guid>
    <pubDate>Mon, 06 Oct 2026 12:00:00 GMT</pubDate>
    <itunes:duration>90</itunes:duration>
    <enclosure url="http://127.0.0.1:8130/np-3.wav" type="audio/wav" length="7938044"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/np-1.wav" "$FIXTURE_DIR/np-2.wav" "$FIXTURE_DIR/np-3.wav" <<'EOF'
import wave, math, struct, sys
for path, hz in (sys.argv[1], 520), (sys.argv[2], 660), (sys.argv[3], 800):
    w = wave.open(path, "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * 90):
        frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * hz * i / 44100)))
    w.writeframes(bytes(frames)); w.close()
EOF

python3 -m http.server 8130 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8130 tcp:8130

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
e2e_subscribe_feed_url "http://127.0.0.1:8130/feed.xml"
e2e_wait_text "NP Show" 30
e2e_tap_text "NP Show"
e2e_wait_text "NP Charlie" 30
e2e_wait_text "NP Alpha" 15
e2e_wait_text "NP Bravo" 15

# --- 1. baseline: nothing loaded, no label -----------------------------------
assert_label_count 0 "baseline"
shot 01-baseline-no-highlight
note "baseline: no highlight when nothing is loaded"

# --- 2. play NP Bravo: its row gets the label --------------------------------
play_row "NP Bravo"
e2e_wait_text "Collapse" 30           # full player is up, NP Bravo playing
player_collapse_to_list
assert_label_count 1 "NP Bravo playing"
assert_label_for "NP Bravo" "NP Charlie" "NP Bravo playing"
shot 02-bravo-highlighted
note "playing episode's row carries the NOW PLAYING label"

# --- 3. pause from the mini player: loaded episode keeps the highlight -------
e2e_tap_desc "Pause"
sleep 1
assert_label_count 1 "paused current"
assert_label_for "NP Bravo" "NP Charlie" "paused current"
shot 03-paused-still-highlighted
note "paused loaded episode keeps the highlight"

# --- 4. play NP Alpha: the label moves ---------------------------------------
play_row "NP Alpha"
e2e_wait_text "Collapse" 30
player_collapse_to_list
assert_label_count 1 "NP Alpha playing"
assert_label_for "NP Alpha" "NP Bravo" "NP Alpha playing"
shot 04-alpha-highlighted
note "highlight moved to the newly playing episode"

# --- 5. unfolded, cycled twice: label stays on NP Alpha -----------------------
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
e2e_wait_text "NP Alpha" 15
assert_label_count 1 "unfolded"
assert_label_for "NP Alpha" "NP Bravo" "unfolded"
shot 05-unfolded-highlighted
adb_e shell wm size reset
adb_e shell wm density reset
sleep 2
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
assert_label_count 1 "unfolded after cycle"
adb_e shell wm size reset
adb_e shell wm density reset
sleep 2
e2e_wait_text "NP Alpha" 15
assert_label_count 1 "folded after cycles"
assert_label_for "NP Alpha" "NP Bravo" "folded after cycles"
shot 06-folded-after-cycles
note "both postures, after fold/unfold cycles: highlight intact"

echo "e2e: PASS — now-playing highlight: none at baseline, label on the playing row, kept when paused, moves with playback, both postures screenshotted" >&2
