#!/usr/bin/env bash
# podcasts: transport row - skip buttons 72.8 dp, tight gaps, no overlap.
#
# The two 30-second skip buttons are 72.8 dp (the doubled 104 dp less
# 30 percent, icons in proportion), the gaps beside the 76 dp
# play/pause button are 8 dp and the chapter gaps 6 dp. The centered
# row is sized against the width left after reserving the pinned
# next-episode button on both sides (the left reserve keeps play
# exactly mid-screen), so the row can never slide under that button.
# Where the full row does not fit the reserved width (this AVD's
# 346 dp content, the unfolded side-by-side controls column) the row
# tightens: chapter buttons 40 dp, play/pause 68 dp, the pinned
# button 44 dp, and the skip buttons take the width that remains.
# Asserted via center-to-center distances in the uiautomator dump
# (center distance = half-widths + gap) plus bounds-intersection
# checks that no two transport controls overlap, in folded (default)
# and unfolded (wm override) postures, for an episode without
# chapters and for an episode with chapters, with status-bar
# legibility on every screenshot.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

DENSITY=$(adb_e shell wm density | grep -oE '[0-9]+' | head -1)
[ -n "$DENSITY" ] || DENSITY=420

# uiautomator dumps can come back empty under load (lib.sh e2e_dump
# retries internally but still returns empty on failure): retry a
# missing node a few times before failing.
center_retry() { # DESC
    local i c
    for i in 1 2 3 4 5; do
        c=$(e2e_node_center "$1" 2>/dev/null) && { echo "$c"; return 0; }
        sleep 1
    done
    return 1
}

bounds_retry() { # DESC
    local i b
    for i in 1 2 3 4 5; do
        b=$(e2e_node_bounds "$1" 2>/dev/null) && [ -n "$b" ] && { echo "$b"; return 0; }
        sleep 1
    done
    return 1
}

# check_no_overlap A_DESC B_DESC LABEL: the two controls' dump bounds
# must not intersect. A 2 px tolerance covers dp->px rounding where
# the row's edge exactly meets the pinned button's edge. A node
# missing from the dump fails: before the no-overlap fix the Next
# chapter node vanished whenever chapters existed, because the
# pinned next-episode button occluded it.
check_no_overlap() {
    local a="$1" b="$2" label="$3" ab bb ax1 ay1 ax2 ay2 bx1 by1 bx2 by2 ox oy
    ab=$(bounds_retry "$a") || { echo "e2e: FAIL - $label: no node for '$a'" >&2; return 1; }
    bb=$(bounds_retry "$b") || { echo "e2e: FAIL - $label: no node for '$b'" >&2; return 1; }
    read -r ax1 ay1 ax2 ay2 <<< "$ab"
    read -r bx1 by1 bx2 by2 <<< "$bb"
    ox=$(( (ax2 < bx2 ? ax2 : bx2) - (ax1 > bx1 ? ax1 : bx1) ))
    oy=$(( (ay2 < by2 ? ay2 : by2) - (ay1 > by1 ? ay1 : by1) ))
    echo "$label: overlap '$a' vs '$b': x=$ox px, y=$oy px (bounds $ab | $bb)"
    if [ "$ox" -gt 2 ] && [ "$oy" -gt 2 ]; then
        echo "e2e: FAIL - $label: '$a' overlaps '$b' by ${ox}x${oy} px" >&2; return 1
    fi
}

# check_dist A_DESC B_DESC EXPECTED_CENTER_DIST_DP LABEL
check_gap() {
    local a="$1" b="$2" want="$3" label="$4" ac bc ax bx
    ac=$(center_retry "$a") || { echo "e2e: FAIL - $label: no node $a" >&2; return 1; }
    bc=$(center_retry "$b") || { e2e_dump > "$E2E_OUT/dump-fail-$label.xml" 2>/dev/null || true; echo "e2e: FAIL - $label: no node $b (dump saved)" >&2; return 1; }
    ax=$(echo "$ac" | cut -d" " -f1); bx=$(echo "$bc" | cut -d" " -f1)
    python3 - "$ax" "$bx" "$DENSITY" "$want" "$label" "$a" "$b" <<'PY'
import sys
ax, bx, density, want = int(sys.argv[1]), int(sys.argv[2]), int(sys.argv[3]), float(sys.argv[4])
label, a, b = sys.argv[5], sys.argv[6], sys.argv[7]
dist_dp = (bx - ax) * 160.0 / density
print(f"{label}: center distance {a} -> {b} = {dist_dp:.1f} dp (want {want})")
if abs(dist_dp - want) > 2.0:
    sys.exit(f"e2e: FAIL - {label}: center distance {dist_dp:.1f} dp, want {want}")
PY
}

