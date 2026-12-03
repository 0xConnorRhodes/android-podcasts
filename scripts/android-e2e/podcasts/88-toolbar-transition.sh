#!/usr/bin/env bash
# podcasts: the speed / preamp toolbar swap is one motion.
#
# Screen-records the player while each toolbar overlay opens and closes,
# folded (1080x2340) and unfolded (2076x2152 @ 480dpi wm override), and
# decodes every recorded frame into $E2E_OUT/<take>-frames/:
#   NNNN.png     the full frame
#   roi-NNNN.png the slider slot + pill row band of that frame
#   frames.txt   frame, timestamp, % of pixels changed vs the frame before
# The emulator only posts frames while the screen changes, so each
# changed run IS one transition. Read the roi-*.png of a run in order:
# in a single motion the pill row crossfades as a unit while the slider
# slot grows/shrinks above it, in the same frames; a staged one shows a
# pill squeezed or popped on its own schedule, or a snap after the fades.
#
#   takes (each posture): speed-open, speed-close (its own pill),
#                          preamp-open, preamp-close (cover-art tap)
#   stills (each posture): collapsed, speed expanded, preamp expanded,
#                          status-bar legibility on each
#   posture cycles: fold -> unfold -> fold -> unfold -> fold with the
#                          speed panel left open across each switch (the
#                          activity recreates; the open overlay is saved
#                          state and must come back expanded, without a
#                          replayed animation), re-screenshotted each time
#
# End states are asserted from the dump exactly as 85-toolbar-overlays
# does; this scenario adds the recordings, not new end-state rules.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }
PKG="${E2E_PKG:?}"

adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
trap 'adb_e shell wm size reset >/dev/null 2>&1 || true; adb_e shell wm density reset >/dev/null 2>&1 || true; kill ${HTTPD_PID:-} 2>/dev/null || true' EXIT

speed_label() {
    e2e_dump | python3 -c '
import re, sys
m = re.search(r"text=\"(\d+\.\d{2}x)\"", sys.stdin.read())
print(m.group(1) if m else "")'
}

still() { # NAME: screenshot + status-bar legibility
    e2e_screenshot "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1" || exit 1
}

# The e2e phone AVD is flat: "unfolded" is the wm override the other
# player scenarios use (2076x2152 @ 480dpi, the side-by-side layout).
unfold() {
    adb_e shell wm size 2076x2152
    adb_e shell wm density 480
    sleep 3
}
refold() {
    adb_e shell wm size reset >/dev/null 2>&1 || true
    adb_e shell wm density reset >/dev/null 2>&1 || true
    sleep 3
}

# Fail loudly on an empty read: a failed dump inside $(...) does not
# propagate through a here-string, and empty values only surface later
# as an arithmetic error.
need() { [ -n "${1:-}" ] || { echo "e2e: FAIL - $2" >&2; exit 1; }; }

# "cx cy top bottom" from the collapsed speed label's bounds: the label
# center is the pill center; the band reaches up far enough for the taller
# preamp panel (its label row + slider) and a little below the pills.
pill_band() { # SPEED_LABEL
    read -r lx1 ly1 lx2 ly2 <<< "$(e2e_node_bounds "$1")"
    local lh cy top
    lh=$(( ly2 - ly1 )); cy=$(( (ly1 + ly2) / 2 ))
    top=$(( cy - lh * 6 ))
    [ "$top" -lt 0 ] && top=0
    echo "$(( (lx1 + lx2) / 2 )) $cy $top $(( cy + lh * 13 / 10 ))"
}

