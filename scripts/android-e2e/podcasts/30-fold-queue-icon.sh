#!/usr/bin/env bash
# podcasts: queue button fully visible on the FOLDED outer display.
#
# The player's queue button floats 10dp past the cover art's bottom-right
# corner. On the folded Pixel 9 Pro Fold cover display (1080x2424@390 =
# 443dp wide) the stacked layout's art square is width-constrained and
# fills the cover pane exactly, so the float fell past the pane's
# clipToBounds and the icon was sliced off at the right edge (user report;
# unfolded the square is height-constrained and the button stayed inside).
#
# Needs the real-device-profile fold AVD (two displays, posture support):
#   scripts/bin/android-e2e podcasts 30-fold-queue-icon \
#       --avd forge-test-podcasts-fold
# On the standard phone AVD (no foldable posture) this scenario skips, so
# a whole-app run stays green.
#
# Determines PASS/FAIL from the queue icon's layout rect (uiautomator dump
# owns "is X on screen"): the icon's right edge must stay inside the art
# pane, i.e. left of the window's right edge minus the stacked Column's
# 24dp horizontal padding, where CoverPane's clip would slice it.
# Screenshots both fold states as the visual artifact — while folded the
# app renders on the cover display, so capture with an explicit -d display
# (plain screencap grabs display 0, which is stale/black when folded).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
# Clean start: a prior failed run may leave overrides stuck (they silently
# flip the next run's form factor).
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

# Skip on non-foldable AVDs (no posture support there).
STATE=$(adb_e shell cmd device_state print-state 2>/dev/null | tr -dc '0-9')
if [ -z "$STATE" ]; then
    note "no foldable posture on this AVD — skipping (run with --avd forge-test-podcasts-fold)"
    exit 0
fi

# ------------------------------------------------------------------ helpers

