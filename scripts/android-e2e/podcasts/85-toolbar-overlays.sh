#!/usr/bin/env bash
# podcasts: player toolbar overlays take over the toolbar, and their
# sliders render above the toolbar buttons (mirrors the audiobook
# player's ToolRow + SpeedSlider-above-SpeedRow layout).
#
#   1. collapsed: Shownotes, the speed pill and dB are all in the row
#   2. speed expanded (folded): dB and Shownotes are gone, only the
#      speed pill with its chevrons remains, and the first SeekBar
#      (the speed slider) sits above the speed pill in the dump
#   3. dismiss by tapping the cover artwork: the full row returns
#   4. preamp expanded (folded): the speed pill and Shownotes are
#      gone, only dB remains, and the first SeekBar (the preamp
#      slider) sits above the dB pill
#   5. dismiss, then unfolded (2076x2152 @ 480dpi): legs 2 and 4
#      repeat, with screenshots and status-bar legibility in both
#      postures for each expanded overlay state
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

# First SeekBar in the dump is the open overlay's slider (it renders
# above the seek slider). Assert its top is above LABEL's top.
assert_slider_above() { # LABEL
    e2e_dump > "$E2E_OUT/toolbar-dump.xml"
    python3 - "$E2E_OUT/toolbar-dump.xml" "$1" <<'PYEOF' || { echo "e2e: FAIL - overlay slider is not above its toolbar button ($1)" >&2; exit 1; }
import re, sys
xml = open(sys.argv[1]).read()
label = sys.argv[2]
seek_tops = []
label_top = None
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    bm = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
    if not bm:
        continue
    if "android.widget.SeekBar" in tag:
        seek_tops.append(int(bm.group(2)))
    tm = re.search(r'text="([^"]*)"', tag)
    if tm and tm.group(1) == label and label_top is None:
        label_top = int(bm.group(2))
if not seek_tops:
    sys.exit("no SeekBar in dump")
if label_top is None:
    sys.exit(f"label not in dump: {label}")
if not seek_tops[0] < label_top:
    sys.exit(f"slider top {seek_tops[0]} is not above {label} top {label_top}")
print(f"slider top {seek_tops[0]} above {label} top {label_top}")
PYEOF
}

tap_cover_art() {
    local w h
    read -r w h <<< "$(e2e_disp_size)"
    if [ "$w" -gt 1500 ]; then
        adb_e shell input tap $(( w * 220 / 1000 )) $(( h * 400 / 1000 ))
    else
        adb_e shell input tap $(( w * 500 / 1000 )) $(( h * 300 / 1000 ))
    fi
    sleep 1
}

check_speed_takeover() { # PREFIX
    local pfx="$1" spd
    spd=$(speed_label)
    [ -n "$spd" ] || { echo "e2e: FAIL - no speed label on player" >&2; exit 1; }
    e2e_tap_text "$spd"
    e2e_wait_text "Increase speed" 10
    e2e_wait_gone "dB" 10
    e2e_wait_gone "Shownotes" 10
    assert_slider_above "$spd"
    e2e_screenshot "$pfx-speed-expanded"
    e2e_assert_status_bar_legible "$E2E_OUT/$pfx-speed-expanded.png" "$pfx" || exit 1
    note "$pfx: speed overlay alone in toolbar, slider above the speed pill"
    tap_cover_art
    e2e_wait_gone "Increase speed" 10
    e2e_wait_text "dB" 10
    e2e_assert_text "Shownotes"
    note "$pfx: dismiss restored the full toolbar"
}

check_preamp_takeover() { # PREFIX
    local pfx="$1"
    e2e_tap_text "dB"
    e2e_wait_text "Preamp" 10
    e2e_wait_gone "Shownotes" 10
    if [ -n "$(speed_label)" ]; then
        echo "e2e: FAIL - speed pill still visible while preamp overlay is open" >&2; exit 1
    fi
    assert_slider_above "dB"
    e2e_screenshot "$pfx-preamp-expanded"
    e2e_assert_status_bar_legible "$E2E_OUT/$pfx-preamp-expanded.png" "$pfx" || exit 1
    note "$pfx: preamp overlay alone in toolbar, slider above the dB pill"
    tap_cover_art
    e2e_wait_gone "Preamp" 10
    e2e_wait_text "dB" 10
    if [ -z "$(speed_label)" ]; then
        echo "e2e: FAIL - speed pill did not return after preamp dismiss" >&2; exit 1
    fi
    e2e_assert_text "Shownotes"
    note "$pfx: dismiss restored the full toolbar"
}

# --- fixture: served 300 s tone episode --------------------------------------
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
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
# Typed through the verifying helper: under concurrent e2e load the IME
# drops characters (2026-12-02: field read ".../feed" without ".xml",
# subscribe never completed) and the bare input text below timed out.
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
e2e_assert_text "Shownotes"
e2e_assert_text "dB"
e2e_screenshot 01-toolbar-collapsed-folded
e2e_assert_status_bar_legible "$E2E_OUT/01-toolbar-collapsed-folded.png" folded || exit 1
note "folded: collapsed toolbar shows Shownotes, speed and dB"

# --- folded: each overlay takes over, slider above its button ------------------
check_speed_takeover 02-folded
check_preamp_takeover 03-folded

# --- unfolded -------------------------------------------------------------------
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
e2e_wait_text "1.00x" 20
check_speed_takeover 04-unfolded
check_preamp_takeover 05-unfolded

echo "e2e: PASS - speed and preamp overlays each take over the toolbar alone with their slider above the toolbar button, dismiss restores the full toolbar, folded and unfolded" >&2