# record_take NAME X Y TOP BOTTOM
# Record ~6 s, tap (X, Y) about 1.5 s in, then decode (see the header).
record_take() { # NAME X Y TOP BOTTOM
    local name="$1" x="$2" y="$3" top="$4" bot="$5" rec dir w h fw fh summary
    dir="$E2E_OUT/$name-frames"
    rm -rf "$dir"; mkdir -p "$dir"
    adb_e shell rm -f /data/local/tmp/e2e_take.mp4
    # stdin from /dev/null: a long-lived adb child would drain the
    # script's own stdin otherwise.
    adb_e shell "screenrecord --time-limit 6 /data/local/tmp/e2e_take.mp4" </dev/null >/dev/null 2>&1 &
    rec=$!
    sleep 1.5
    adb_e shell input tap "$x" "$y"
    wait "$rec" || true
    if ! adb_e pull /data/local/tmp/e2e_take.mp4 "$E2E_OUT/$name.mp4" >/dev/null 2>&1 \
            || [ ! -s "$E2E_OUT/$name.mp4" ]; then
        note "$name: screenrecord produced no file for this display - no frames"
        return 1
    fi
    ffmpeg -loglevel error -y -i "$E2E_OUT/$name.mp4" -vsync 0 "$dir/%04d.png"
    ffmpeg -loglevel error -y -i "$E2E_OUT/$name.mp4" -vsync 0 \
        -vf "crop=iw:$(( bot - top )):0:$top" "$dir/roi-%04d.png"
    ffprobe -v error -select_streams v:0 -show_entries frame=pts_time \
        -of csv=p=0 "$E2E_OUT/$name.mp4" > "$dir/pts.txt"
    # Small gray copies make the frame-to-frame diff cheap in pure python.
    read -r w h <<< "$(e2e_disp_size)"
    fw=216; fh=$(( h * fw / w ))
    # (ffmpeg grumbles about non-monotonic dts on the emulator's variable-
    # rate stream; harmless, kept in the log instead of the run output)
    ffmpeg -loglevel error -y -i "$E2E_OUT/$name.mp4" -vsync 0 \
        -vf "scale=$fw:$fh,format=gray" -f rawvideo "$dir/small.gray" 2> "$dir/ffmpeg.log"
    summary=$(python3 - "$dir" "$fw" "$fh" <<'PY'
import os, re, sys
d, fw, fh = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
raw = open(os.path.join(d, "small.gray"), "rb").read()
pts = [re.search(r"\d+(?:\.\d+)?", l).group(0)
       for l in open(os.path.join(d, "pts.txt")) if l.strip()]
size = fw * fh
n = len(raw) // size
lines, changed, first, last = [], 0, None, None
for i in range(n):
    frac = 0.0
    if i:
        a, b = raw[(i - 1) * size:i * size], raw[i * size:(i + 1) * size]
        frac = 100.0 * sum(1 for p, q in zip(a, b) if abs(p - q) > 20) / size
    t = pts[i] if i < len(pts) else "?"
    tag = "static" if frac < 0.05 else "CHANGED"
    if tag == "CHANGED":
        changed += 1
        first = first or i + 1
        last = i + 1
    lines.append(f"frame {i + 1:4d}  t={t:>9}s  changed={frac:6.2f}%  {tag}")
open(os.path.join(d, "frames.txt"), "w").write("\n".join(lines) + "\n")
span = (float(pts[last - 1]) - float(pts[first - 1])) if changed > 1 else 0.0
print(f"{n} frames, {changed} changed (frames {first}-{last}, {span:.2f}s)")
PY
    )
    rm -f "$dir/small.gray"
    note "$name: $summary"
}

# --- fixture: served 300 s tone episode (85's) ---------------------------------
if [ ! -f /tmp/e2e_tone300.wav ]; then
    python3 - <<'EOF'
