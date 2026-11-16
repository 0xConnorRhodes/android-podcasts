#!/usr/bin/env bash
# podcasts: background playback must survive third-party audio-focus claims
# that hold focus silently (2026-11-16 background-stop root cause).
#
# Evidence chain (podcasts-telemetry, Pixel 9 Pro Fold, 2026-11-16):
# 07:52:41 CST play_when_ready false USER_REQUEST + playback_focus
# paused_transient_loss otherActive=1 (nobody else audible), then NOTHING
# for 76.7 s — no gain callback, no noisy event, no state change, no
# suppression — until Connor foregrounded the app and pressed play
# (USER_REQUEST play, no focus event = granted path). The v82 controller
# pauses on any focus loss and resumes ONLY on the system's gain callback;
# a holder that takes focus and never abandons keeps playback dead for as
# long as it likes. Same signature every morning stop that day (07:27,
# 07:40, 07:43:50, 07:44:44, 07:45:04 — those holders did abandon, and the
# gain path resumed on its own, in 135 ms-119 s).
#
# Replication (this scenario, emulator): a probe app requests
# AUDIOFOCUS_GAIN_TRANSIENT and holds it while playing nothing.
#
#   LEG A  short holder (abandons after 8 s): pause, then auto-resume on
#          the gain callback — the v82 path, must never regress.
#   LEG B  silent leak (never abandons): pause, still paused at +55 s
#          (no early resume), resumed WITHOUT any interaction by +95 s —
#          the stall watchdog (60 s silent hold, mic-free, nobody-audible
#          double-check, then re-request focus). This is the leg that
#          fails on the pre-fix build.
#   LEG C  audible holder (loops a tone): pause and STAY paused while the
#          tone plays (must never talk over actual audio), resume when it
#          releases.
#   LEG D  mic holder (AudioRecord up — the dictation replica): pause and
#          STAY paused while the mic is up (v74's resume-over-dictation
#          must stay impossible), resume when it releases.
#
# All legs run with the app backgrounded and the screen off (Connor's
# condition). Asserts read dumpsys media_session PlaybackState, which
# works with the screen off. Posture: this scenario runs as-is on the
# phone AVD and via --device-class fold for the fold posture.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
PROBE_PKG="com.e2e.focusprobe"
PORT=8126
STALL_ASSERT_PAUSED_STILL_AT=55   # s after leg-B probe start
STALL_RESUME_BY=95                # s after leg-B probe start
HOLD_ASSERT_STILL_PAUSED_AT=70    # s after leg-C/D probe start
trap 'adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true' EXIT

adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

# --- probe: build + install (host SDK tools; source checked in) -------------
SDK="${ANDROID_HOME:?ANDROID_HOME must be set}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
PLAT="$SDK/platforms/android-35/android.jar"
PROBE_SRC="$(dirname "${BASH_SOURCE[0]}")/focusprobe-src"
WORK="$(mktemp -d)"
mkdir -p "$WORK/out/classes" "$WORK/gen"
"$BT/aapt2" compile --dir "$PROBE_SRC/res" -o "$WORK/res.zip" >/dev/null
"$BT/aapt2" link -o "$WORK/base.apk" -I "$PLAT" \
    --manifest "$PROBE_SRC/AndroidManifest.xml" "$WORK/res.zip" \
    --java "$WORK/gen" --auto-add-overlay
find "$PROBE_SRC/java" "$WORK/gen" -name '*.java' > "$WORK/sources.txt"
javac --release 11 -cp "$PLAT" -d "$WORK/out/classes" @"$WORK/sources.txt" >/dev/null
"$BT/d8" --release --min-api 26 --lib "$PLAT" --output "$WORK/out/" \
    $(find "$WORK/out/classes" -name '*.class') >/dev/null
cp "$WORK/base.apk" "$WORK/out/probe.apk"
(cd "$WORK/out" && zip -q probe.apk classes.dex)
"$BT/zipalign" -f 4 "$WORK/out/probe.apk" "$WORK/probe-aligned.apk" >/dev/null
KS="$HOME/.android/debug.keystore"
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -alias androiddebugkey \
    -storepass android -keypass android -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android \
    --ks-key-alias androiddebugkey --out "$WORK/probe-signed.apk" \
    "$WORK/probe-aligned.apk" >/dev/null 2>&1
adb_e install -r -g "$WORK/probe-signed.apk" >/dev/null
note "probe installed"

# --- fixture: one long episode (360 s — must outlast every leg) -------------
FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>Focus Show</title>
  <item>
    <title>Focus Episode</title>
    <guid>fx-1</guid>
    <itunes:duration>360</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/long.wav" type="audio/wav" length="31752000"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/long.wav" <<'EOF'
import wave, math, struct, sys
w = wave.open(sys.argv[1], "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 10):
    frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * 520 * i / 44100)))
block = bytes(frames)
for _ in range(36):
    w.writeframes(block)
w.close()
EOF
python3 -m http.server $PORT --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true; adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true' EXIT
adb_e reverse tcp:$PORT tcp:$PORT

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

