#!/usr/bin/env bash
# Perceived-volume equivalence: podcasts2's preamp slider vs audio_preamp's,
# measured from the AVD's REAL audio output (QEMU wav backend).
#
# The user's standard: the same number must produce the same loudness
# regardless of which app's slider it is dialed on, when used independently.
# This scenario plays the same served tone episode and A/B tests:
#
#   leg 1: podcasts2's player "dB" slider at -5   -> captured RMS delta
#   leg 2: audio_preamp's slider at -5            -> captured RMS delta
#
# The two deltas must agree within 1.5 dB. (audio_preamp's own scaling was
# already verified against dialed values in its 05-volume scenario.)
#
# REQUIREMENT: the emulator must be booted with the wav backend, e.g.
#   QEMU_AUDIO_DRV=wav QEMU_WAV_PATH=/tmp/emuaudio-podcasts2.wav \
#     emulator -avd forge-test-podcasts2-vol -no-window -no-boot-anim \
#       -gpu swiftshader_indirect -no-snapshot-save -port 5678 &
# (plain `-no-audio` AVDs have no measurable audio path).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"
WAV=/tmp/emuaudio-podcasts2.wav
SIBLING_APK=/home/developer/builds/apk/apps/android/audio_preamp/app/build/outputs/apk/debug/app-debug.apk
PREPKG=com.connor.audiopreamp

vol_diag() { echo "[05-volume] $*"; }

[ -f "$WAV" ] || {
    echo "e2e: FAIL — $WAV missing; boot the emulator with QEMU_AUDIO_DRV=wav (see header)" >&2
    exit 1
}
[ -f "$SIBLING_APK" ] || {
    echo "e2e: FAIL — sibling audio_preamp debug APK missing at $SIBLING_APK (run its e2e build once)" >&2
    exit 1
}

# --- fixture: served 300 s tone episode (adb reverse loopback) ---------------
if [ ! -f /tmp/e2e_tone300.wav ]; then
    python3 - <<'EOF'
