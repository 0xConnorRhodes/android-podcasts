#!/usr/bin/env bash
# podcasts: background playback survives a transient focus pause — the
# 2026-12-31 defect (Pixel 8a): every pause left the foreground state
# (STOP_FOREGROUND_DETACH), so the focus-gain resume re-entered the
# foreground from the background and Android 12+ refused the promotion
# (playback_foreground_refused); the process dropped to cached and the
# cached-app freezer suspended it mid-audio until the app was foregrounded.
#
# The fix: a focus pause holds the foreground state (FocusPause is armed —
# the resume is ours to fire), so the gain resume never promotes anything.
# This scenario exercises the exact flow on the e2etest build, screen off:
#
#   1  seed one long episode, play, screen off — playing in the background
#   2  a 15 s transient focus claim (the app's own probe, like an
#      assistant / notification sound): paused_transient_loss, then
#      resumed_focus_gain on the release — playback must continue in the
#      background with NO playback_foreground_refused and NO
#      playback_suspend, the service-foreground flag true (the app's own,
#      cross-checked against the platform's service record), and the
#      playhead advancing after the resume
#   3  the 21:32 shape, longer: a 40 s transient hold, released from the
#      probe — same assertions (v356's refused path froze at 16.5 s here)
#   4  a user pause still detaches the service (foreground gone, flag
#      false) and a play press from the session (external controller, the
#      exempt notification/media-button path) resumes it foregrounded
#
# A REAL-DEVICE/AVD scenario on the e2etest build type (own applicationId,
# test-only command receiver and focus probe):
#
#   ANDROID_SERIAL=<serial> E2E_OUT=<dir> E2E_PKG=<pkg>.e2etest \
#       bash scripts/android-e2e/podcasts/94-foreground-focus-hold.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }
PKG="${E2E_PKG:?}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FIXTURE="$HERE/transition-fixture.py"
PORT=5998
ACTION="com.connor.podcasts.e2e.COMMAND"
SYNC_DB="podcasts-sync-test"
FX="$E2E_OUT/fixture"
mkdir -p "$FX"

case "$PKG" in
    *.e2etest) ;;
    *) echo "e2e: FAIL - $PKG is not the e2etest build type (run with --build-type e2etest)" >&2; exit 1 ;;
esac
cmd() { adb_e shell am broadcast -W -n "$PKG/com.connor.podcasts.e2e.E2eReceiver" -a "$ACTION" "$@" >/dev/null 2>&1 || true; }
state() { cmd --es cmd state; sleep 0.3; adb_e shell run-as "$PKG" cat files/e2e/state.json 2>/dev/null | tr -d '\r'; }
cmd --es cmd state
sleep 2
state | grep -q '"session"' || {
    echo "e2e: FAIL - the e2e command receiver did not answer in $PKG" >&2
    adb_e logcat -d -s E2eReceiver:* AndroidRuntime:E | tail -20 >&2
    exit 1
}

STAY_ON_WAS="$(adb_e shell settings get global stay_on_while_plugged_in | tr -d '\r')"
TIMEOUT_WAS="$(adb_e shell settings get system screen_off_timeout | tr -d '\r')"
SYNC_KILL_WAS="$(adb_e shell settings get global podcasts_disable_sync 2>/dev/null | tr -d '\r')"
VOL_WAS="$(adb_e shell cmd media_session volume --stream 3 --get 2>/dev/null | tr -d '\r' | grep -oE 'volume is [0-9]+' | grep -oE '[0-9]+' | head -1)"
FX_PID=""
MONITOR_PID=""
LOGCAT_PID=""
TEL_PID=""
cleanup() {
    adb_e shell dumpsys deviceidle whitelist -"$PKG" >/dev/null 2>&1 || true
    [ -n "$LOGCAT_PID" ] && kill "$LOGCAT_PID" 2>/dev/null
    [ -n "$MONITOR_PID" ] && kill "$MONITOR_PID" 2>/dev/null
    [ -n "$TEL_PID" ] && kill "$TEL_PID" 2>/dev/null
    [ -n "$FX_PID" ] && kill "$FX_PID" 2>/dev/null
    adb_e reverse --remove "tcp:$PORT" >/dev/null 2>&1 || true
    adb_e shell settings put global stay_on_while_plugged_in "${STAY_ON_WAS:-0}" >/dev/null 2>&1 || true
    adb_e shell settings put system screen_off_timeout "${TIMEOUT_WAS:-30000}" >/dev/null 2>&1 || true
    case "$SYNC_KILL_WAS" in
        null|"") adb_e shell settings delete global podcasts_disable_sync >/dev/null 2>&1 || true ;;
        *) adb_e shell settings put global podcasts_disable_sync "$SYNC_KILL_WAS" >/dev/null 2>&1 || true ;;
    esac
    [ -n "$VOL_WAS" ] && adb_e shell cmd media_session volume --stream 3 --set "$VOL_WAS" >/dev/null 2>&1 || true
    adb_e shell input keyevent 224 >/dev/null 2>&1 || true
}
trap cleanup EXIT
trap 'exit 130' INT TERM
trap 'echo "scenario: aborted at line $LINENO (status $?)" >&2' ERR

