#!/usr/bin/env bash
# podcasts: two-finger tap on the full player's cover-art band toggles
# play/pause, on the artwork itself and beside it.
#
# Verifies, in the folded (default) posture and again in the unfolded
# posture (wm override, the 05-volume/70 pattern):
#   1. player starts playing (main button reads Pause)
#   2. two-finger tap ON the artwork: Pause -> Play (paused)
#   3. two-finger tap ON the artwork again: Play -> Pause (resumed)
#   4. two-finger tap BESIDE the artwork (both fingers left of the image's
#      left edge, vertically inside the art's band): Pause -> Play
#   5. two-finger tap beside again: Play -> Pause
#
# Playback state is read from the main transport button only: the node
# whose content-desc is Play/Pause AND whose bounds are >= 100px wide
# (the 44dp icon inside the 76dp button; episode-row Play icons are smaller).
#
# Two-finger input is injected with the movie_player MT.java injector
# (app_process multi-pointer injection; the emulator's touch devices
# cannot deliver two pointers to one display). Fixture: a real 120 s tone
# wav over loopback (port 8131), so playback never ends mid-scenario.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
MT_SH="CLASSPATH=/data/local/tmp/mtinject.dex app_process /system/bin MT"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
trap 'adb_e shell wm size reset >/dev/null 2>&1; adb_e shell wm density reset >/dev/null 2>&1; kill ${HTTPD_PID:-} 2>/dev/null' EXIT

