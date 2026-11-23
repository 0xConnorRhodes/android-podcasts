#!/usr/bin/env bash
# podcasts: player screen geometry must not drift across fold/unfold cycles.
#
# Regression for the Pixel 9 Pro Fold drift (user report, 2026-11-10): every
# fold/unfold cycle shifted the whole player screen one system-bar inset
# further down, until the Skip silence row was cut off at the screen edge and
# rendered inside the gesture area. The app used to handle configuration
# changes in place (android:configChanges), keeping the window alive across
# the real device's display switches; the fix removes that override so each
# fold relaunches the activity and rebuilds the window.
#
# This scenario folds and unfolds the player repeatedly and, from uiautomator
# dumps, asserts per fold state:
#   1. the player is up every leg (activity relaunch restores it),
#   2. the Collapse chevron sits at the SAME y on every leg of the same state
#      (no downward drift of the top anchor),
#   3. the Skip silence row stays fully above the navigation-bar gesture
#      area (bottom anchor not cut off, never inside the gesture zone).
# It screenshots both fold states as the visual artifact.
#
# Needs the real-device-profile fold AVD (two displays, posture support):
#   scripts/bin/android-e2e podcasts 55-fold-player-stability \
#       --avd forge-test-podcasts-fold
# Skips on non-foldable AVDs so a whole-app run stays green.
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

CYCLES=${E2E_FOLD_CYCLES:-4}
SLACK=4   # px tolerance for dp->px rounding across relayouts

# ------------------------------------------------------------------ helpers

nav_inset() { # gesture-area height in px ("" if unknown)
    adb_e shell dumpsys window 2>/dev/null \
        | grep -m1 -oE 'type=navigationBars frame=\[0,[0-9]+\]\[[0-9]+,[0-9]+\]' \
        | sed -E 's/.*\[0,([0-9]+)\]\[[0-9]+,([0-9]+)\]/\2-\1/' \
        | python3 -c 'import sys; s=sys.stdin.read().strip(); print(s and eval(s))' \
        | tr -d '\r'
}

wm_w()  { adb_e shell wm size | grep -oE '[0-9]+x[0-9]+' | head -1 | cut -dx -f1; }
wm_h()  { adb_e shell wm size | grep -oE '[0-9]+x[0-9]+' | head -1 | cut -dx -f2; }

# Screenshot the display the app is ON: folded, that is the cover display,
# and plain screencap would return display 0 (stale inner-screen buffer).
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
        continue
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