fx() { python3 "$FIXTURE" "$@"; }
jget() {
    python3 -c '
import json, sys
try:
    d = json.load(sys.stdin)
except Exception:
    print(""); sys.exit(0)
for k in sys.argv[1:]:
    d = d.get(k) if isinstance(d, dict) else None
    if d is None: break
print("" if d is None else json.dumps(d))
' "${@:2}"
}
sess_dump() { adb_e shell dumpsys media_session 2>/dev/null | tr -d '\r'; }
sess_state() {
    local d line
    d="$(sess_dump)" || true
    line="$(printf '%s\n' "$d" | grep -m1 "state=PlaybackState")" || true
    printf '%s\n' "$line" | sed -E 's/.*state=([A-Z_]+\([0-9]\)).*/\1/'
}
sess_pos() {
    printf '%s\n' "$(sess_dump)" | grep -m1 "state=PlaybackState" | sed -E 's/.*position=([0-9]+).*/\1/'
}
wait_state_json() {
    local expr="$1" timeout="$2" label="$3" t=0 s
    while [ "$t" -lt "$timeout" ]; do
        s="$(state)"
        if printf '%s' "$s" | python3 -c "import json,sys; d=json.load(sys.stdin); sys.exit(0 if ($expr) else 1)" 2>/dev/null; then
            note "$label after ${t}s"
            return 0
        fi
        sleep 2; t=$((t + 2))
    done
    echo "e2e: FAIL - $label: not reached within ${timeout}s (last: $(printf '%s' "$s" | head -c 300))" >&2
    return 1
}
wait_tel() {
    local type="$1" count="$2" timeout="$3"; shift 3
    local args=() kv
    for kv in "$@"; do args+=(--field "$kv"); done
    fx wait-telemetry "$FX" --type "$type" --count "$count" --timeout "$timeout" --since "$SINCE" "${args[@]}" > /dev/null
}
wait_tel_since() { # SINCE TYPE TIMEOUT_S [FIELD k=v ...] — one event after SINCE
    local since="$1" type="$2" timeout="$3"; shift 3
    local args=() kv
    for kv in "$@"; do args+=(--field "$kv"); done
    fx wait-telemetry "$FX" --type "$type" --count 1 --timeout "$timeout" --since "$since" "${args[@]}" > /dev/null
}
tel_count() { # TYPE [SINCE]
    fx telemetry "$FX" --since "${2:-$SINCE}" --types "$1" | wc -l
}
# The playhead must advance ADV_MS within WAIT_S of RESUME: the freezer's
# silence is what made the 2026-12-31 stop invisible until foregrounding.
advance_ok() { # ADV_MS WAIT_S LABEL
    local adv="$1" wait="$2" label="$3" p0 t=0 p1 delta
    p0=$(sess_pos)
    while [ "$t" -lt "$wait" ]; do
        sleep 2; t=$((t + 2))
        p1=$(sess_pos)
        delta=$((p1 - p0))
        if [ "$delta" -ge "$adv" ]; then
            note "$label: playhead +${delta}ms in ${t}s"
            return 0
        fi
    done
    echo "e2e: FAIL - $label: playhead moved only ${delta}ms in ${wait}s (state=$(sess_state) pos=$p1)" >&2
    return 1
}
# The platform's own record of the service's foreground state (the truth
# the app's flag must agree with).
service_record() {
    adb_e shell dumpsys activity services "$PKG" 2>/dev/null | tr -d '\r'
}
record_is_foreground() { # -> 0 if the platform shows the playback service foreground
    service_record | grep -qE "isForeground=true|foregroundServiceType=(mediaPlayback|1)"
}

utc_now() { date -u +%FT%T; }
LEGS="$E2E_OUT/legs.txt"; : > "$LEGS"
leg_ok() { echo "PASS $1 — $2" | tee -a "$LEGS" >&2; }
leg_fail() { echo "FAIL $1 — $2" | tee -a "$LEGS" >&2; }

