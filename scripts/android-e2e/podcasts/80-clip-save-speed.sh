#!/usr/bin/env bash
# podcasts: clip save speed + output correctness (stream-copy fast path).
#
# Regression for the clip exporter: saving used to run the whole clip through
# a Media3 Transformer decode+re-encode, so an 8-minute clip took 30-60 s
# (63.1 s on device, see telemetry 2026-11-13). The fast path stream-copies
# encoded samples (MP3 frame copy, AAC extractor->muxer) and must finish in
# seconds, independent of clip length.
#
# Three legs, each measures wall time from tapping Save to the "Clip saved"
# snackbar and verifies the output file:
#   A. MP3 episode, downloaded, ~8 min clip  (fast path: MP3 frame copy)
#   B. AAC/m4a episode, downloaded, ~8 min   (fast path: extractor->muxer)
#   C. MP3 episode, streamed, ~2 min clip    (fast path: ranged HTTP copy)
# Verification per leg: ffprobe duration ~= the clip sheet's displayed
# End-Start, ffmpeg decodes without errors, and the tone at the clip head
# matches the tone in the source at the displayed Start (fixtures are
# 10 s tone segments, freq = 200 + 10*segmentIdx Hz).
#
# Env: CLIP_SAVE_MAX_S — upper bound for each save in s (default 30).
# Set it high when measuring the old transcode path (e.g. 1200).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

# Silent deaths under set -e cost hours; report the exact line. -E makes the
# ERR trap fire inside functions, where every scenario helper runs.
set -E
trap 'echo "e2e: script died at line $LINENO (rc=$?)" >&2' ERR

PKG="${E2E_PKG:?}"
# 30 s: the transcode fallback this guards against takes minutes;
# the fold AVD runs the legit AAC stream-copy leg at ~15.5 s
# (phone AVD ~13 s), so the old phone-calibrated 15 was too tight.
CLIP_SAVE_MAX_S="${CLIP_SAVE_MAX_S:-30}"
# Boot-race guard: verify the emulator under ANDROID_SERIAL is really a
# podcasts phone AVD before touching anything. Since the pooled-AVD runner
# migration (2026-11-14) there are no dedicated per-app AVDs — the pooled
# phone AVD IS the expected one; clip0f01 is the pre-pool dedicated AVD.
AVD_HERE=$(adb_e emu avd name 2>/dev/null | head -1 | tr -d '\r')
[[ "$AVD_HERE" == *clip0f01* || "$AVD_HERE" == *forge-pool-phone-api35* || "$AVD_HERE" == *forge-pool-fold-api35* ]] || {
    echo "e2e: FAIL — emulator is AVD '$AVD_HERE', not the podcasts phone AVD (boot race)" >&2
    exit 1
}
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset || true
adb_e shell wm density reset || true
# Smaller density so the whole clip card (incl. the Save row) fits on the
# portrait player without scrolling — vertical swipes on the player are
# claimed by the swipe-up-to-queue gesture, so the column can't be scrolled.
adb_e shell wm density 360

FIXTURE_DIR="$(mktemp -d)"
note "generating tone fixtures in $FIXTURE_DIR"
# Per-run port: another session's scenario may hold 8123.
PORT=$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1]);s.close()')
FILTER="$(python3 - <<'EOF'
segs = [f"sine=frequency={200 + 10 * k}:duration=10[s{k}]" for k in range(58)]
chain = "".join(f"[s{k}]" for k in range(58))
print(";".join(segs) + ";" + chain + "concat=n=58:v=0:a=1[out]")
EOF
)"
ffmpeg -v error -y -filter_complex "$FILTER" -map "[out]" \
    -ar 44100 -ac 1 -c:a libmp3lame -b:a 128k "$FIXTURE_DIR/e2e.mp3"
ffmpeg -v error -y -filter_complex "$FILTER" -map "[out]" \
    -ar 44100 -ac 1 -c:a aac -b:a 96k "$FIXTURE_DIR/e2e.m4a"

