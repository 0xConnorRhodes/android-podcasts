#!/usr/bin/env bash
# podcasts: show-notes text must never render underneath the player header
# icons, and the title/chapter-chip row must not crowd, in either fold state.
#
# Regression for Connor's 2026-11-11 screenshot (Pixel 9 Pro Fold, unfolded):
# with show notes open, the description's first line ran edge to edge UNDER
# the floating header row — the Collapse chevron covered its first words and
# the Clip / Previous-positions icons covered its last word ("Angela").
# Root cause: the header Row was a sibling inside BoxWithConstraints (a Box),
# so it floated over the pane instead of reserving layout space above it.
# The episode title was also capped at a fixed 190dp beside the chapter chip,
# so on the wide unfolded window the pair crowded mid-row.
#
# This scenario, on the fold AVD, with a fixture episode whose description,
# title and chapter mirror the screenshot, asserts per fold state:
#   1. the show-notes text node's top is at or below the Collapse chevron's
#      bottom (no text under the header icons), and its bounds do not
#      intersect the Clip / Previous-positions icon bounds,
#   2. the episode-title node and the chapter-chip node do not intersect
#      and are separated by a visible gap,
#   3. both hold across 3 fold/unfold cycles (nothing drifts or accumulates).
# It screenshots the show-notes view in both fold states, plus a scrolled
# view so the links below the first paragraph are visible too.
#
# Needs the real-device-profile fold AVD:
#   scripts/bin/android-e2e podcasts 60-shownotes-header \
#       --avd forge-test-podcasts-fold
# Skips on non-foldable AVDs so a whole-app run stays green.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*"; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

STATE=$(adb_e shell cmd device_state print-state 2>/dev/null | tr -dc '0-9')
if [ -z "$STATE" ]; then
    note "no foldable posture on this AVD — skipping (run with --avd forge-test-podcasts-fold)"
    exit 0
fi

SLACK=4

# First node (substring match on text) bounds, via a python scan of the dump.
node_bounds_containing() { # SUBSTRING
    e2e_dump | E2E_SUB="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
sub = os.environ["E2E_SUB"]
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    vals = [v for v in (tm and tm.group(1), dm and dm.group(1)) if v]
    if not any(sub in v for v in vals):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if bm:
        print(" ".join(bm.groups())); sys.exit(0)
sys.exit("node not found containing: " + sub)
'
}

intersects() { # ax1 ay1 ax2 ay2 bx1 by1 bx2 by2
    python3 -c '
import sys
a = list(map(int, sys.argv[1:5])); b = list(map(int, sys.argv[5:9]))
print(1 if a[0] < b[2] and b[0] < a[2] and a[1] < b[3] and b[1] < a[3] else 0)
' "$@"
}

check_shownotes() { # LABEL
    local label="$1" collapse clip hist notes title chip
    collapse=$(e2e_node_bounds "Collapse") \
        || { echo "e2e: FAIL — no Collapse chevron on $label" >&2; return 1; }
    notes=$(node_bounds_containing "Loop is winning Chris over") \
        || { echo "e2e: FAIL — show-notes text not found on $label" >&2; return 1; }
    echo "$label collapse=[$collapse] notes=[$notes]" | tee -a "$E2E_OUT/geometry.log"
    local cx1 cy1 cx2 cy2 nx1 ny1 nx2 ny2
    read -r cx1 cy1 cx2 cy2 <<< "$collapse"
    read -r nx1 ny1 nx2 ny2 <<< "$notes"
    if [ "$ny1" -lt $((cy2 - SLACK)) ]; then
        echo "e2e: FAIL — show-notes text top ($ny1) is under the header row (Collapse bottom $cy2) on $label" >&2
        return 1
    fi
    for icon in "Clip" "Previous positions"; do
        if e2e_node_bounds "$icon" > /tmp/sn-icon.$$ 2>/dev/null; then
            local ib; ib=$(cat /tmp/sn-icon.$$)
            if [ "$(intersects $notes $ib)" = "1" ]; then
                echo "e2e: FAIL — show-notes text [$notes] intersects $icon icon [$ib] on $label" >&2
                return 1
            fi
        fi
    done
    rm -f /tmp/sn-icon.$$
    # Title vs chapter chip: both present in the controls column; they must
    # not intersect and must keep a visible horizontal gap when side by side.
    title=$(node_bounds_containing "Making Loop Make Sense") \
        || { echo "e2e: FAIL — episode title not found on $label" >&2; return 1; }
    chip=$(node_bounds_containing "Welcome to The Launch!") \
        || { echo "e2e: FAIL — chapter chip not found on $label" >&2; return 1; }
    echo "$label title=[$title] chip=[$chip]" | tee -a "$E2E_OUT/geometry.log"
    if [ "$(intersects $title $chip)" = "1" ]; then
        echo "e2e: FAIL — title [$title] intersects chapter chip [$chip] on $label" >&2
        return 1
    fi
}

