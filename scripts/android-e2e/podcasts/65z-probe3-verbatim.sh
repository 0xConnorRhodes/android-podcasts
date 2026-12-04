#!/usr/bin/env bash
# TEMPORARY probe v3 (not committed): step 3b verbatim at scenario cadence.
# From the step-3-open state: SHORT 80dp/600ms, LONG 165dp/600ms; if the
# player is still open, LONG at 2000ms; if still open, 240dp/600ms.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "probe: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast_1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Episode One</title>
    <guid>e2e-1</guid>
    <itunes:duration>3725</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/e2e-1.wav" type="audio/wav" length="264600"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/e2e-1.wav" <<'EOF'
import wave, math, struct, sys
w = wave.open(sys.argv[1], "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(8000)
period = [int(12000 * math.sin(2 * math.pi * i / 40)) for i in range(40)]
frames = struct.pack("<" + "h" * 40, *period) * ((8000 * 600) // 40)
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
e2e_wait_text "E2E Episode One" 30
e2e_tap_text "Play"
e2e_wait_text "Collapse" 30
sleep 2

SIZE=$(adb_e shell wm size | tr -dc '0-9x')
W=${SIZE%x*}; H=${SIZE#*x}
DENS=$(adb_e shell wm density | grep -oE '[0-9]+' | head -1)
PXDP=$(python3 -c "print($DENS / 160.0)")
dp_px() { python3 -c "print(int($1 * $PXDP))"; }
X=$((W / 2))
Y1=$((H * 35 / 100))
Y3=$((H * 92 / 100))
note "size=${W}x${H} density=$DENS pxdp=$PXDP X=$X Y1=$Y1"

pause_count() { e2e_dump | grep -o 'content-desc="Pause"' | wc -l; }
bar_docked() { [ "$(pause_count)" = "1" ] && ! e2e_text_on_screen "Collapse"; }
player_open() { e2e_text_on_screen "Collapse"; }

mini_center() {
    e2e_dump | E2E_T="E2E Episode One" python3 -c '
import os, re, sys
target = os.environ["E2E_T"].lower()
pool = []
for node in re.finditer(r"<node [^>]*>", sys.stdin.read()):
    tag = node.group(0)
    tm = re.search(r" text=\"([^\"]*)\"", tag)
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm or not tm or target not in tm.group(1).lower():
        continue
    pool.append((int(bm.group(1)), int(bm.group(2)), int(bm.group(3)), int(bm.group(4))))
if not pool:
    sys.exit("")
x1, y1, x2, y2 = max(pool, key=lambda b: b[3])
print((x1 + x2) // 2, (y1 + y2) // 2)
'
}

# step 2 + step 3 verbatim: dismiss, then slow drag up from the bar
adb_e shell input swipe $X $Y1 $X $Y3 250
sleep 2
bar_docked || { echo "probe: FAIL bar not docked" >&2; exit 1; }
read -r BX BY <<< "$(mini_center)"
note "bar center: $BX,$BY"
TRAVEL=$(dp_px 120)
adb_e shell input swipe $BX $BY $BX $((BY - TRAVEL)) 1200
sleep 2
player_open || { echo "probe: FAIL player not open after step 3 drag" >&2; exit 1; }
note "player open via step-3 drag"

# --- step 3b verbatim ---
SHORT=$(dp_px 80)
LONG=$(dp_px 165)
adb_e shell input swipe $X $Y1 $X $((Y1 + SHORT)) 600
sleep 2
player_open && note "3b SHORT 80dp/600ms: still open (sprang back) OK" || note "3b SHORT 80dp/600ms: PLAYER GONE (unexpected)"
adb_e shell input swipe $X $Y1 $X $((Y1 + LONG)) 600
sleep 2
if bar_docked; then
    note "3b LONG 165dp/600ms: COLLAPSED (scenario step passes)"
else
    note "3b LONG 165dp/600ms: STILL OPEN (scenario step FAILS) — reproduced"
    adb_e shell input swipe $X $Y1 $X $((Y1 + LONG)) 2000
    sleep 2
    if bar_docked; then
        note "3b LONG 165dp/2000ms: COLLAPSED"
    else
        note "3b LONG 165dp/2000ms: STILL OPEN"
        LONGER=$(dp_px 240)
        adb_e shell input swipe $X $Y1 $X $((Y1 + LONGER)) 600
        sleep 2
        bar_docked && note "3b 240dp/600ms: COLLAPSED" || note "3b 240dp/600ms: STILL OPEN"
    fi
fi
note "PROBE3 DONE"
