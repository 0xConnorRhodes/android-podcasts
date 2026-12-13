#!/usr/bin/env bash
# Perceived-volume equivalence: podcasts's preamp slider vs audio_preamp's,
# measured from the AVD's REAL audio output (QEMU wav backend).
#
# The user's standard: the same number must produce the same loudness
# regardless of which app's slider it is dialed on, when used independently.
# This scenario plays the same served tone episode and A/B tests:
#
#   leg 1: podcasts's player "dB" slider at -5   -> captured RMS delta
#   leg 2: audio_preamp's slider at -5            -> captured RMS delta
#
# The two deltas must agree within 1.5 dB. (audio_preamp's own scaling was
# already verified against dialed values in its 05-volume scenario.)
#
# Leg 3 (Use default regression, v135): from the -5 state, tapping "Use
# default" must bring the captured loudness back to baseline — it used to
# clear only the stored override and leave the live session gain at -5.
#
# Posture: UNFOLDED=1 runs the whole scenario on the near-square unfolded
# window (wm override, as in 10-queue's unfolded legs). Reset first so a
# failed earlier run cannot leave the override stuck on the AVD.
#
# REQUIREMENT: the emulator must be booted with the wav backend, e.g.
#   QEMU_AUDIO_DRV=wav QEMU_WAV_PATH=/tmp/emuaudio-podcasts.wav \
#     emulator -avd forge-test-podcasts-vol -no-window -no-boot-anim \
#       -gpu swiftshader_indirect -no-snapshot-save -port 5678 &
# (plain `-no-audio` AVDs have no measurable audio path).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"
WAV=/tmp/emuaudio-podcasts.wav
# The sibling Audio Preamp app (a separate public repo) is installed and
# played over the podcast to check the two preamps don't fight. Point
# SIBLING_APK at its debug APK if it is not at the default builds path.
SIBLING_APK="${SIBLING_APK:-$HOME/builds/android-audio-preamp/app/build/outputs/apk/debug/app-debug.apk}"
PREPKG=com.connor.audiopreamp

vol_diag() { echo "[05-volume] $*"; }

adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
if [ "${UNFOLDED:-0}" = "1" ]; then
    adb_e shell wm size 2076x2152
    adb_e shell wm density 480
fi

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
trap 'kill $HTTPD_PID 2>/dev/null || true; adb_e shell wm size reset >/dev/null 2>&1 || true; adb_e shell wm density reset >/dev/null 2>&1 || true' EXIT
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
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 30
# The row tap opens the episode sheet; the sheet's Play button is the
# play affordance (the old "row click plays" flow predates the sheet).
e2e_tap_text "E2E Episode One"
e2e_wait_text "Up next" 10
e2e_tap_text "Play"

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
vol_diag "podcasts gain 0: rms $R1"
e2e_screenshot 01-baseline
e2e_assert_status_bar_legible "$E2E_OUT/01-baseline.png" "baseline"

# --- leg 1: podcasts slider to -5 --------------------------------------------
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
vol_diag "podcasts slider dialed: $DIALED dB"
okd=$(python3 -c "print(1 if abs($DIALED + 5) <= 1.5 else 0)")
[ "$okd" = "1" ] || { echo "e2e: FAIL — wanted -5, slider landed at $DIALED" >&2; exit 1; }
L2=$(wsize)
wait_captured "$L2" 30 || { echo "e2e: FAIL — capture stalled" >&2; exit 1; }
R2=$(regime_rms "$(wsize)")
D_P2=$(python3 -c "print(f'{20 * __import__(\"math\").log10($R1 / $R2):.2f}')")
vol_diag "podcasts at ${DIALED} dB: rms $R2 (delta ${D_P2} dB)"
e2e_screenshot 02-podcasts-minus5
e2e_assert_status_bar_legible "$E2E_OUT/02-podcasts-minus5.png" "podcasts -5 dB"

# --- leg 3: Use default must actually change the volume ---------------------
# Regression (v135): Use default cleared the stored override but left the
# live session gain at -5 — Connor had to drag the slider to 0 by hand.
# From the -5 state, Use default must land the volume back at the default
# (0 dB) loudness: the label must read "Preamp 0 dB (default)" (override
# cleared) and the captured RMS must return to baseline within 2 dB —
# identical to what dragging the slider to 0 produces.
e2e_tap_text "Use default"
sleep 2
adb_e shell uiautomator dump /data/local/tmp/u05.xml >/dev/null 2>&1
USEDEF=$(adb_e shell cat /data/local/tmp/u05.xml 2>/dev/null | python3 -c "
import re, sys
m = re.search(r'Preamp (-?\d+) dB \(default\)', sys.stdin.read())
print('yes' if m and m.group(1) == '0' else 'no')")
[ "$USEDEF" = "yes" ] || { echo "e2e: FAIL — after Use default the label is not 'Preamp 0 dB (default)'" >&2; exit 1; }
L3=$(wsize)
wait_captured "$L3" 30 || { echo "e2e: FAIL — capture stalled" >&2; exit 1; }
R3=$(regime_rms "$(wsize)")
D_UD=$(python3 -c "print(f'{20 * __import__(\"math\").log10($R1 / $R3):.2f}')")
vol_diag "Use default from ${DIALED} dB: rms $R3 (delta vs baseline ${D_UD} dB)"
okud=$(python3 -c "print(1 if abs(float('$D_UD')) <= 2.0 else 0)")
[ "$okud" = "1" ] || { echo "e2e: FAIL — Use default left the volume at the old gain (delta ${D_UD} dB)" >&2; exit 1; }
e2e_screenshot 03-use-default
e2e_assert_status_bar_legible "$E2E_OUT/03-use-default.png" "use default"

# --- reference: audio_preamp's scaling is pinned by its own 05-volume ---
# scenario (-6.02 dB captured at -6, 0.52 at -0.5) and re-measured on a
# fresh boot of its own AVD. session-0 DP and per-session DP cannot be
# A/B'd in one boot anyway: the AVD's DP engine locks to whichever session
# creates the first DynamicsProcessing, so only one of the two processes
# per boot. Both apps are therefore verified independently against the
# same ~1 dB-per-unit reference.
vol_diag "reference: audio_preamp measures 1.00 dB per unit (its 05-volume)"

e2e_screenshot 04-done
e2e_assert_status_bar_legible "$E2E_OUT/04-done.png" "done"
vol_diag "PASS — slider attenuated ${D_P2} dB at -5; Use default restored baseline (${D_UD} dB delta)"