note "device: $(adb_e shell getprop ro.product.model | tr -d '\r'), Android $(adb_e shell getprop ro.build.version.release | tr -d '\r')"
adb_e shell settings put global stay_on_while_plugged_in 0
adb_e shell settings put system screen_off_timeout 900000
adb_e shell settings put global podcasts_disable_sync 1   # this scenario is playback-only
adb_e shell input keyevent 224 >/dev/null 2>&1
adb_e shell wm dismiss-keyguard >/dev/null 2>&1 || true
adb_e shell cmd media_session volume --stream 3 --set 0 >/dev/null
adb_e shell am set-standby-bucket "$PKG" active >/dev/null 2>&1 || true
adb_e shell am set-inactive "$PKG" false >/dev/null 2>&1 || true
adb_e shell dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1 || true

# ---- 0: fixture (one long episode; sync db exists only so diagnostics live)
python3 "$FIXTURE" serve "$FX" --port "$PORT" --episodes 1 --episode-sec 360 --sync-db "$SYNC_DB" > "$E2E_OUT/fixture.log" 2>&1 &
FX_PID=$!
for _ in $(seq 1 60); do
    curl -sf "http://127.0.0.1:$PORT/health" >/dev/null 2>&1 && break
    sleep 1
done
curl -sf "http://127.0.0.1:$PORT/health" >/dev/null || { echo "e2e: FAIL - fixture server did not come up (fixture.log)" >&2; exit 1; }
adb_e reverse "tcp:$PORT" "tcp:$PORT"

# ---- 1: seed, play, screen off ---------------------------------------------
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
sleep 2
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
sleep 3
# Sync is disabled (kill switch above); configure only turns diagnostics on,
# which is what streams the app's telemetry into the fixture.
cmd --es cmd configure --es url "http://127.0.0.1:$PORT" --es db "$SYNC_DB" --es user e2e --es password e2e-password
sleep 1
TEL_PID=$(e2e_telemetry_stream_start "$FX" "$PKG")
cmd --es cmd seed --es feedUrl "http://127.0.0.1:$PORT/fixture/feed.xml" --es title "'E2E Foreground Fixture'" --ei count 1
wait_state_json "d.get('subs') == 1 and len(d.get('queue') or []) == 1" 60 "seeded library + queue" || {
    leg_fail 1 "seed: $(state | head -c 300)"; exit 1; }

SINCE="$(utc_now)"
cmd --es cmd play --ei index 0
wait_state_json "d.get('isPlaying') == True" 30 "episode playing" || {
    leg_fail 1 "play did not start: $(state | head -c 300)"; exit 1; }
adb_e shell input keyevent 223       # SLEEP
sleep 4
if [ "$(sess_state)" != "PLAYING(3)" ]; then
    leg_fail 1 "playback not playing with the screen off (state=$(sess_state))"; exit 1
fi
leg_ok 1 "playing e2e-fg-1 in the background, screen off"

(
    while true; do
        echo "$(date -u +%T) $(sess_dump | grep -m1 'state=PlaybackState' | sed -E 's/^ *//') | focus stack: $(adb_e shell dumpsys audio 2>/dev/null | sed -n '/Audio Focus stack entries/,/^$/p' | tail -n +2 | sed -E 's/^ *//' | cut -c1-110 | tr '\n' ';' | tr -d '\r')"
        sleep 2
    done
) > "$E2E_OUT/monitor.log" 2>&1 &
MONITOR_PID=$!
adb_e logcat -v threadtime -T 1 > "$E2E_OUT/logcat.txt" 2>&1 &
LOGCAT_PID=$!

# ---- 2: the 2026-12-31 21:32 flow — 15 s assistant-style hold ---------------
T2="$(utc_now)"
cmd --es cmd focus --el holdMs 15000
wait_tel playback_focus 1 20 decision=paused_transient_loss || leg_fail 2 "no paused_transient_loss within 20 s of the probe"
FW="$(state | jget - serviceForeground)"
if [ "$FW" = "true" ]; then
    leg_ok 2a "the flag reads foreground DURING the focus pause (the hold)"
else
    leg_fail 2a "the flag dropped during the focus pause: serviceForeground=$FW"
fi
wait_tel playback_focus 1 40 decision=resumed_focus_gain || leg_fail 2 "no gain resume after the probe release"
sleep 2
if [ "$(sess_state)" = "PLAYING(3)" ]; then
    leg_ok 2b "resumed to PLAYING(3) in the background"
else
    leg_fail 2b "post-resume state=$(sess_state)"
fi
if record_is_foreground; then
    leg_ok 2c "the platform's service record shows the playback service foreground"
else
    leg_fail 2c "the platform does not show the playback service foreground"
fi
service_record > "$E2E_OUT/service-record.txt" 2>/dev/null || true
SF="$(state | jget - serviceForeground)"
PW="$(state | jget - playWhenReady)"
if [ "$SF" = "true" ] && [ "$PW" = "true" ]; then
    leg_ok 2d "the app flag agrees with the platform (serviceForeground=true, playWhenReady=true)"