# Measure one leg. Asserts the player is up; records Collapse top + Skip
# silence bounds into $E2E_OUT/geometry.log; enforces the no-drift + gesture
# invariants per fold state. Call order: folded/unfolded legs interleave.
check_leg() { # LABEL [BASELINE_COLLAPSE_Y]
    local label="$1" state wm skip collapse collapse_y skip_y1 skip_y2 H nav
    state=$(adb_e shell cmd device_state print-state 2>/dev/null | tr -dc '0-9')
    wm=$(adb_e shell wm size | tr -dc '0-9x' | head -c 12)
    H=${wm#*x}
    collapse=$(e2e_node_bounds "Collapse") \
        || { echo "e2e: FAIL — player not up on $label (no Collapse chevron)" >&2; return 1; }
    skip=$(e2e_node_bounds "Skip silence") \
        || { echo "e2e: FAIL — Skip silence row not found on $label" >&2; return 1; }
    collapse_y=$(echo "$collapse" | cut -d' ' -f2)
    skip_y1=$(echo "$skip" | cut -d' ' -f2)
    skip_y2=$(echo "$skip" | cut -d' ' -f4)
    echo "$label state=$state wm=$wm collapse_y=$collapse_y skip=[$skip]" \
        | tee -a "$E2E_OUT/geometry.log"
    # 2. no drift: Collapse top identical to this state's baseline
    local base="${2:-}"
    if [ -n "$base" ] && [ "$base" != "$collapse_y" ]; then
        local d=$((collapse_y - base)); d=${d#-}
        if [ "$d" -gt "$SLACK" ]; then
            echo "e2e: FAIL — player drifted on $label: Collapse top $collapse_y vs baseline $base (Δ${d}px)" >&2
            return 1
        fi
    fi
    # 3. bottom anchor fully above the gesture area
    nav=$(nav_inset); nav="${nav:-0}"
    if [ "$skip_y2" -gt $((H - nav)) ]; then
        echo "e2e: FAIL — Skip silence bottom ($skip_y2) crosses the gesture area (nav inset $nav, screen $H) on $label" >&2
        return 1
    fi
    if [ "$skip_y2" -ge "$H" ]; then
        echo "e2e: FAIL — Skip silence row cut off at the screen edge on $label" >&2
        return 1
    fi
}

# ------------------------------------------------------------------ fixture
# One long episode, playing, so the player stays up across every cycle.
FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Fold Drift</title>
    <guid>fd-1</guid>
    <itunes:duration>600</itunes:duration>
    <enclosure url="http://127.0.0.1:8129/fd-1.wav" type="audio/wav" length="52920044"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/fd-1.wav" <<'EOF'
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
# uiautomator dumps are flaky while a text field holds focus (blinking
# cursor keeps the tree from idling) — let the IME settle before dumping.
sleep 1
e2e_wait_text "Subscribe" 10
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30

e2e_tap_text "E2E Show"
e2e_wait_text "E2E Fold Drift" 30
# Row play icon: same X column on every row, Y from the target row's title.
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Fold Drift" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30           # full player is up, episode playing
sleep 2

# ------------------------------------------------------------------ cycles
# Keyguard can engage on fold (emulator behavior); dismiss it before each
# measurement — the app relayouts behind it regardless.
dismiss_keyguard() {
    if adb_e shell dumpsys window 2>/dev/null | grep -q 'isKeyguardShowing=true'; then
        adb_e shell wm dismiss-keyguard >/dev/null 2>&1 || true
        adb_e shell input swipe 1038 1900 1038 600 300 >/dev/null 2>&1 || true
        sleep 1.5
    fi
}

: > "$E2E_OUT/geometry.log"

# Baselines (first leg of each state seeds the comparison).
adb_e emu fold; sleep 3
dismiss_keyguard
e2e_wait_text "Collapse" 30
FOLD_BASE=$(e2e_node_bounds "Collapse" | cut -d' ' -f2)
check_leg "fold-0" ""
e2e_screenshot_matching_display 01-player-folded

adb_e emu unfold; sleep 3
dismiss_keyguard
e2e_wait_text "Collapse" 30
UNFOLD_BASE=$(e2e_node_bounds "Collapse" | cut -d' ' -f2)
check_leg "unfold-0" ""
e2e_screenshot_matching_display 02-player-unfolded

for i in $(seq 1 "$CYCLES"); do
    adb_e emu fold; sleep 3
    dismiss_keyguard
    e2e_wait_text "Collapse" 30
    check_leg "fold-$i" "$FOLD_BASE"
    adb_e emu unfold; sleep 3
    dismiss_keyguard
    e2e_wait_text "Collapse" 30
    check_leg "unfold-$i" "$UNFOLD_BASE"
done

# Final screenshots of the LAST cycle's states (the drifted-past states in
# the bug are the late ones).
adb_e emu fold >/dev/null; sleep 3
dismiss_keyguard
e2e_wait_text "Collapse" 30
check_leg "fold-final" "$FOLD_BASE"
e2e_screenshot_matching_display 03-player-folded-final
adb_e emu unfold >/dev/null; sleep 3
dismiss_keyguard
e2e_wait_text "Collapse" 30
check_leg "unfold-final" "$UNFOLD_BASE"
e2e_screenshot_matching_display 04-player-unfolded-final

adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
adb_e logcat -d -b crash > "$E2E_OUT/crash.log" 2>&1 || true
note "$CYCLES fold/unfold cycles: no drift, controls above the gesture area; artifacts in $E2E_OUT"