play_desc() { if e2e_text_on_screen "Pause"; then echo "Pause"; else echo "Play"; fi; }

check_centered() { # LABEL [screen]
    # Symmetry: play center must equal the midpoint of the Back/Forward
    # centers (equal gaps and equal skip buttons). In the stacked
    # portrait layout it must also sit at the screen midpoint; unfolded
    # is side-by-side, so play centers in the controls column instead.
    local label="$1" mode="${2:-}" pc bc fc cx bx fx w
    pc=$(center_retry "$(play_desc)") || { echo "e2e: FAIL - $label: no play/pause node" >&2; return 1; }
    bc=$(center_retry "Back 30s") || return 1
    fc=$(center_retry "Forward 30s") || return 1
    cx=$(echo "$pc" | cut -d" " -f1); bx=$(echo "$bc" | cut -d" " -f1); fx=$(echo "$fc" | cut -d" " -f1)
    echo "$label: play center x=$cx, back/forward midpoint=$(( (bx + fx) / 2 ))"
    if [ $(( cx > (bx+fx)/2 ? cx - (bx+fx)/2 : (bx+fx)/2 - cx )) -gt 6 ]; then
        echo "e2e: FAIL - $label: play not symmetric between skip buttons" >&2; return 1
    fi
    if [ "$mode" = "screen" ]; then
        # tail: with a wm override in force, wm size prints Physical
        # first and Override last; the override is the live width.
        w=$(adb_e shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1 | cut -dx -f1)
        echo "$label: screen width=$w"
        if [ $(( cx > w/2 ? cx - w/2 : w/2 - cx )) -gt 6 ]; then
            echo "e2e: FAIL - $label: play not at screen center (center $cx vs $((w/2)))" >&2; return 1
        fi
    fi
}

check_no_chapters() { # LABEL [screen]
    local label="$1" p; p=$(play_desc)
    check_gap "Back 30s" "$p" 82 "$label" || return 1
    check_gap "$p" "Forward 30s" 82 "$label" || return 1
    check_no_overlap "Forward 30s" "Next episode" "$label" || return 1
    check_centered "$label" "${2:-}" || return 1
}

check_chapters() { # LABEL [screen] [PREV_WANT] [SKIP_WANT]
    # PREV_WANT / SKIP_WANT are the Previous chapter -> Back and
    # Back -> play center distances for the call site's posture.
    # Full size they are 68 / 82 (52 dp chapter button, 6 dp gap,
    # 72.8 dp skip button, 8 dp gap, 76 dp play button). On this
    # AVD both postures are the tight case: chapter buttons 40 dp,
    # play/pause 68 dp, the pinned button 44 dp, and the skip
    # buttons take the reserved width that remains (41 dp folded,
    # 46 dp in the unfolded column), giving 46 / 62 folded and
    # 49 / 65 unfolded. The Forward -> Next chapter spacing is
    # asserted as non-overlap rather than a distance: the row's
    # right edge now stops at the pinned next-episode button's
    # left edge, so the Next chapter node is present in the dump
    # (before this fix it sat under the pinned button, uiautomator
    # dropped the occluded node, and the screenshot showed the two
    # icons drawn on top of each other) and its bounds must not
    # intersect the pinned button's.
    local label="$1" p; p=$(play_desc)
    check_gap "Previous chapter" "Back 30s" "${3:-68}" "$label" || return 1
    check_gap "Back 30s" "$p" "${4:-82}" "$label" || return 1
    check_gap "$p" "Forward 30s" "${4:-82}" "$label" || return 1
    check_no_overlap "Forward 30s" "Next episode" "$label" || return 1
    check_no_overlap "Next chapter" "Next episode" "$label" || return 1
    check_centered "$label" "${2:-}" || return 1
}

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/plain.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>Plain Show</title>
  <item>
    <title>E2E Plain Episode</title>
    <guid>pl-1</guid>
    <itunes:duration>600</itunes:duration>
    <enclosure url="http://127.0.0.1:8131/pl-1.wav" type="audio/wav" length="52920000"/>
  </item>
</channel>
</rss>
XML
cat > "$FIXTURE_DIR/chap.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd" xmlns:podcast="https://podcastindex.org/namespace/1.0">
<channel>
  <title>Chapter Show</title>
  <item>
    <title>E2E Chapter Episode</title>
    <guid>ch-1</guid>
    <itunes:duration>600</itunes:duration>
    <podcast:chapters url="http://127.0.0.1:8131/chapters.json" type="application/json+chapters"/>
    <enclosure url="http://127.0.0.1:8131/ch-1.wav" type="audio/wav" length="52920000"/>
  </item>