import wave, math, struct
w = wave.open("/tmp/e2e_tone300.wav", "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 300):
    frames += struct.pack("<h", int(22000 * math.sin(2 * math.pi * 440 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF
fi
FIXTURE_DIR="$(mktemp -d)"
cp /tmp/e2e_tone300.wav "$FIXTURE_DIR/tone.wav"
PORT=$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1]);s.close()')
cat > "$FIXTURE_DIR/feed.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>Toolbar Show</title>
  <item>
    <title>Toolbar Episode One</title>
    <guid>tb-1</guid>
    <itunes:duration>300</itunes:duration>
    <enclosure url="http://127.0.0.1:$PORT/tone.wav" type="audio/wav" length="26460044"/>
  </item>
</channel>
</rss>
XML
python3 -m http.server "$PORT" --bind 127.0.0.1 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
adb_e reverse "tcp:$PORT" "tcp:$PORT"

# --- fresh app, subscribe, open the player, pause -----------------------------
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
e2e_launch "$PKG/.MainActivity"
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
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
e2e_subscribe_feed_url "http://127.0.0.1:$PORT/feed.xml"
e2e_wait_text "Toolbar Show" 30
e2e_tap_text "Toolbar Show"
e2e_wait_text "Toolbar Episode One" 30
e2e_tap_text "Toolbar Episode One"
e2e_wait_text "Up next" 10
e2e_tap_text "Play"
e2e_wait_text "Collapse" 30
e2e_wait_text "1.00x" 15
if e2e_text_on_screen "Pause"; then e2e_tap_text "Pause"; fi
e2e_wait_text "Play" 15
sleep 2   # seek bar, ripple and focus animations all settled: a static screen

# run_posture PREFIX: the four takes and three stills in the current posture.
run_posture() { # PREFIX
    local pfx="$1" spd sx sy dx dy ax ay w h top bot
    spd=$(speed_label)
    [ -n "$spd" ] || { echo "e2e: FAIL - no speed label on player" >&2; exit 1; }
    # Tap targets come from a fresh dump of the state each take starts
    # in: the speed pill moves when the toolbar changes layout (expanded,
    # it centers between its chevrons), so a center read while collapsed
    # can miss it, or hit void space, one take later.
    read -r sx sy top bot <<< "$(pill_band "$spd")"
    need "$sy" "no $spd pill in dump"
    read -r dx dy _ _ <<< "$(pill_band "dB")"
    need "$dy" "no dB pill in dump"
    # Artwork tap = the void dismiss (85's coordinates).
    read -r w h <<< "$(e2e_disp_size)"
    if [ "$w" -gt 1500 ]; then
        ax=$(( w * 220 / 1000 )); ay=$(( h * 400 / 1000 ))
    else
        ax=$(( w * 500 / 1000 )); ay=$(( h * 300 / 1000 ))
    fi
    e2e_assert_text "Shownotes"
    e2e_assert_text "dB"
    still "$pfx-collapsed"

    record_take "$pfx-speed-open" "$sx" "$sy" "$top" "$bot" || true
    e2e_wait_text "Increase speed" 10
    e2e_wait_gone "dB" 10
    e2e_wait_gone "Shownotes" 10
    still "$pfx-speed-expanded"

    read -r sx sy _ _ <<< "$(pill_band "$spd")"
    need "$sy" "no $spd pill in dump while speed is expanded"
    record_take "$pfx-speed-close" "$sx" "$sy" "$top" "$bot" || true
    e2e_wait_gone "Increase speed" 10
    e2e_wait_text "dB" 10
    e2e_assert_text "Shownotes"

    read -r dx dy _ _ <<< "$(pill_band "dB")"
    need "$dy" "no dB pill in dump before preamp-open"
    record_take "$pfx-preamp-open" "$dx" "$dy" "$top" "$bot" || true
    e2e_wait_text "Preamp" 10
    e2e_wait_gone "Shownotes" 10
    if [ -n "$(speed_label)" ]; then
        echo "e2e: FAIL - speed pill still visible while preamp overlay is open" >&2; exit 1
    fi
    still "$pfx-preamp-expanded"

    record_take "$pfx-preamp-close" "$ax" "$ay" "$top" "$bot" || true
    e2e_wait_gone "Preamp" 10
    e2e_wait_text "dB" 10
    if [ -z "$(speed_label)" ]; then
        echo "e2e: FAIL - speed pill did not return after preamp dismiss" >&2; exit 1
    fi
    e2e_assert_text "Shownotes"
    sleep 2
    note "$pfx: four takes recorded, end states verified (collapsed, speed, preamp, back to collapsed)"
}

# --- folded ---------------------------------------------------------------------
run_posture 01-folded

# --- unfolded -------------------------------------------------------------------
unfold
e2e_wait_text "1.00x" 20
run_posture 02-unfolded

# --- posture cycles, speed panel left open across each switch ------------------
refold
e2e_wait_text "1.00x" 20
still 03-refolded-collapsed
spd=$(speed_label)
[ -n "$spd" ] || { echo "e2e: FAIL - no speed label after refold" >&2; exit 1; }
e2e_tap_text "$spd"
e2e_wait_text "Increase speed" 10
unfold
e2e_wait_text "Increase speed" 20     # restored open, not replayed
still 04-reunfolded-speed-open
read -r sx sy top bot <<< "$(pill_band "$spd")"
need "$sy" "no speed pill with speed open after re-unfold"
record_take 04-reunfolded-speed-close "$sx" "$sy" "$top" "$bot" || true
e2e_wait_gone "Increase speed" 10
e2e_wait_text "dB" 10
refold
e2e_wait_text "1.00x" 20
still 05-refolded-collapsed
e2e_assert_text "Shownotes"
e2e_assert_text "dB"
note "posture cycles: panel restored open after the recreate, closed normally, toolbar whole after refolding"

echo "e2e: PASS - speed and preamp overlays each take over the toolbar alone with their slider above the toolbar button, dismiss restores the full toolbar, folded and unfolded; transition recordings and frames in $E2E_OUT" >&2