# Bounds of the queue BUTTON vs the pane clip. The desc "Up Next queue"
# sits on the inner 24dp Icon; the 52dp clickable is its ancestor, and THAT
# box is what crosses the pane clip (climb to the nearest clickable node).
# The stacked Column pads the window horizontally by 24dp; CoverPane clips
# at that edge. 3px slack for dp→px rounding.
check_queue_icon_fits() { # LABEL
    local label="$1" size den W pane_right btn x1 y1 x2 y2
    size=$(adb_e shell wm size | tr -dc '0-9x' | head -c 12)
    W=${size%x*}
    den=$(adb_e shell wm density | tr -dc '0-9' | head -c 4)
    pane_right=$(python3 - "$W" "$den" <<'PY'
import sys
print(round(int(sys.argv[1]) - 24 * int(sys.argv[2]) / 160))
PY
)
    btn=$(e2e_dump | python3 -c '
import re, sys
import xml.etree.ElementTree as ET
root = ET.fromstring(sys.stdin.read())
parent = {c: p for p in root.iter() for c in p}
target = next(n for n in root.iter() if n.get("content-desc") == "Up Next queue")
while target in parent and target.get("clickable") != "true":
    target = parent[target]
m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", target.get("bounds", ""))
if not m:
    sys.exit("queue button node has no bounds")
print(" ".join(m.groups()))
') || { echo "e2e: could not extract queue button bounds on ${label}" >&2; return 1; }
    read -r x1 y1 x2 y2 <<< "$btn"
    echo "queue-icon $label: wm=${size}@${den} button=[${x1},${y1} ${x2},${y2}] pane_right=${pane_right}" \
        | tee -a "$E2E_OUT/queue-icon-geometry.txt"
    if [ "$x2" -gt $((pane_right + 3)) ]; then
        echo "e2e: FAIL — queue button right edge (${x2}) crosses the pane clip (${pane_right}) on ${label}" >&2
        return 1
    fi
    if [ "$x2" -gt "$W" ]; then
        echo "e2e: FAIL — queue button right edge (${x2}) off screen (${W}) on ${label}" >&2
        return 1
    fi
    note "queue button fully inside the pane on ${label} (right edge ${x2} <= ${pane_right})"
}

# Screenshot the display the app is ON: folded, that is the cover display,
# and plain screencap would return display 0 (stale inner-screen buffer).
# Captures every display, pulls them, keeps the shot matching wm size.
e2e_screenshot_matching_display() { # NAME
    local name="$1" want d f
    want=$(adb_e shell wm size | tr -dc '0-9x' | head -c 12)
    adb_e shell "rm -f /data/local/tmp/e2e_cap*.png" >/dev/null 2>&1 || true
    for d in $(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null \
        | grep -oE 'Display [0-9]+' | grep -oE '[0-9]+'); do
        adb_e shell screencap -d "$d" -p "/data/local/tmp/e2e_cap-$d.png" >/dev/null 2>&1 || true
    done
    for f in $(adb_e shell "ls /data/local/tmp/e2e_cap*.png 2>/dev/null" | tr -d '\r'); do
        adb_e pull "$f" "$E2E_OUT/$(basename "$f")" >/dev/null 2>&1 || true
    done
    python3 - "$E2E_OUT" "$want" "$name" <<'PY'
import os, struct, sys
out, want, name = sys.argv[1], sys.argv[2], sys.argv[3]
wx, wy = map(int, want.split("x"))
match = None
for fn in sorted(os.listdir(out)):
    if not (fn.startswith("e2e_cap-") and fn.endswith(".png")):
        continue
    p = os.path.join(out, fn)
    with open(p, "rb") as f:
        head = f.read(24)
    if not head.startswith(b"\x89PNG"):
        continue  # "[Warning]"-prefixed stream — not a clean PNG
    w, h = struct.unpack(">II", head[16:24])
    if (w, h) == (wx, wy):
        match = p
        break
if not match:
    sys.exit(f"no display screenshot matches {want}")
os.replace(match, os.path.join(out, name + ".png"))
for fn in os.listdir(out):
    if fn.startswith("e2e_cap-"):
        os.remove(os.path.join(out, fn))
PY
    adb_e shell "rm -f /data/local/tmp/e2e_cap*.png" >/dev/null 2>&1 || true
    [ -f "$E2E_OUT/$name.png" ]
}

# ------------------------------------------------------------------ fixture
# One long episode to play (badge stays up: the queue only drains when the
# playing episode ends) and one to queue behind it (badge count = 1).
FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Fold Queued</title>
    <guid>fq-2</guid>
    <itunes:duration>20</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/fq-2.wav" type="audio/wav" length="1764044"/>
  </item>
  <item>
    <title>E2E Fold Playing</title>
    <guid>fq-1</guid>
    <itunes:duration>120</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/fq-1.wav" type="audio/wav" length="10584444"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/fq-1.wav" "$FIXTURE_DIR/fq-2.wav" <<'EOF'
import wave, math, struct, sys
for path, hz, secs in (sys.argv[1], 440, 120), (sys.argv[2], 660, 20):
    w = wave.open(path, "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * secs):
        frames += struct.pack("<h", int(8000 * math.sin(2 * math.pi * hz * i / 44100)))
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
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30

e2e_tap_text "E2E Show"
e2e_wait_text "E2E Fold Queued" 30
e2e_wait_text "E2E Fold Playing" 15
e2e_screenshot 01-episodes

# --- queue the top episode, play the bottom one (badge count = 1) -----------
e2e_tap_text "More options"
e2e_wait_text "Play last" 10
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10

# Row play icon: same X column on every row, Y from the target row's title.
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Fold Playing" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30           # full player is up, episode playing
sleep 2

# --- FOLDED: the reported bug state ----------------------------------------
adb_e emu fold
sleep 3
e2e_wait_text "Collapse" 30           # activity relaid out on the cover display
STATE=$(adb_e shell cmd device_state print-state 2>/dev/null | tr -dc '0-9')
note "folded: device_state=${STATE:-?} $(adb_e shell wm size | tr -d '\r')"
[ "$STATE" = "0" ] || { echo "e2e: FAIL — device did not fold (state=${STATE:-none})" >&2; exit 1; }
e2e_screenshot_matching_display 02-player-folded
e2e_dump > "$E2E_OUT/dump-folded.xml"
check_queue_icon_fits folded

# --- UNFOLDED: regression check on the near-square inner display ------------
adb_e emu unfold
sleep 3
e2e_wait_text "Collapse" 30
note "unfolded: $(adb_e shell wm size | tr -d '\r')"
e2e_screenshot_matching_display 03-player-unfolded
e2e_dump > "$E2E_OUT/dump-unfolded.xml"
check_queue_icon_fits unfolded

adb_e logcat -d -b crash > "$E2E_OUT/crash.log" 2>&1 || true
note "both fold states verified; artifacts in $E2E_OUT"