cat > "$FIXTURE_DIR/feed.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Speed</title>
  <item>
    <title>E2E MP3 Episode</title>
    <guid>e2e-mp3-1</guid>
    <itunes:duration>580</itunes:duration>
    <enclosure url="http://127.0.0.1:$PORT/e2e.mp3" type="audio/mpeg" length="9200000"/>
  </item>
  <item>
    <title>E2E AAC Episode</title>
    <guid>e2e-aac-1</guid>
    <itunes:duration>580</itunes:duration>
    <enclosure url="http://127.0.0.1:$PORT/e2e.m4a" type="audio/mp4" length="7000000"/>
  </item>
  <item>
    <title>E2E Stream Episode</title>
    <guid>e2e-mp3-2</guid>
    <itunes:duration>580</itunes:duration>
    <enclosure url="http://127.0.0.1:$PORT/e2e.mp3" type="audio/mpeg" length="9200000"/>
  </item>
</channel>
</rss>
XML

python3 -m http.server "$PORT" --bind 127.0.0.1 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
httpd_ok=0
for i in $(seq 1 20); do
    if curl -sf "http://127.0.0.1:$PORT/feed.xml" >/dev/null; then httpd_ok=1; break; fi
    sleep 0.5
done
[ "$httpd_ok" = 1 ] || { echo "e2e: FAIL — fixture httpd did not start" >&2; exit 1; }
adb_e reverse "tcp:$PORT" "tcp:$PORT"

adb_e shell mkdir -p /sdcard/Clips
adb_e shell "rm -f /sdcard/Clips/E2E*" || true
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
# The clip folder is NOT seeded via shared_prefs: a hand-written tree uri has
# no persisted SAF grant, and createDocument dies with a Permission Denial
# (seen in telemetry: "Permission Denial: opening provider
# com.android.externalstorage.ExternalStorageProvider"). Instead the first
# save drives the real folder picker (pick_clip_folder_if_needed), exactly
# like a user: the app takes the persistable grant and saves the uri itself.

e2e_launch "$PKG/.MainActivity"
# Under concurrent-emulator host load SystemUI can ANR right after boot;
# dismiss the dialog so the first dump can proceed.
if e2e_text_on_screen "System UI isn't responding" 2>/dev/null; then
    note "SystemUI ANR dialog up — tapping Wait"
    e2e_tap_text "Wait" || true
    sleep 2
fi
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
# 'input text' races the field's focus on a cold emulator: verify the typed
# URL actually landed, clear and retype if not.
typed=0
for i in 1 2 3 4 5; do
    adb_e shell "input text 'http://127.0.0.1:$PORT/feed.xml'"
    sleep 1
    if e2e_dump | grep -q "$PORT/feed.xml"; then typed=1; break; fi
    adb_e shell input keyevent 123   # MOVE_END
    for k in $(seq 1 32); do adb_e shell input keyevent 67; done  # backspace
done
[ "$typed" = 1 ] || { echo "e2e: FAIL — could not type feed URL" >&2; exit 1; }
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Speed" 30

# Tap the center of the Nth node whose text/content-desc contains TARGET.
e2e_node_center_nth() { # TARGET N
    e2e_dump | E2E_TARGET="$1" E2E_N="$2" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target, nth = os.environ["E2E_TARGET"], int(os.environ["E2E_N"])
seen = 0
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    texts = re.findall(r"(?:text|content-desc)=\"([^\"]*)\"", tag)
    if not any(target in t for t in texts):
        continue
    seen += 1
    if seen < nth:
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    sys.exit(0)
sys.exit(f"node not found: {target} #{nth}")
'
}

# Parse the clip sheet's displayed Start/End (m:ss) from the dump: the time
# text on the same row as the Start / End labels.
clip_times() { # -> "startSec endSec"
    e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
nodes = []
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r" text=\"([^\"]*)\"", tag)
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if tm and bm:
        nodes.append((tm.group(1), bm.groups()))