import wave, math, struct
w = wave.open("/tmp/e2e_tone300.wav", "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
amp = 22000
frames = bytearray()
for i in range(44100 * 300):
    frames += struct.pack("<h", int(amp * math.sin(2 * math.pi * 440 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF
fi
FIXTURE_DIR="$(mktemp -d)"
cp /tmp/e2e_tone300.wav "$FIXTURE_DIR/tone.wav"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Episode One</title>
    <guid>e2e-1</guid>
    <itunes:duration>12808</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/tone.wav" type="audio/wav" length="26460044"/>
  </item>
</channel>
</rss>
XML
python3 -m http.server 8123 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8123 tcp:8123

# --- RMS of the CURRENT steady regime ----------------------------------------
# The wav tip lags wall clock (guest buffering), so naive "last 4 s"
# windows can straddle a regime change. Instead: bucket the last ~60 s of
# capture into 1 s RMS values and take the newest RUN of buckets that are
# stable within 0.6 dB (>= 6 s long) — that is the regime actually on the
# wire at capture time.
regime_rms() { # POS
    python3 - "$WAV" "$1" <<'EOF'
import struct, math, sys, statistics
path, pos = sys.argv[1], int(sys.argv[2])
sec = 176400
with open(path, "rb") as f:
    f.seek(44 + max(0, pos - 44 - 60 * sec))
    d = f.read(60 * sec)
smp = struct.unpack(f"<{len(d)//2}h", d[: len(d)//2*2])
buckets = []
for i in range(0, len(smp) - sec, sec):
    c = smp[i:i+sec]
    buckets.append(math.sqrt(sum(x*x for x in c) / len(c)))
if not buckets:
    print(0.000001); sys.exit()
# newest stable run: walk backwards while each bucket stays within 0.6 dB
# of the run's running median
run = [buckets[-1]]
for v in reversed(buckets[:-1]):
    med = statistics.median(run)
    if med > 0 and abs(20 * math.log10(v / med)) <= 0.6:
        run.append(v)
    else:
        break
print(f"{statistics.median(run):.6f}")
EOF
}
wsize() { stat -c %s "$WAV"; }
started() { adb_e shell dumpsys audio 2>/dev/null | grep -q "state:started"; }
# Wait until the capture has advanced >= $1 seconds of audio past the given
# byte offset — the tip then reflects post-change audio whatever the lag.
wait_captured() { # FROM_SIZE SECS
  local need=$(( $(stat -c %s "$WAV") + $2 * 176400 ))
  for i in $(seq 40); do
    [ "$(stat -c %s "$WAV")" -ge "$need" ] && return 0
    sleep 3
  done
  return 1
}

# --- fresh app, hermetic, subscribe, play ------------------------------------
adb_e shell settings put global podcasts2_disable_sync 1
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "Add feed"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 30
e2e_tap_text "E2E Episode One"   # row click plays + opens the player

# wait until audio is actually flowing
for i in $(seq 15); do started && break; sleep 2; done
started || { echo "e2e: FAIL — playback never started" >&2; exit 1; }
L1=$(wsize)
wait_captured "$L1" 30 || { echo "e2e: FAIL — capture stalled" >&2; exit 1; }
R1=$(regime_rms "$(wsize)")
[ "$(python3 -c "print(1 if $R1 > 1 else 0)")" = "1" ] || {
    echo "e2e: FAIL — captured audio silent while episode should play" >&2
    exit 1
}
vol_diag "podcasts2 gain 0: rms $R1"
e2e_screenshot 01-baseline

# --- leg 1: podcasts2 slider to -5 --------------------------------------------
e2e_tap_text "dB"
sleep 2
adb_e shell uiautomator dump /data/local/tmp/u05.xml >/dev/null 2>&1
adb_e shell cat /data/local/tmp/u05.xml > /tmp/u05.xml 2>/dev/null
read SX SY EX EY <<< "$(python3 - <<'PY'
import re
txt = open("/tmp/u05.xml", errors="replace").read()
m = re.search(r'class="android.widget.SeekBar"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', txt)
if not m: raise SystemExit("no seekbar")
left, top, right, bot = map(int, m.groups())
print(left + int((right-left)*0.4), (top+bot)//2)
PY
)"
[ -n "$SX" ] || { echo "e2e: FAIL — no preamp slider found" >&2; exit 1; }
adb_e shell input tap "$SX" "$SY"
sleep 2
adb_e shell uiautomator dump /data/local/tmp/u05.xml >/dev/null 2>&1
DIALED=$(adb_e shell cat /data/local/tmp/u05.xml 2>/dev/null | python3 -c "
import re, sys
txt = sys.stdin.read()
m = re.search(r'Preamp (-?\d+) dB', txt)
print(m.group(1) if m else 'none')")
[ "$DIALED" != "none" ] || { echo "e2e: FAIL — preamp label not found after tap" >&2; exit 1; }
vol_diag "podcasts2 slider dialed: $DIALED dB"
okd=$(python3 -c "print(1 if abs($DIALED + 5) <= 1.5 else 0)")
[ "$okd" = "1" ] || { echo "e2e: FAIL — wanted -5, slider landed at $DIALED" >&2; exit 1; }
L2=$(wsize)
wait_captured "$L2" 30 || { echo "e2e: FAIL — capture stalled" >&2; exit 1; }
R2=$(regime_rms "$(wsize)")
D_P2=$(python3 -c "print(f'{20 * __import__(\"math\").log10($R1 / $R2):.2f}')")
vol_diag "podcasts2 at ${DIALED} dB: rms $R2 (delta ${D_P2} dB)"
e2e_screenshot 02-podcasts2-minus5

# --- restore podcasts2 to 0 (label-driven; slider taps are imprecise) --------
restore_to_zero() {
  for try in 1 2 3 4 5; do
    adb_e shell uiautomator dump /data/local/tmp/u05.xml >/dev/null 2>&1
    V=$(adb_e shell cat /data/local/tmp/u05.xml 2>/dev/null | python3 -c "
import re, sys
m = re.search(r'Preamp (-?\\d+) dB', sys.stdin.read())
print(m.group(1) if m else 'none')")
    [ "$V" = "0" ] && return 0
    read SX SY EX EY <<< "$(python3 - <<'PY'
import re
txt = open("/tmp/u05.xml", errors="replace").read()
m = re.search(r'class="android.widget.SeekBar"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', txt)
left, top, right, bot = map(int, m.groups())
print(left + (right-left)//2, (top+bot)//2)
PY
)"
    adb_e shell input tap "$SX" "$SY"
    sleep 3
  done
  return 1
}
restore_to_zero || { echo "e2e: FAIL — could not restore podcasts2 slider to 0" >&2; exit 1; }
L3=$(wsize)
wait_captured "$L3" 30 || { echo "e2e: FAIL — capture stalled" >&2; exit 1; }
R3=$(regime_rms "$(wsize)")
BACK=$(python3 -c "print(f'{abs(20 * __import__(\"math\").log10($R1 / $R3)):.2f}')")
vol_diag "podcasts2 back at 0: rms $R3 (|delta| ${BACK} dB)"
okb=$(python3 -c "print(1 if float('$BACK') <= 2.0 else 0)")
[ "$okb" = "1" ] || { echo "e2e: FAIL — resetting podcasts2 to 0 did not restore loudness (|delta| ${BACK} dB)" >&2; exit 1; }

# --- leg 2: audio_preamp at -5 --------------------------------------------------
adb_e install -r "$SIBLING_APK" >/dev/null
adb_e shell pm clear "$PREPKG" >/dev/null
adb_e shell pm grant "$PREPKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am start -n "$PREPKG/.MainActivity" >/dev/null
sleep 3
e2e_tap_text "preamp toggle"
e2e_wait_text "active" 20
for i in $(seq 10); do e2e_tap_text "preamp minus"; sleep 0.2; done
e2e_wait_text "-5.0 dB" 10
L4=$(wsize)
wait_captured "$L4" 30 || { echo "e2e: FAIL — capture stalled" >&2; exit 1; }
R4=$(regime_rms "$(wsize)")
D_PRE=$(python3 -c "print(f'{20 * __import__(\"math\").log10($R3 / $R4):.2f}')")
vol_diag "audio_preamp at -5 dB: rms $R4 (delta ${D_PRE} dB)"
e2e_screenshot 03-preamp-minus5

# --- equivalence ------------------------------------------------------------------
DIFF=$(python3 -c "import sys; print(f'{abs(float(sys.argv[1]) - float(sys.argv[2])):.2f}')" "$D_P2" "$D_PRE")
okq=$(python3 -c "print(1 if float('$DIFF') <= 1.5 else 0)")
[ "$okq" = "1" ] || {
    echo "e2e: FAIL — scaling mismatch: podcasts2 ${D_P2} dB vs audio_preamp ${D_PRE} dB at the same -5 dial (diff ${DIFF} dB > 1.5)" >&2
    exit 1
}

# cleanup
e2e_tap_text "preamp toggle"
e2e_wait_text "Off" 15
e2e_screenshot 04-off
vol_diag "PASS — podcasts2 ${D_P2} dB vs audio_preamp ${D_PRE} dB at -5 (diff ${DIFF} dB): SAME SCALING"