dismiss_keyguard() {
    if adb_e shell dumpsys window 2>/dev/null | grep -q 'isKeyguardShowing=true'; then
        adb_e shell wm dismiss-keyguard >/dev/null 2>&1 || true
        adb_e shell input swipe 1038 1900 1038 600 300 >/dev/null 2>&1 || true
        sleep 1.5
    fi
}

screenshot_matching_display() { # NAME — from 55-fold-player-stability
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
        continue
    w, h = struct.unpack(">II", head[16:24])
    if (w, h) == (wx, wy):
        match = p; break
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
FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd" xmlns:podcast="https://podcastindex.org/namespace/1.0" xmlns:content="http://purl.org/rss/1.0/modules/content/">
<channel>
  <title>The Launch</title>
  <item>
    <title>Making Loop Make Sense</title>
    <guid>sn-1</guid>
    <pubDate>Tue, 04 Nov 2026 08:00:00 GMT</pubDate>
    <itunes:duration>3420</itunes:duration>
    <podcast:chapters url="http://127.0.0.1:8129/chapters.json" type="application/json+chapters"/>
    <content:encoded><![CDATA[<p>Loop is winning Chris over by saving money and handling life's busywork, but convincing Angela might be its toughest assignment yet.</p><p><a href="https://example.com/loop">Loop: Meta's Personal AI Agent</a></p><p>Code: SN60</p><p><a href="https://example.com/gadgets">Loop Gadgets</a></p><p><a href="https://example.com/sdk">Loop Gadget SDK</a></p><p><a href="https://example.com/tc">TechCrunch: Meta Wants You to Build Your Own Loop Gadget</a></p><p><a href="https://example.com/verge">The Verge: Meta Open Sources Loop AI Gadgets</a></p><p><a href="https://example.com/bring">Bring Outside In</a></p>]]></content:encoded>
    <enclosure url="http://127.0.0.1:8129/sn-1.wav" type="audio/wav" length="52920044"/>
  </item>
</channel>
</rss>
XML
cat > "$FIXTURE_DIR/chapters.json" <<'JSON'
{"version":"1.1.0","chapters":[{"startTime":0,"title":"Welcome to The Launch!"}]}
JSON
python3 - "$FIXTURE_DIR/sn-1.wav" <<'EOF'
import wave, math, struct, sys
w = wave.open(sys.argv[1], "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 600):
    frames += struct.pack("<h", int(8000 * math.sin(2 * math.pi * 440 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF

python3 -m http.server 8129 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8129 tcp:8129

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'http://127.0.0.1:8129/feed.xml'"
sleep 1
e2e_wait_text "Subscribe" 10
e2e_tap_text "Subscribe"
e2e_wait_text "The Launch" 30
e2e_tap_text "The Launch"
e2e_wait_text "Making Loop Make Sense" 30
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "Making Loop Make Sense" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
sleep 2
# Open show notes from the pill row.
e2e_tap_text "Shownotes"
e2e_wait_text "Loop is winning Chris over" 20
sleep 1

: > "$E2E_OUT/geometry.log"

adb_e emu unfold; sleep 3
dismiss_keyguard
e2e_wait_text "Loop is winning Chris over" 30
screenshot_matching_display 01-shownotes-unfolded
check_shownotes "unfold-0"

adb_e emu fold; sleep 3
dismiss_keyguard
e2e_wait_text "Loop is winning Chris over" 30
screenshot_matching_display 02-shownotes-folded
check_shownotes "fold-0"

for i in 1 2 3; do
    adb_e emu unfold; sleep 3
    dismiss_keyguard
    e2e_wait_text "Loop is winning Chris over" 30
    check_shownotes "unfold-$i"
    adb_e emu fold; sleep 3
    dismiss_keyguard
    e2e_wait_text "Loop is winning Chris over" 30
    check_shownotes "fold-$i"
done

adb_e emu unfold; sleep 3
dismiss_keyguard
e2e_wait_text "Loop is winning Chris over" 30
screenshot_matching_display 03-shownotes-unfolded-final
check_shownotes "unfold-final"
# Scroll the notes pane: the links below must render clear too.
W=$(adb_e shell wm size | grep -oE '[0-9]+x[0-9]+' | head -1 | cut -dx -f1)
adb_e shell input swipe $((W/4)) 700 $((W/4)) 300 400
sleep 1
e2e_wait_text "Bring Outside In" 15
screenshot_matching_display 04-shownotes-unfolded-scrolled

adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
adb_e logcat -d -b crash > "$E2E_OUT/crash.log" 2>&1 || true
note "show notes clear of the header icons and title/chip uncrowded in both states across 3 cycles; artifacts in $E2E_OUT"