def row_time(label):
    ly = None
    for t, (x1, y1, x2, y2) in nodes:
        if t == label:
            ly = (int(y1) + int(y2)) // 2
    if ly is None:
        return None
    for t, (x1, y1, x2, y2) in nodes:
        cy = (int(y1) + int(y2)) // 2
        if abs(cy - ly) <= 50 and re.fullmatch(r"\d+:\d\d", t):
            m, s = t.split(":")
            return int(m) * 60 + int(s)
    return None
start, end = row_time("Start"), row_time("End")
if start is None or end is None:
    sys.exit(f"clip times not found on sheet (start={start} end={end})")
print(start, end)
'
}

# Tap the seekbar at FRAC (0..1) of its track, wait for the seek to land.
seek_frac() { # FRAC
    local bounds x1 y1 x2 y2
    bounds=$(e2e_dump | python3 -c '
import re, sys
for node in re.finditer(r"<node [^>]*>", sys.stdin.read()):
    if "android.widget.SeekBar" in node.group(0):
        bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node.group(0))
        if bm:
            print(" ".join(bm.groups())); sys.exit(0)
sys.exit("no SeekBar on screen")
')
    [ -n "$bounds" ] || { echo "e2e: seek bar not found" >&2; exit 1; }
    read -r x1 y1 x2 y2 <<< "$bounds"
    adb_e shell input tap "$((x1 + (x2 - x1) * $1 / 100))" "$(((y1 + y2) / 2))"
    sleep 2
}

# Player for one episode (paused), clip sheet open with Start/End set from
# seekbar taps. Streams: EPI_TITLE, START_FRAC, END_FRAC.
open_clip_selection() {
    e2e_tap_text "$EPI_TITLE"
    e2e_wait_text "$EPI_TITLE" 10   # episode sheet is up
    if [ "${DO_DOWNLOAD:-0}" = 1 ]; then
        e2e_tap_text "Download"
        e2e_wait_text "Downloaded" 120
        note "download finished"
    fi
    local n
    for n in 1 2 3; do
        local center
        center=$(e2e_node_center_nth "Play" "$n" 2>/dev/null || true)
        # not [ -n ] && cmd: an empty center would trip set -e and kill the
        # script with no message
        if [ -n "$center" ]; then adb_e shell input tap $center; fi
        if e2e_wait_text "Collapse" 15; then break; fi
        # not [ = ] &&: the false branch would trip set -e and exit silently
        if [ "$n" = 3 ]; then
            echo "e2e: FAIL — could not start playback" >&2
            exit 1
        fi
    done
    sleep 2
    e2e_tap_text "Pause"
    e2e_wait_text "Play" 10
    seek_frac "$START_FRAC"
    e2e_tap_text "Clip"
    e2e_wait_text "Use current position" 15
    e2e_tap_text "Use current position"     # start row
    sleep 1
    seek_frac "$END_FRAC"
    # The end row is enabled once the position ticker updates nowMs past the
    # start; under load that can lag the tap. Re-tap until the sheet shows
    # "Length:" (end accepted), re-seeking first on retries.
    local r c2 ok=0
    for r in 1 2 3; do
        c2=$(e2e_node_center_nth "Use current position" 2 2>/dev/null || true)
        if [ -n "$c2" ]; then adb_e shell input tap $c2; fi
        sleep 3
        if e2e_text_on_screen "Length:"; then ok=1; break; fi
        seek_frac "$END_FRAC"
    done
    if [ "$ok" != 1 ]; then
        e2e_dump > "$E2E_OUT/clip-length-fail.xml" || true
        e2e_assert_text "Length:"
    fi
    e2e_assert_text "Save"    # whole card must fit (scenario runs at density 360)
}

