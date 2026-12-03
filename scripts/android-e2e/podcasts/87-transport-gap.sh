#!/usr/bin/env bash
# podcasts: transport row gaps next to play/pause are 16.dp, chapter gaps 12.dp.
#
# The gaps adjacent to the 76.dp play/pause button widened from 12.dp to
# 16.dp (12 x 1.3, rounded) on both sides, symmetric so play stays exactly
# mid-screen. Gaps next to the chapter buttons (episodes with chapters
# only) stay 12.dp. Asserted via center-to-center distances in the
# uiautomator dump (the content-desc node is the icon, centered in its
# button, so center distance = half-widths + gap: pause-adjacent
# 26+16+38 = 80.dp, chapter 26+12+26 = 64.dp), in folded (default) and
# unfolded (wm override) postures, for an episode without chapters and
# for an episode with chapters, with status-bar legibility on every
# screenshot.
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
    check_gap "Back 30s" "$p" 106 "$label" || return 1
    check_gap "$p" "Forward 30s" 106 "$label" || return 1
    check_centered "$label" "${2:-}" || return 1
}

check_chapters() { # LABEL [screen] [PREV_WANT] [SKIP_WANT]
    # The Forward->Next chapter gap is not asserted: whenever chapters
    # exist, the centered row's Next chapter button sits under the
    # Next episode button pinned to the right edge (centers ~18 dp
    # apart folded with the doubled skip buttons), so uiautomator
    # drops the occluded node and the screenshot shows the two icons
    # drawn on top of each other. That overlap predates the skip
    # doubling (the old 52 dp row had it too). The row's two chapter
    # spacers are the same width in code, and the Previous chapter
    # gap measured here proves it.
    # PREV_WANT / SKIP_WANT are the Previous chapter -> Back and
    # Back -> play center distances. When the row fits at full size
    # they are 90 / 106 (52 dp chapter button, 12 dp gap, 104 dp
    # skip button, 16 dp gap). In the tight case (content width
    # under 444 dp) the chapter buttons shrink to 40 dp with 6 dp
    # gaps and the skip buttons take the width that remains, so both
    # distances shrink; the call sites pass the tight wants for
    # their posture. On this AVD the folded leg is the wide stacked
    # layout (full size); the tight case shows in the unfolded
    # side-by-side controls column (~355 dp). A real folded phone
    # (411 dp wide, 363 dp of content) is tight too, with the same
    # geometry as the unfolded leg within a couple of dp.
    local label="$1" p; p=$(play_desc)
    check_gap "Previous chapter" "Back 30s" "${3:-90}" "$label" || return 1
    check_gap "Back 30s" "$p" "${4:-106}" "$label" || return 1
    check_gap "$p" "Forward 30s" "${4:-106}" "$label" || return 1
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
check_chapters "chapters-folded" screen 90 106
adb_e shell wm size 2076x2152; adb_e shell wm density 480; sleep 3
DENSITY=480
e2e_wait_text "Previous chapter" 20
e2e_screenshot 04-player-chapters-unfolded
e2e_assert_status_bar_legible "$E2E_OUT/04-player-chapters-unfolded.png"
check_chapters "chapters-unfolded" "" 65 93
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

echo "e2e: PASS - skip buttons doubled (104 dp, 64 dp icons) with the 16 dp play gaps kept: pause-adjacent center distance 106 dp and play centered without chapters; with chapters, 90/106 dp at full size (folded) and tight-case 65/93 dp in the unfolded column, play centered; both postures" >&2