build_mt() {
    : "${ANDROID_HOME:?ANDROID_HOME not set}"
    local w jar d8
    w=$(mktemp -d)
    jar="$ANDROID_HOME/platforms/android-35/android.jar"
    d8=$(ls "$ANDROID_HOME"/build-tools/*/d8 | sort -V | tail -1)
    javac --release 11 -cp "$jar" -d "$w" "$(dirname "${BASH_SOURCE[0]}")/../movie_player/MT.java" || return 1
    "$d8" --lib "$jar" --release "$w"/MT.class --output "$w" || return 1
    adb_e push "$w/classes.dex" /data/local/tmp/mtinject.dex >/dev/null || return 1
}
build_mt || { echo "e2e: FAIL - mt injector build failed" >&2; exit 1; }

# Main transport button state: "Pause" while playing, "Play" while paused.
play_state() {
    e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    dm = re.search(r"content-desc=\"(Play|Pause)\"", tag)
    if not dm: continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm: continue
    x1, y1, x2, y2 = map(int, bm.groups())
    if x2 - x1 >= 100:
        print(dm.group(1)); sys.exit(0)
sys.exit(1)
' 2>/dev/null
}

wait_state() { # WANT LABEL
    local want="$1" label="$2" s="" i
    for i in $(seq 1 15); do
        s=$(play_state || true)
        if [ "$s" = "$want" ]; then
            note "$label: playback state = $s"
            echo "$s"
            return 0
        fi
        sleep 1
    done
    echo "e2e: FAIL - $label: playback state never became $want (last=${s:-none})" >&2
    return 1
}

# Tap the main transport button (setup only: force the playing state).
ensure_playing() { # LABEL
    local s; s=$(play_state || true)
    if [ "$s" = "Pause" ]; then note "$1: already playing"; return 0; fi
    local c; c=$(e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    dm = re.search(r"content-desc=\"(Play|Pause)\"", tag)
    if not dm: continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm: continue
    x1, y1, x2, y2 = map(int, bm.groups())
    if x2 - x1 >= 100:
        print((x1+x2)//2, (y1+y2)//2); sys.exit(0)
sys.exit(1)
') || { echo "e2e: FAIL - no main transport button ($1)" >&2; return 1; }
    adb_e shell input tap $c
    wait_state "Pause" "$1 (after tapping Play)" >/dev/null
}

# Two-finger tap on the artwork, then beside it. Each asserts the toggle.
tap2_art() {
    local b; b=$(e2e_node_bounds "Cover art") || { echo "e2e: FAIL - no Cover art node" >&2; return 1; }
    local x1 y1 x2 y2; read -r x1 y1 x2 y2 <<< "$b"
    local cx=$(( (x1 + x2) / 2 )) cy=$(( (y1 + y2) / 2 ))
    note "art bounds=[$x1,$y1 $x2,$y2] tap2 on art at ($cx,$cy)"
    adb_e shell "$MT_SH tap2 $((cx - 50)) $((cy - 40)) $((cx + 50)) $((cy + 40))"
}
tap2_beside() {
    local b; b=$(e2e_node_bounds "Cover art") || { echo "e2e: FAIL - no Cover art node" >&2; return 1; }
    local x1 y1 x2 y2; read -r x1 y1 x2 y2 <<< "$b"
    local cy=$(( (y1 + y2) / 2 ))
    local bx=$((x1 - 16))
    [ "$bx" -gt 0 ] || { echo "e2e: FAIL - no room beside the art (left edge $x1)" >&2; return 1; }
    note "beside tap: art left edge=$x1, fingers at x=$bx (outside image, inside band y=$cy)"
    adb_e shell "$MT_SH tap2 $bx $((cy - 60)) $bx $((cy + 60))"
}

run_leg() { # LABEL TAG
    local label="$1" tag="$2" before after
    e2e_wait_text "Collapse" 30
    ensure_playing "$label setup"
    before=$(wait_state "Pause" "$label before art tap")
    tap2_art; sleep 1
    after=$(wait_state "Play" "$label art tap pauses")
    note "$label ON ART: $before -> $after"
    e2e_screenshot "$tag-art-paused"
    before=$after
    tap2_art; sleep 1
    after=$(wait_state "Pause" "$label art tap resumes")
    note "$label ON ART: $before -> $after"
    before=$after
    tap2_beside; sleep 1
    after=$(wait_state "Play" "$label beside tap pauses")
    note "$label BESIDE ART: $before -> $after"
    e2e_screenshot "$tag-beside-paused"
    before=$after
    tap2_beside; sleep 1
    after=$(wait_state "Pause" "$label beside tap resumes")
    note "$label BESIDE ART: $before -> $after"
    e2e_screenshot "$tag-beside-resumed"
}

# --- fixture ---------------------------------------------------------------
FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>TwoFinger Show</title>
  <itunes:image href="http://127.0.0.1:8131/cover.png"/>
  <item>
    <title>E2E Episode One</title>
    <guid>tf-1</guid>
    <itunes:duration>120</itunes:duration>
    <enclosure url="http://127.0.0.1:8131/tf-1.wav" type="audio/wav" length="10584000"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/tf-1.wav" <<'EOF'
import wave, math, struct, sys
w = wave.open(sys.argv[1], "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 120):
    frames += struct.pack("<h", int(8000 * math.sin(2 * math.pi * 440 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF
python3 - "$FIXTURE_DIR/cover.png" <<'EOF'
import struct, sys, zlib
def chunk(t, d):
    c = struct.pack(">I", len(d)) + t + d
    return c + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
w = h = 600
raw = b"".join(b"\x00" + bytes((70, 110, 160, 255)) * w for _ in range(h))
png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
       + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))
open(sys.argv[1], "wb").write(png)
EOF
python3 -m http.server 8131 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
adb_e reverse tcp:8131 tcp:8131

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
e2e_subscribe_feed_url "http://127.0.0.1:8131/feed.xml"
e2e_wait_text "TwoFinger Show" 30
e2e_tap_text "TwoFinger Show"
e2e_wait_text "E2E Episode One" 30
e2e_tap_text "Play"
e2e_wait_text "Collapse" 30
sleep 2

# --- folded / default posture ----------------------------------------------
run_leg "folded" "01-folded"

# --- unfolded posture (wm override; activity recreates, reopen player) -----
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
if ! e2e_text_on_screen "Collapse"; then
    read -r W H <<< "$(e2e_disp_size)"
    adb_e shell input tap $((W * 40 / 100)) $((H - 70))
fi
e2e_wait_text "Collapse" 30
sleep 1
run_leg "unfolded" "02-unfolded"

adb_e shell wm size reset
adb_e shell wm density reset
note "both postures done"
echo "e2e: PASS - two-finger tap toggles play/pause on and beside the artwork, both directions, folded and unfolded" >&2