# Drive the system folder picker when the dialog has no folder yet. On the
# API 35 emulator image OPEN_DOCUMENT_TREE opens straight at the device root
# with a "USE THIS FOLDER" button: navigate into Clips, confirm. The app
# then holds a real persisted SAF grant (it takes it in onPickFolder).
pick_clip_folder_if_needed() {
    if ! e2e_text_on_screen "Choose folder…"; then return 0; fi  # folder already selected
    e2e_tap_text "Choose folder…"
    if ! e2e_wait_text "Clips" 25; then
        e2e_dump > "$E2E_OUT/picker-clips-missing.xml" || true
        e2e_assert_text "Clips"
    fi
    e2e_tap_text "Clips"                       # navigate into the folder
    if ! e2e_wait_text "USE THIS FOLDER" 25; then
        e2e_dump > "$E2E_OUT/picker-use-missing.xml" || true
        e2e_assert_text "USE THIS FOLDER"
    fi
    e2e_tap_text "USE THIS FOLDER"
    # API 35 asks for confirmation: "Allow Podcasts to access files in
    # Clips?" with CANCEL / ALLOW buttons. Tap ALLOW by its uppercase text:
    # the sentence-case 'Allow' also substring-matches the dialog title.
    if e2e_wait_text "access files in" 15; then
        if e2e_text_on_screen "ALLOW"; then e2e_tap_text "ALLOW"
        elif e2e_text_on_screen "Allow"; then e2e_tap_text "Allow"
        else
            e2e_dump > "$E2E_OUT/picker-allow-missing.xml" || true
            e2e_assert_text "ALLOW"
        fi
    fi
    sleep 2
    e2e_wait_text "File name" 15
}