</channel>
</rss>
XML
cat > "$FIXTURE_DIR/chapters.json" <<'JSON'
{"version":"1.1.0","chapters":[{"startTime":0,"title":"Start"},{"startTime":300,"title":"Middle"}]}
JSON
python3 - "$FIXTURE_DIR" <<'EOF'
import wave, math, struct, sys, os
for name in ("pl-1.wav", "ch-1.wav"):
    w = wave.open(os.path.join(sys.argv[1], name), "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * 600):
        frames += struct.pack("<h", int(8000 * math.sin(2 * math.pi * 440 * i / 44100)))
    w.writeframes(bytes(frames)); w.close()
EOF
python3 -m http.server 8131 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8131 tcp:8131

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
# Under concurrent e2e load a cold launch can surface an ANR dialog
# ("Podcasts isn't responding"); Wait dismisses it and the app proceeds.
for i in 1 2 3; do
    if e2e_dump 2>/dev/null | grep -q "isn't responding"; then
        note "ANR dialog up after launch - tapping Wait"
        e2e_tap_text "Wait" || true
        sleep 2
    fi
    e2e_text_on_screen "No subscriptions yet" && break
    sleep 2
done
e2e_wait_text "No subscriptions yet" 30
for feed in plain chap; do
    e2e_tap_text "More options"
    e2e_wait_text "Add podcast" 10
    e2e_tap_text "Add podcast"
    e2e_wait_text "Paste an RSS feed URL" 15
    # 'input text' races the field's focus on a cold emulator (80's
    # discipline): verify the typed URL landed, clear and retype if not.
    typed=0
    for i in 1 2 3 4 5; do
        adb_e shell "input text 'http://127.0.0.1:8131/'"
        sleep 1
        adb_e shell "input text '$feed.xml'"
        sleep 1
        if e2e_dump | grep -q "8131/$feed.xml"; then typed=1; break; fi
        adb_e shell input keyevent 123
        for k in $(seq 1 40); do adb_e shell input keyevent 67; done
    done
    [ "$typed" = 1 ] || { echo "e2e: FAIL - could not type feed URL for $feed" >&2; exit 1; }
    e2e_tap_text "Subscribe"
    if [ "$feed" = plain ]; then e2e_wait_text "Plain Show" 30; else e2e_wait_text "Chapter Show" 30; fi
    e2e_tap_text "Back"
    e2e_wait_text "More options" 15
done

open_episode() { # SHOW EPISODE
    e2e_tap_text "$1"
    e2e_wait_text "$2" 30
    local px ry
    px=$(e2e_node_center "Play" | cut -d" " -f1)
    ry=$(e2e_node_center "$2" | cut -d" " -f2)
    adb_e shell input tap "$px" "$ry"
    e2e_wait_text "Collapse" 30
    sleep 2
}

# --- no chapters, folded then unfolded -------------------------------------
open_episode "Plain Show" "E2E Plain Episode"
e2e_screenshot 01-player-plain-folded
e2e_assert_status_bar_legible "$E2E_OUT/01-player-plain-folded.png"
check_no_chapters "plain-folded" screen
adb_e shell wm size 2076x2152; adb_e shell wm density 480; sleep 3
DENSITY=480
e2e_wait_text "Forward 30s" 20
e2e_screenshot 02-player-plain-unfolded
e2e_assert_status_bar_legible "$E2E_OUT/02-player-plain-unfolded.png"
check_no_chapters "plain-unfolded"
adb_e shell wm size reset; adb_e shell wm density reset; sleep 3
DENSITY=$(adb_e shell wm density | grep -oE '[0-9]+' | head -1)
e2e_wait_text "Forward 30s" 20
adb_e shell input keyevent 4; sleep 1
e2e_tap_text "Back"; e2e_wait_text "Chapter Show" 20

# --- chapters, folded then unfolded ----------------------------------------
open_episode "Chapter Show" "E2E Chapter Episode"
e2e_wait_text "Previous chapter" 20
e2e_screenshot 03-player-chapters-folded
e2e_assert_status_bar_legible "$E2E_OUT/03-player-chapters-folded.png"
check_chapters "chapters-folded" screen 46 62
adb_e shell wm size 2076x2152; adb_e shell wm density 480; sleep 3
DENSITY=480
e2e_wait_text "Previous chapter" 20
e2e_screenshot 04-player-chapters-unfolded
e2e_assert_status_bar_legible "$E2E_OUT/04-player-chapters-unfolded.png"
check_chapters "chapters-unfolded" "" 49 65
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

echo "e2e: PASS - skip buttons 72.8 dp (104 dp less 30 percent) with 8 dp play gaps and 6 dp chapter gaps: pause-adjacent center distance 82 dp and play centered without chapters; with chapters, tight-case 46/62 dp folded and 49/65 dp in the unfolded column, play centered, and no transport control overlapping the pinned next-episode button; both postures" >&2
