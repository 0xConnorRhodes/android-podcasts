#!/usr/bin/env bash
# podcasts: swiping UP on the mini player bar drag-expands the full player
# (the audiobook player's FingerFollow interaction, Podcasts edition, v84).
#
#   1. fixture: local RSS + 10-minute wav, subscribe, play -> full player
#   2. swipe down to dismiss -> mini player bar docked
#   3. SLOW drag up past the 40dp commit: the player must track the finger
#      (screenrecord + two mid-drag frames = drag-linked evidence) and
#      settle open. Then the collapse rule on this player: a short slow
#      drag down (~80dp) springs back at the 150dp default, a slow drag
#      past 150dp collapses to the bar.
#   4. a slow drag up just past the 24dp birth but under the 40dp commit
#      springs back into the bar (player closes itself seamlessly)
#   5. mid-drag REVERSAL in one touch (up 40dp, down 15dp, up 120dp):
#      the drag-linked fraction retraces, release past commit -> open
#   6. a fast swipe (90dp in 80ms ~ 1000dp/s) settles open — the fast path
#      end-to-end; the fling-ONLY commit (500dp/s under the 40dp commit)
#      is pinned by unit tests (flingSettlesOpenBelowTheCommitDistance),
#      since adb's injection cadence can't reliably hold a sub-commit
#      travel above 500dp/s
#   7. tap on the bar still expands; tap on the bar's Pause only toggles
#   8. Settings -> 50dp (most sensitive): reopen via swipe-up, the same
#      short ~80dp slow drag down that sprang back at 150dp now collapses
#
# Standalone run:
#   ANDROID_SERIAL=emulator-5554 E2E_OUT=/tmp/pod-mini-swipe \
#     bash scripts/android-e2e/podcasts/65-mini-player-swipe-up.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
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
# 10 minutes at 8kHz mono: playback must outlast the whole scenario (a 3s
# episode ENDS mid-run and the finished episode leaves the mini player).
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
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 30
e2e_tap_text "Play"
e2e_wait_text "Collapse" 30
sleep 2
e2e_screenshot 01-player-open