# Save via the dialog, timed, then verify the output file: duration ~= the
# displayed End-Start, decodes cleanly, and the tone at the clip head equals
# the fixture's tone at the displayed Start. Args: FILE_PREFIX START_SEC END_SEC.
timed_save_and_verify() { # FILE_PREFIX START_SEC END_SEC
    local prefix="$1" startSec="$2" expectLen=$(( $3 - $2 )) t0 t1 elapsed out
    e2e_tap_text "Save"                       # sheet Save -> dialog
    e2e_wait_text "File name" 15
    pick_clip_folder_if_needed
    e2e_node_center_nth "Save" 2 >/dev/null || {
        echo "e2e: FAIL — dialog Save button not found" >&2; exit 1; }
    adb_e shell input tap $(e2e_node_center_nth "Save" 2)
    # Detect success by the output file, not the snackbar: on a fast save the
    # snackbar is gone within seconds, which slow uiautomator polls can miss
    # entirely (and one hung dump wedged a whole run). adb ls is cheap.
    t0=$(date +%s%N)
    local out=""
    for i in $(seq 1 240); do
        out=$(adb_e shell "ls /sdcard/Clips/" 2>/dev/null | tr -d '\r' | { grep -F "$prefix" || true; } | head -1)
        if [ -n "$out" ]; then break; fi
        sleep 0.5
    done
    t1=$(date +%s%N)
    elapsed_ms=$(( (t1 - t0) / 1000000 ))
    elapsed=$(( elapsed_ms / 1000 ))
    [ -n "$out" ] || {
        echo "e2e: FAIL — no output file for $prefix after ${elapsed}s (save failed or hung)" >&2
        exit 1
    }
    note "save took ${elapsed_ms}ms (clip from ${prefix})"
    if [ "$elapsed_ms" -gt "$(( CLIP_SAVE_MAX_S * 1000 ))" ]; then
        echo "e2e: FAIL — save took ${elapsed_ms}ms > ${CLIP_SAVE_MAX_S}s ($prefix)" >&2
        exit 1
    fi

    sleep 3   # SAF write settle
    out=$(adb_e shell "ls /sdcard/Clips/" | tr -d '\r' | { grep -F "$prefix" || true; } | head -1)
    local local_file="$FIXTURE_DIR/out_${prefix// /_}"
    adb_e pull "/sdcard/Clips/$out" "$local_file" >/dev/null

    local dur
    dur=$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$local_file")
    note "output $out: ffprobe duration=${dur}s expected~${expectLen}s size=$(stat -c%s "$local_file")"
    python3 - "$dur" "$expectLen" <<'EOF'
import sys
dur, expect = float(sys.argv[1]), int(sys.argv[2])
if abs(dur - expect) > 2.0:
    sys.exit(f"e2e: FAIL — output duration {dur:.1f}s vs expected ~{expect}s")
EOF

    # Decode check: no ffmpeg errors in the first 30 s.
    ffmpeg -v error -t 30 -i "$local_file" -f null - 2> "$FIXTURE_DIR/decode_err.txt"
    if [ -s "$FIXTURE_DIR/decode_err.txt" ]; then
        echo "e2e: FAIL — decode errors: $(cat "$FIXTURE_DIR/decode_err.txt")" >&2
        exit 1
    fi

    # Start-point check: dominant tone at the clip head must equal the
    # fixture's tone at the displayed Start (10 s segments, 200+10k Hz).
    ffmpeg -v error -y -i "$local_file" -t 2 "$FIXTURE_DIR/head.wav"
    ffmpeg -v error -y -ss "$startSec" -i "$FIXTURE_DIR/e2e.mp3" -t 2 "$FIXTURE_DIR/ref.wav"
    python3 - "$FIXTURE_DIR" "$startSec" <<'EOF'
import sys, wave, struct
def dominant_hz(path):
    w = wave.open(path, "rb")
    n = w.getnframes(); sr = w.getframerate()
    data = struct.unpack(f"<{n}h", w.readframes(n))
    lo, hi = n // 4, 3 * n // 4          # skip decoder ramp-in/out
    crossings = sum(1 for i in range(lo, hi - 1) if data[i] < 0 <= data[i + 1])
    seconds = (hi - lo) / sr
    return crossings / seconds             # one rising edge per cycle
head, ref, start = (dominant_hz(f"{sys.argv[1]}/head.wav"),
                    dominant_hz(f"{sys.argv[1]}/ref.wav"),
                    int(sys.argv[2]))
expect = 200 + 10 * (start // 10)
for name, hz in (("clip head", head), ("reference", ref)):
    if abs(hz - expect) > 12:
        sys.exit(f"e2e: FAIL — {name} tone {hz:.0f}Hz, expected {expect}Hz (start={start}s)")
print(f"scenario: start-point tone ok — head {head:.0f}Hz == ref {ref:.0f}Hz == expected {expect}Hz", file=sys.stderr)
EOF

    adb_e shell rm -f "/sdcard/Clips/$out"
    adb_e logcat -d -s ClipExport > "$E2E_OUT/clipexport-$prefix.log" 2>&1 || true
    note "leg $prefix OK — save ${elapsed}s"
}

# --- Leg A: MP3 episode, downloaded, ~8 min clip -----------------------------
EPI_TITLE="E2E MP3 Episode" DO_DOWNLOAD=1 START_FRAC=10 END_FRAC=93 open_clip_selection
read -r S E <<< "$(clip_times)"
timed_save_and_verify "E2E MP3 Episode" "$S" "$E"

# Back out to the feed list for the next leg.
adb_e shell input keyevent 4; sleep 1

# --- Leg B: AAC episode, downloaded, ~8 min clip -----------------------------
EPI_TITLE="E2E AAC Episode" DO_DOWNLOAD=1 START_FRAC=10 END_FRAC=93 open_clip_selection
read -r S E <<< "$(clip_times)"
timed_save_and_verify "E2E AAC Episode" "$S" "$E"

adb_e shell input keyevent 4; sleep 1

# --- Leg C: MP3 episode, streamed (never downloaded), ~2 min clip ------------
EPI_TITLE="E2E Stream Episode" DO_DOWNLOAD=0 START_FRAC=50 END_FRAC=70 open_clip_selection
read -r S E <<< "$(clip_times)"
timed_save_and_verify "E2E Stream Episode" "$S" "$E"

adb_e shell input keyevent 4
adb_e shell wm density reset || true
note "all clip-save legs passed"