else
    leg_fail 2d "flag/platform mismatch: serviceForeground=$SF playWhenReady=$PW"
fi
R2="$(tel_count playback_foreground_refused)"; S2="$(tel_count playback_suspend)"
if [ "$R2" = "0" ] && [ "$S2" = "0" ]; then
    leg_ok 2e "no playback_foreground_refused, no playback_suspend through the 15 s hold"
else
    leg_fail 2e "the 2026-12-31 defect shape: refused=$R2 suspend=$S2 through the 15 s hold"
fi
advance_ok 6000 20 "post-resume playback advances" || leg_fail 2f "post-resume advance"

# ---- 3: the 21:32 freeze shape — a 40 s hold (v356 froze at 16.5 s) --------
T3="$(utc_now)"
cmd --es cmd focus --el holdMs 40000
wait_tel playback_focus 2 20 decision=paused_transient_loss || leg_fail 3 "probe: no transient loss"
sleep 10   # mid-hold, past v356's 16.5 s freeze point
FW="$(state | jget - serviceForeground)"
R3M="$(tel_count playback_foreground_refused)"; S3M="$(tel_count playback_suspend)"
if [ "$FW" = "true" ] && [ "$R3M" = "0" ] && [ "$S3M" = "0" ]; then
    leg_ok 3a "past the v356 freeze point mid-hold: foreground held, no refusal, no suspension"
else
    leg_fail 3a "mid-hold: serviceForeground=$FW refused=$R3M suspend=$S3M"
fi
cmd --es cmd focus_release
wait_tel playback_focus 2 40 decision=resumed_focus_gain || leg_fail 3 "release: no gain resume"
sleep 2
if [ "$(sess_state)" = "PLAYING(3)" ]; then
    leg_ok 3b "resumed to PLAYING(3) after the 40 s hold"
else
    leg_fail 3b "post-release state=$(sess_state)"
fi
R3="$(tel_count playback_foreground_refused)"; S3="$(tel_count playback_suspend)"
if [ "$R3" = "0" ] && [ "$S3" = "0" ]; then
    leg_ok 3c "no playback_foreground_refused, no playback_suspend through the 40 s hold"
else
    leg_fail 3c "the 2026-12-31 defect shape: refused=$R3 suspend=$S3 through the 40 s hold"
fi
advance_ok 6000 20 "post-release playback advances" || leg_fail 3d "post-release advance"

# ---- 4: a user pause still detaches; an external play resumes it ------------
T4="$(utc_now)"
cmd --es cmd pause_app
wait_tel_since "$T4" play_when_ready 15 playWhenReady=false >/dev/null || leg_fail 4 "no user pause event"
sleep 2
FW="$(state | jget - serviceForeground)"
if [ "$FW" = "false" ]; then
    leg_ok 4a "a user pause leaves the foreground state (flag false)"
else
    leg_fail 4a "the user pause kept the foreground flag true"
fi
adb_e shell cmd media_session dispatch play >/dev/null   # external controller, the exempt path
wait_state_json "d.get('playWhenReady') == True" 20 "external play resumed" || leg_fail 4b "external play did not resume"
sleep 2
FW="$(state | jget - serviceForeground)"
if [ "$FW" = "true" ]; then
    leg_ok 4b "the resumed play re-entered the foreground (flag true)"
else
    leg_fail 4b "after the external resume serviceForeground=$FW"
fi
R4="$(tel_count playback_foreground_refused)"; S4="$(tel_count playback_suspend)"
if [ "$R4" = "0" ] && [ "$S4" = "0" ]; then
    leg_ok 4c "no refusals, no suspensions across the whole run"
else
    leg_fail 4c "refused=$R4 suspend=$S4 across the run"
fi

# ---- evidence + restore ------------------------------------------------------
fx telemetry "$FX" --since "$SINCE" > "$E2E_OUT/telemetry-excerpt.txt"
kill "$MONITOR_PID" 2>/dev/null; MONITOR_PID=""
adb_e shell input keyevent 224 >/dev/null 2>&1
sleep 2
adb_e shell wm dismiss-keyguard >/dev/null 2>&1 || true
sleep 2
e2e_screenshot 99-end || true

if grep -q '^FAIL' "$LEGS"; then
    echo "e2e: FAIL - $(grep -c '^FAIL' "$LEGS") leg(s) failed:" >&2
    grep '^FAIL' "$LEGS" >&2
    exit 1
fi
note "passed (evidence: $E2E_OUT/telemetry-excerpt.txt, monitor.log, service-record.txt)"