# Screen geometry, density-corrected (the commit/birth/fling rules are in
# dp): Y1 = drag start on the cover, Y3 = deep swipe for a sure dismiss.
SIZE=$(adb_e shell wm size | tr -dc '0-9x')
W=${SIZE%x*}; H=${SIZE#*x}
DENS=$(adb_e shell wm density | grep -oE '[0-9]+' | head -1)
PXDP=$(python3 -c "print($DENS / 160.0)")
dp_px() { python3 -c "print(int($1 * $PXDP))"; }
X=$((W / 2))
Y1=$((H * 35 / 100))
Y3=$((H * 92 / 100))

pause_count() { e2e_dump | grep -o 'content-desc="Pause"' | wc -l; }

# Bottom-most match tap — the mini bar's controls sit under identical
# texts/descs in the episode list (the row's Play button opens the player
# BY DESIGN, so a resume tap must hit the BAR's button, not the row's).
tap_last() {
    local C="" i
    for i in $(seq 1 8); do
        C=$(e2e_dump | E2E_T="$1" python3 -c '
import os, re, sys
target = os.environ["E2E_T"].lower()
pool = []
for node in re.finditer(r"<node [^>]*>", sys.stdin.read()):
    tag = node.group(0)
    tm = re.search(r" text=\"([^\"]*)\"", tag)
    dm = re.search(r" content-desc=\"([^\"]*)\"", tag)
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    if target in (tm and tm.group(1) or "").lower() or target in (dm and dm.group(1) or "").lower():
        pool.append((int(bm.group(2)), int((int(bm.group(1)) + int(bm.group(3))) // 2)))
if pool:
    y, x = max(pool)
    print(x, y)
' 2>/dev/null) && [ -n "$C" ] && { adb_e shell input tap $C; return 0; }
        sleep 2
    done
    echo "e2e: FAIL — node not found after retries: $1 (bottom-most)" >&2
    e2e_screenshot fail-not-found
    exit 1
}
bar_docked() { # mini bar is the only playback control, player unmounted
    [ "$(pause_count)" = "1" ] && ! e2e_text_on_screen "Collapse"
}

mini_center() { # prints "X Y" — center-x of screen, mid-height of the bar row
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

collapse_swipe() { # sure-dismiss swipe down on the open player (fast, deep)
    adb_e shell input swipe $X $Y1 $X $Y3 250
    sleep 2
}

# tap with retries — the uiautomator dump can transiently fail or go stale
# right after a tap (icon swap / recomposition); e2e_tap_text is one-shot.
tap_retry() {
    local C="" i
    for i in $(seq 1 8); do
        C=$(e2e_node_center "$1" 2>/dev/null) && [ -n "$C" ] && { adb_e shell input tap $C; return 0; }
        sleep 2
    done
    echo "e2e: FAIL — node not found after retries: $1" >&2
    e2e_screenshot "fail-not-found"
    exit 1
}

assert_bar_docked() {
    if ! bar_docked; then
        echo "e2e: FAIL — mini bar not docked / player not closed (Pause: $(pause_count), Collapse: $(e2e_text_on_screen 'Collapse' && echo yes || echo no))" >&2
        e2e_screenshot fail-bar-not-docked
        exit 1
    fi
}

assert_player_open() {
    if ! e2e_text_on_screen "Collapse"; then
        echo "e2e: FAIL — full player not open (Collapse absent)" >&2
        e2e_screenshot fail-player-not-open
        exit 1
    fi
}

# --- 2. dismiss to the mini player bar -------------------------------------------
collapse_swipe
assert_bar_docked
note "mini player bar docked (1 Pause control, player unmounted)"
e2e_screenshot 02-mini-docked
read -r BX BY <<< "$(mini_center)"
note "bar row center: $BX,$BY"

# --- 3. slow drag up past commit: drag-linked expand ------------------------------
# 120dp travel, 1200ms — far past the 40dp commit, way under the 500dp/s
# fling, so the settle must be the DISTANCE rule on a finger-tracked drag.
# The recording + two mid-drag frames show the player partially expanded
# OVER the live podcast screen while the finger is still down.
adb_e shell rm -f /data/local/tmp/e2e_swipeup.mp4 >/dev/null 2>&1
adb_e shell "screenrecord --time-limit 10 /data/local/tmp/e2e_swipeup.mp4" </dev/null >/dev/null 2>&1 &
sleep 1
TRAVEL=$(dp_px 120)
adb_e shell input swipe $BX $BY $BX $((BY - TRAVEL)) 1200 &
SWPID=$!
sleep 0.6
adb_e exec-out screencap -p > "$E2E_OUT/03-mid-drag-early.png" 2>/dev/null || true
sleep 0.4
adb_e exec-out screencap -p > "$E2E_OUT/04-mid-drag-late.png" 2>/dev/null || true
wait $SWPID
sleep 1
assert_player_open
note "slow drag up expanded the player (drag-linked, settle = distance rule)"
e2e_screenshot 05-expanded-after-slow-drag
adb_e shell "while pgrep -f 'screenrecord.*e2e_swipeu[f]' >/dev/null; do sleep 1; done" >/dev/null 2>&1
adb_e pull /data/local/tmp/e2e_swipeup.mp4 "$E2E_OUT/mini-player-swipe-up.mp4" >/dev/null 2>&1 || true
note "drag screenrecord saved: $E2E_OUT/mini-player-swipe-up.mp4"

# --- 3b. the swipe-up-opened player collapses by the configured rule --------------
# Short slow drag down (~80dp): springs back at the 150dp default. Then a
# long drag: collapses to the bar. The long drag is 240dp of travel, NOT a
# hair past the rule: the 150dp rule judges the drag the app RECEIVES
# (dragY), and injected drags on this rig deliver materially less than the
# finger travel — measured on the fold AVD, a single-jump drag delivers
# ~95% (only the touch slop is lost; the app accumulates faithfully), a
# stepped injected stream ~50%. At the old 165dp the step needed >=91%
# delivery to collapse, so it flipped on small perturbations (the mini
# bar's move from 76dp to 91dp row height among them). 240dp keeps the
# delivered drag comfortably past 150dp even on a lossy run; the drag
# keeps the same (X, Y1) anchor as the other player drags here.
SHORT=$(dp_px 80)
LONG=$(dp_px 240)
adb_e shell input swipe $X $Y1 $X $((Y1 + SHORT)) 600
sleep 2
assert_player_open
note "swipe-up-opened player: ~80dp slow drag down springs back at the 150dp default"
e2e_screenshot 06-short-drag-down-springs-back
adb_e shell input swipe $X $Y1 $X $((Y1 + LONG)) 600
sleep 2
assert_bar_docked
note "long slow drag down (240dp travel) collapses to the mini bar"

# --- 4. slow drag up just past birth, under commit: springs back ------------------
# 27dp travel (past the 24dp birth, under the 40dp commit), 400ms: the
# player births mid-drag then the settle slides it back down into the bar
# and closes it seamlessly.
BIRTH_PLUS=$(dp_px 27)
adb_e shell input swipe $BX $BY $BX $((BY - BIRTH_PLUS)) 400
sleep 2
assert_bar_docked
note "drag up past birth but under commit springs back into the bar (player closed itself)"
e2e_screenshot 07-expand-abort-springs-back

# --- 5. mid-drag reversal in one continuous touch ---------------------------------
# Up 40dp, down 15dp, up 120dp, release: the shared fraction retraces with
# the finger; the release position (past commit) settles open.
read -r BX BY <<< "$(mini_center)"
GESTURE=$(python3 - "$BX" "$BY" "$PXDP" <<'EOF'
import sys
x, y0, pxdp = sys.argv[1], int(sys.argv[2]), float(sys.argv[3])
legs = [40, -15, 120]
cmds = [f"input motionevent DOWN {x} {y0}"]
y = y0
for leg in legs:
    target = int(y - leg * pxdp)
    step = -12 if target < y else 12
    while (step < 0 and y > target) or (step > 0 and y < target):
        y = max(y + step, target) if step < 0 else min(y + step, target)
        cmds.append(f"input motionevent MOVE {x} {y} && sleep 0.05")
cmds.append("sleep 0.3")
cmds.append(f"input motionevent UP {x} {y}")
print(" && ".join(cmds))
EOF
)
adb_e shell "$GESTURE"
sleep 2
assert_player_open
note "mid-drag reversal (up-down-up, one touch) expanded the player by release position"
e2e_screenshot 08-after-reversal-expand
collapse_swipe
assert_bar_docked

# --- 6. fast swipe settles open --------------------------------------------------
# 90dp in 80ms ~ 1000dp/s: over the 40dp commit AND a fling — the fast
# path commits on-device either way (the fling-only commit below the
# commit distance is unit-test pinned; adb injection cadence can't
# reliably hold a sub-commit travel above 500dp/s).
FAST=$(dp_px 90)
adb_e shell input swipe $BX $BY $BX $((BY - FAST)) 80
sleep 2
assert_player_open
note "fast swipe settled open"
e2e_screenshot 09-fast-swipe-open
collapse_swipe
assert_bar_docked

# --- 7. tap still expands; play/pause tap only toggles -----------------------------
read -r TX TY < <(mini_center)
adb_e shell input tap $TX $TY
sleep 2
assert_player_open
note "tap on the bar still expands the player"
e2e_screenshot 10-tap-open
collapse_swipe
assert_bar_docked
e2e_tap_text "Pause"
sleep 2
if e2e_text_on_screen "Collapse"; then
    echo "e2e: FAIL — tapping the bar's Pause expanded the player" >&2
    e2e_screenshot fail-pause-expanded
    exit 1
fi
[ "$(pause_count)" = "0" ] || { echo "e2e: FAIL — bar Pause tap did not toggle (Pause: $(pause_count))" >&2; e2e_screenshot fail-pause-not-toggled; exit 1; }
# Paused: the row's ▶ and the bar's button both show Play (2 matches),
# the meaningful assertions are no Pause and no Collapse above.
[ "$(e2e_dump | grep -o 'content-desc="Play"' | wc -l)" -ge 1 ] || { echo "e2e: FAIL — expected the bar to flip to Play" >&2; e2e_screenshot fail-no-play; exit 1; }
note "bar Pause tap toggles in place; no expand"
e2e_screenshot 11-paused-in-bar
tap_last "Play"
sleep 2

# --- 8. configured distance: 50dp setting governs the same collapse ---------------
tap_retry "Back"
sleep 2
tap_retry "More options"           # Settings moved into the overflow menu
sleep 1
tap_retry "Settings"
sleep 2
e2e_wait_text "Swipe down to dismiss player" 15 || { echo "e2e: FAIL — dismiss-distance section not found in Settings" >&2; e2e_screenshot fail-no-section; exit 1; }
e2e_tap_text "50 dp — most sensitive"
sleep 1
e2e_screenshot 12-settings-50dp
tap_retry "Back"
sleep 2
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 15
# Reopen via the new swipe-up expand (also re-checks it after navigation),
# then the same short ~80dp slow drag down must now dismiss at 50dp.
read -r BX BY <<< "$(mini_center)"
adb_e shell input swipe $BX $BY $BX $((BY - TRAVEL)) 1200
sleep 2
assert_player_open
note "50dp set: swipe-up expand still opens the player"
adb_e shell input swipe $X $Y1 $X $((Y1 + SHORT)) 600
sleep 2
assert_bar_docked
note "50dp setting: the same ~80dp slow drag down now collapses to the mini bar"
e2e_screenshot 13-short-drag-collapses-at-50dp

note "PASS — mini player swipe-up drag-expands (evidence: mid-drag frames + screenrecord); birth/commit/fling settle rules hold; tap paths untouched; collapse follows the configured distance"