# The fold AVD's IME occasionally drops the last typed character; instead
# of micro-repairing the field, retry the whole add (Subscribe validates:
# the episode list only appears on a successful fetch).
add_feed_ok=0
for attempt in 1 2 3; do
    if [ "$attempt" -gt 1 ]; then
        if e2e_text_on_screen "Cancel"; then
            e2e_tap_text "Cancel"
            sleep 1
        fi
    fi
    e2e_tap_text "Add feed"
    e2e_wait_text "Paste an RSS feed URL" 15 || continue
    adb_e shell "input text 'http://127.0.0.1:$PORT/'"
    sleep 1
    adb_e shell "input text 'feed.xml'"
    sleep 1
    SUB_XY=$(e2e_node_center "Subscribe") || continue
    adb_e shell input tap $SUB_XY
    if e2e_wait_text "Focus Episode" 25; then
        add_feed_ok=1
        break
    fi
done
[ "$add_feed_ok" = 1 ] || {
    echo "e2e: FAIL - fixture feed could not be added in 3 attempts" >&2
    exit 1
}
note "fixture feed added (attempt $attempt)"

# play from the row's play icon, then background + screen off
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "Focus Episode" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
adb_e shell input keyevent 3        # HOME: app to background
sleep 2
adb_e shell input keyevent 26       # screen off (Connor's condition)
sleep 1

# --- session-state helpers (dumpsys works with the screen off) --------------
sess_state() {
    adb_e shell dumpsys media_session | grep -m1 "state=PlaybackState" |
        sed -E 's/.*state=([A-Z_]+\([0-9]\)).*/\1/'
}
wait_state() { # STATE TIMEOUT_S LABEL
    local want="$1" timeout="$2" label="$3" t=0 s
    while [ "$t" -lt "$timeout" ]; do
        s=$(sess_state)
        if [ "$s" = "$want" ]; then
            note "$label after ${t}s"
            return 0
        fi
        sleep 2; t=$((t + 2))
    done
    echo "e2e: FAIL - $label: never reached $want within ${timeout}s (last=$s)" >&2
    return 1
}
still_state() { # STATE AFTER_S LABEL
    local want="$1" after="$2" label="$3"
    sleep "$after"
    local s=$(sess_state)
    if [ "$s" != "$want" ]; then
        echo "e2e: FAIL - $label: expected still $want after ${after}s, got $s" >&2
        return 1
    fi
    note "$label still $want after ${after}s"
}
probe() { # ACTION [extras…] — the action MUST be explicit: without -a the
    # service's null action defaults to "hold", so a bare release command
    # would silently take focus again (seen on the runner, 2026-11-16).
    local action="$1"; shift
    adb_e shell am start-foreground-service \
        -n "$PROBE_PKG/.FocusHoldService" -a "$action" "$@" >/dev/null
}

e2e_screenshot 01-playing-before || true
if [ "$(sess_state)" != "PLAYING(3)" ]; then
    echo "e2e: FAIL - playback did not start (state=$(sess_state))" >&2
    exit 1
fi
note "episode playing in background, screen off"

# --- LEG A: short holder (abandons after 8 s) -------------------------------
probe hold --el abandon_after_ms 8000
wait_state "PAUSED(2)" 12 "leg A: paused by transient focus claim"
wait_state "PLAYING(3)" 25 "leg A: auto-resumed on the gain callback"

# --- LEG B: silent leak (never abandons) — THE BUG --------------------------
T0=$SECONDS
probe hold
wait_state "PAUSED(2)" 12 "leg B: paused by silent focus claim"
still_state "PAUSED(2)" $STALL_ASSERT_PAUSED_STILL_AT "leg B: no early resume"
wait_state "PLAYING(3)" $STALL_RESUME_BY "leg B: stall watchdog resumed without interaction"
note "leg B took $((SECONDS - T0))s from probe to resume"
# Clear the leak so leg C's claim reaches us from a clean stack (a second
# transient above a leaked one never propagates down to our GAIN entry).
probe release
sleep 2

# --- LEG C: audible holder (tone looping — must never talk over it) ---------
probe hold --ez audible true
wait_state "PAUSED(2)" 12 "leg C: paused by audible holder"
still_state "PAUSED(2)" $HOLD_ASSERT_STILL_PAUSED_AT "leg C: stayed paused while holder audible"
probe release
wait_state "PLAYING(3)" 25 "leg C: resumed after audible holder released"

# --- LEG D: mic holder (dictation replica — must never talk over it) --------
probe hold --ez mic true
wait_state "PAUSED(2)" 12 "leg D: paused by mic holder"
still_state "PAUSED(2)" $HOLD_ASSERT_STILL_PAUSED_AT "leg D: stayed paused while mic up"
probe release
wait_state "PLAYING(3)" 25 "leg D: resumed after dictation replica released"

# --- foreground sanity: screen on, manual control still works ---------------
adb_e shell input keyevent 224      # WAKEUP
adb_e shell wm dismiss-keyguard >/dev/null 2>&1 || true
sleep 2
# monkey-LAUNCHER: an am start on a backgrounded task can land behind the
# launcher after a long screen-off pause; the launcher intent surfaces it.
adb_e shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
if e2e_wait_text "Focus Episode" 25 || e2e_text_on_screen "Collapse"; then
    note "foreground: app UI up with the episode"
else
    echo "e2e: FAIL - foreground: app UI not visible" >&2
    exit 1
fi
e2e_screenshot 99-foreground-after || true

note "all legs passed"
