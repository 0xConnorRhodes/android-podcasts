#!/usr/bin/env bash
# podcasts: playback across an episode transition with the screen off, a
# transient audio-focus loss right after it, and slow/failing sync pushes —
# the conditions of the 2026-12-03 background stop (foldable phone,
# telemetry session bae1375f: episode 2 of The Weekly Loop loaded,
# played, then stopped at position 16287 and never resumed).
#
# A REAL-DEVICE scenario on the e2etest build type (own applicationId,
# test-only command receiver and focus probe; no emulator):
#
#   scripts/bin/android-e2e podcasts 89-transition-focus-stop \
#       --serial <adb serial> --build-type e2etest
#
# Everything the app can reach is loopback through `adb reverse`: the
# fixture server (transition-fixture.py, started here) serves the
# synthesized test library (N tone episodes of a known duration — a
# transition happens on demand, nothing real is ever played) and IS the
# sync database (an in-memory CouchDB-shaped store enforcing the doc-id
# contract) with latency/failures injected on cue. Sync is configured on
# the device through the test command receiver (the same SettingsStore
# setters the Settings UI's Save uses) before anything syncs. Diagnostics
# events land in the app's own events file on the device (local-only); a
# background streamer tails that file into OUT/telemetry.jsonl so the
# fixture's telemetry readers work unchanged. The device's stay-awake
# setting and media volume are saved, set for the run and restored in the
# exit trap; the screen is off from leg 1 on and `dumpsys media_session`
# (which works with the screen off) is the state source, sampled into
# monitor.log.
#
# Legs:
#   1  seed the test library + queue, start playback, screen off
#   2  first transition: END_OF_MEDIA_ITEM, the next episode auto-advances
#      and plays; no playWhenReady=false of any kind besides the item end
#   3  5 s after the transition: sync pushes slowed to 20 s and half failed,
#      a transient audio-focus claim (the app's own probe, like a second
#      media app) held 15 s — the focus policy (PlaybackFocusController)
#      pauses via playWhenReady (decision=paused_transient_loss), then the
#      gain resumes the SAME episode (decision=resumed_focus_gain)
#   4  during a 40 s transient loss another device's player:state (a
#      different current episode) is pulled in — the loaded episode must
#      NOT be replaced. This is the leg that failed before the
#      remoteAdoptDecision fix (the guard tested isPlaying, which a
#      transient loss and a buffering stall clear while playWhenReady stays
#      set). See $home_repo/apps/android/learnings/
#      transition-stop-pause-origin-and-remote-adopt.md.
#   5  a second transition still auto-advances under the slow-sync regime
#   7  a clip preview keeps running through a transient loss (the preview's
#      auto-stop used to pause playback for good on any tick that saw
#      isPlaying false, which a transient loss and a buffering stall clear),
#      and a preview that runs into the episode end does not leave its
#      restore seek on the next episode when the queue advances
#   6  attribution calibration — the evidence the incident analysis rests
#      on: a pause from an EXTERNAL controller (cmd media_session) and one
#      from the app's own controller (the e2e command) each produce a
#      play_when_ready event whose origin says which, and the final
#      sync_push_rollup lands AFTER the first and BEFORE the second (the
#      media3 controller-masking signature that identified the 17:20:24
#      pause as app-issued).
#
# Evidence lands in $E2E_OUT: telemetry-excerpt.txt (every event of the
# run, compact), pause-signatures.txt (leg 6), sync-injections.txt (what
# the fixture did to sync writes), requests.jsonl, monitor.log (session
# state + focus stack every 2 s), logcat.txt, legs.txt. A
# leg failure is recorded in legs.txt and the scenario goes on (one run =
# complete before/after evidence); the exit status is non-zero if any leg
# failed.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }
PKG="${E2E_PKG:?}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FIXTURE="$HERE/transition-fixture.py"
PORT=5999
EPISODES="${E2E_EPISODES:-5}"
EP_SEC="${E2E_EPISODE_SEC:-50}"
FX="$E2E_OUT/fixture"
ACTION="com.connor.podcasts.e2e.COMMAND"
SYNC_DB="podcasts-sync-test"
mkdir -p "$FX"

case "$PKG" in
    *.e2etest) ;;
    *) echo "e2e: FAIL - $PKG is not the e2etest build type (run with --build-type e2etest)" >&2; exit 1 ;;
esac
# The receiver has no intent filter (explicit components only), so it is
# not in dumpsys' resolver tables; a `state` command must answer instead.
cmd() { adb_e shell am broadcast -W -n "$PKG/com.connor.podcasts.e2e.E2eReceiver" -a "$ACTION" "$@" >/dev/null 2>&1 || true; }
# Every read re-queries: `state` is itself a command, so the file is never
# staler than the read. (The first device run polled a file last written
# by the `play` command itself — before playback became READY.)
state() { cmd --es cmd state; sleep 0.3; adb_e shell run-as "$PKG" cat files/e2e/state.json 2>/dev/null | tr -d '\r'; }
cmd --es cmd state
sleep 2
state | grep -q '"session"' || {
    echo "e2e: FAIL - the e2e command receiver did not answer in $PKG (src/e2etest is only in the e2etest build type; is it debuggable for run-as?)" >&2
    adb_e logcat -d -s E2eReceiver:* AndroidRuntime:E | tail -20 >&2
    exit 1
}

# ---- saved device state, restored on every exit path -----------------------
STAY_ON_WAS="$(adb_e shell settings get global stay_on_while_plugged_in | tr -d '\r')"
TIMEOUT_WAS="$(adb_e shell settings get system screen_off_timeout | tr -d '\r')"
# The emulator scenarios' sync kill switch is a global device setting; a
# device that ran them still has it, and this scenario IS about sync.
SYNC_KILL_WAS="$(adb_e shell settings get global podcasts_disable_sync 2>/dev/null | tr -d '\r')"
VOL_WAS="$(adb_e shell cmd media_session volume --stream 3 --get 2>/dev/null | tr -d '\r' | grep -oE 'volume is [0-9]+' | grep -oE '[0-9]+' | head -1)"
FX_PID=""
MONITOR_PID=""
LOGCAT_PID=""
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
    adb_e shell input keyevent 224 >/dev/null 2>&1 || true   # WAKEUP: leave the device usable
}
trap cleanup EXIT
trap 'exit 130' INT TERM
trap 'echo "scenario: aborted at line $LINENO (status $?)" >&2' ERR

# ---- helpers ---------------------------------------------------------------
fx() { python3 "$FIXTURE" "$@"; }
# Every command rewrites files/e2e/state.json (read back with run-as: the
# build is debuggable). `am broadcast -W` returns when the receiver is done
# or when the system's broadcast budget runs out; the scenario always polls
# state.json for the effect instead of trusting -W. String extras with
# spaces go pre-quoted for the device shell ("'two words'").
jget() { # JSON KEY [SUBKEY...] — the value as JSON (true / 3 / "x"), "" when absent
    # The program travels in -c, not a heredoc: a heredoc IS python's stdin,
    # which left nothing for json.load to read (and the piped state unread).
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
# dumpsys output is captured whole before grep -m1: a grep that exits at
# the first match SIGPIPEs the still-writing adb under `set -o pipefail`
# (the first full device run died with rc=141 that way).
sess_dump() { adb_e shell dumpsys media_session 2>/dev/null | tr -d '\r'; }
sess_state() {
    local d line
    d="$(sess_dump)" || true
    line="$(printf '%s\n' "$d" | grep -m1 "state=PlaybackState")" || true
    printf '%s\n' "$line" | sed -E 's/.*state=([A-Z_]+\([0-9]\)).*/\1/'
}
wait_state_json() { # PYTHON_EXPR(on the state dict) TIMEOUT_S LABEL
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
wait_tel() { # TYPE COUNT TIMEOUT_S [FIELD k=v ...] — since the run began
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
# play_when_ready events since SINCE that CHANGED playWhenReady to false.
false_pauses_since() { # SINCE — a JSON list of "time reason=... origin=..."
    python3 - "$FIXTURE" "$FX" "$1" <<'PY'
import json, subprocess, sys
fx, out, since = sys.argv[1:4]
rows = [json.loads(l) for l in subprocess.run(
    [sys.executable, fx, "telemetry", out, "--since", since, "--json", "--types", "play_when_ready"],
    capture_output=True, text=True).stdout.splitlines() if l.strip()]
print(json.dumps([f"{r['ts'][11:23]} reason={r['payload'].get('reason')} origin={r['payload'].get('origin')}"
                  for r in rows if r["payload"].get("valueChanged") and r["payload"].get("playWhenReady") is False]))
PY
}
utc_now() { date -u +%FT%T; }

LEGS="$E2E_OUT/legs.txt"; : > "$LEGS"
leg_ok() { echo "PASS $1 — $2" | tee -a "$LEGS" >&2; }
leg_fail() { echo "FAIL $1 — $2" | tee -a "$LEGS" >&2; }

# ---- 0: device + fixture ----------------------------------------------------
note "device: $(adb_e shell getprop ro.product.model | tr -d '\r'), Android $(adb_e shell getprop ro.build.version.release | tr -d '\r')"
# Dropping stay-on turns the screen off at once when the last real user
# activity is older than the timeout (a desk phone that stayed awake only
# because it was plugged in): wake it and give the run a timeout of its own.
adb_e shell settings put global stay_on_while_plugged_in 0
adb_e shell settings put system screen_off_timeout 900000
adb_e shell settings put global podcasts_disable_sync 0
adb_e shell input keyevent 224 >/dev/null 2>&1
adb_e shell wm dismiss-keyguard >/dev/null 2>&1 || true
adb_e shell cmd media_session volume --stream 3 --set 0 >/dev/null   # the test tones are loud; playback does not need to be
# An APK installed over adb and never tapped by a user sits in the app-idle
# bucket: the network is firewalled off once it leaves the top (blocked=
# APP_BACKGROUND), the app reads itself offline and never syncs. Lift that
# for the run (reverted in cleanup): this scenario is about playback + sync,
# not Doze.
adb_e shell am set-standby-bucket "$PKG" active >/dev/null 2>&1 || true
adb_e shell am set-inactive "$PKG" false >/dev/null 2>&1 || true
adb_e shell dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1 || true
fx write-control "$FX" delay_ms=0 fail_ratio=0.0 down=0 >/dev/null
python3 "$FIXTURE" serve "$FX" --port "$PORT" --episodes "$EPISODES" --episode-sec "$EP_SEC" --sync-db "$SYNC_DB" > "$E2E_OUT/fixture.log" 2>&1 &
FX_PID=$!
for _ in $(seq 1 60); do
    curl -sf "http://127.0.0.1:$PORT/health" >/dev/null 2>&1 && break
    sleep 1
done
curl -sf "http://127.0.0.1:$PORT/health" >/dev/null || { echo "e2e: FAIL - fixture server did not come up (fixture.log)" >&2; exit 1; }
adb_e reverse "tcp:$PORT" "tcp:$PORT"

# ---- 1: configure sync, seed, play, screen off ------------------------------
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
sleep 2
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
sleep 3
# Sync + diagnostics configured through the store (the receiver's
# 'configure' command — the same setters the Settings UI's Save uses),
# then the device-local events file streams to the run's telemetry.jsonl.
cmd --es cmd configure --es url "http://127.0.0.1:$PORT" --es db "$SYNC_DB" --es user e2e --es password e2e-password
sleep 1
TEL_PID=$(e2e_telemetry_stream_start "$FX" "$PKG")
cmd --es cmd seed --es feedUrl "http://127.0.0.1:$PORT/fixture/feed.xml" --es title "'E2E Transition Fixture'" --ei count "$EPISODES"
wait_state_json "d.get('subs') == 1 and len(d.get('queue') or []) == $EPISODES" 60 "seeded library + queue" || {
    leg_fail 1 "seed: $(state | head -c 300)"; exit 1; }

SINCE="$(utc_now)"
cmd --es cmd play --ei index 0
wait_state_json "d.get('isPlaying') == True and d.get('nowPlaying', {}).get('guid') == 'e2e-trans-1'" 30 "episode 1 playing" || {
    leg_fail 1 "play did not start: $(state | head -c 300)"; exit 1; }
cmd --es cmd mark --es msg "'L1 playing, screen going off'"
adb_e shell input keyevent 223       # SLEEP
sleep 4
WAKE="$(adb_e shell dumpsys power | grep -m1 "mWakefulness=" | tr -d '\r')"
case "$WAKE" in *Asleep*) ;; *) note "warning: screen state is '$WAKE' (expected Asleep)" ;; esac
if [ "$(sess_state)" != "PLAYING(3)" ]; then
    leg_fail 1 "playback not playing with the screen off (state=$(sess_state))"; exit 1
fi
leg_ok 1 "seeded $EPISODES episodes, playing e2e-trans-1, screen off ($WAKE)"

# monitor: session state/position + the audio focus stack every 2 s (works
# with the screen off)
(
    while true; do
        echo "$(date -u +%T) $(sess_dump | grep -m1 'state=PlaybackState' | sed -E 's/^ *//') | focus stack: $(adb_e shell dumpsys audio 2>/dev/null | sed -n '/Audio Focus stack entries/,/^$/p' | tail -n +2 | sed -E 's/^ *//' | cut -c1-110 | tr '\n' ';' | tr -d '\r')"
        sleep 2
    done
) > "$E2E_OUT/monitor.log" 2>&1 &
MONITOR_PID=$!
# logcat from here to the end of the run (threadtime; the app's tags plus
# the system's media session / audio focus lines)
adb_e logcat -v threadtime -T 1 > "$E2E_OUT/logcat.txt" 2>&1 &
LOGCAT_PID=$!

# ---- 2: first transition auto-advances -----------------------------------
T0="$(date +%s)"
if wait_tel play_when_ready 1 $((EP_SEC + 45)) reason=END_OF_MEDIA_ITEM; then
    note "transition 1 at +$(( $(date +%s) - T0 ))s"
else
    leg_fail 2 "no END_OF_MEDIA_ITEM within $((EP_SEC + 45))s"
fi
wait_state_json "d.get('isPlaying') == True and d.get('nowPlaying', {}).get('guid') == 'e2e-trans-2'" 25 "episode 2 playing after the transition" \
    && leg_ok 2 "auto-advance: e2e-trans-2 playing, screen off" \
    || leg_fail 2 "auto-advance: $(state | head -c 300)"
BAD="$(false_pauses_since "$SINCE" | python3 -c '
import json, sys
print(json.dumps([r for r in json.load(sys.stdin) if "reason=END_OF_MEDIA_ITEM" not in r]))')"
if [ "$BAD" = "[]" ]; then
    leg_ok 2b "no playWhenReady=false besides the item end ($(false_pauses_since "$SINCE"))"
else
    leg_fail 2b "playWhenReady went false: $BAD"
fi
cmd --es cmd mark --es msg "'L2 transition 1 seen'"

# ---- 3: transient focus loss 5 s after the transition, slow/failing sync --
fx write-control "$FX" delay_ms=20000 fail_ratio=0.5 >/dev/null
note "sync writes now delayed 20 s, half answered 503"
sleep 5
T3="$(utc_now)"
cmd --es cmd focus --el holdMs 15000
FOCUS_AT="$(date +%s)"
wait_tel playback_focus 1 20 decision=paused_transient_loss \
    && note "transient focus loss after $(( $(date +%s) - FOCUS_AT ))s" \
    || leg_fail 3 "no paused_transient_loss decision within 20 s of the probe"
SUP_PWR="$(false_pauses_since "$T3")"
if [ "$SUP_PWR" != "[]" ]; then
    note "focus pause landed via playWhenReady: $SUP_PWR"
else
    leg_fail 3 "the focus pause never reached playWhenReady"
fi
wait_tel playback_focus 1 40 decision=resumed_focus_gain || leg_fail 3 "no gain resume after the probe release"
sleep 3
if [ "$(sess_state)" = "PLAYING(3)" ] && [ "$(state | jget - nowPlaying guid)" = '"e2e-trans-2"' ]; then
    leg_ok 3 "auto-resumed e2e-trans-2 after the transient loss (paused_transient_loss -> resumed_focus_gain)"
else
    leg_fail 3 "did not auto-resume the same episode: state=$(sess_state) now=$(state | jget - nowPlaying guid)"
fi
# The 2026-12-31 defect shape: the resume re-entered the foreground from the
# background (refused on Android 12+), the process dropped to cached and the
# freezer suspended it mid-audio. Neither event may exist on this path — the
# focus pause holds the foreground state, so there is no re-entry to refuse
# and no demotion to freeze.
REFUSED_N="$(fx telemetry "$FX" --since "$SINCE" --types playback_foreground_refused | wc -l)"
SUSPENDED_N="$(fx telemetry "$FX" --since "$T3" --types playback_suspend | wc -l)"
if [ "$REFUSED_N" = "0" ] && [ "$SUSPENDED_N" = "0" ]; then
    leg_ok 3b "no playback_foreground_refused, no playback_suspend across the focus pause/resume"
else
    leg_fail 3b "the 2026-12-31 defect shape: foreground refused=$REFUSED_N, suspend=$SUSPENDED_N across the focus pause/resume"
fi
cmd --es cmd mark --es msg "'L3 transient loss + slow sync done'"

# ---- 4: a pulled player:state during a transient loss must not replace the episode
LEG4_BEFORE="$(state | jget - nowPlaying guid)"
cmd --es cmd focus --el holdMs 40000
wait_tel playback_focus 2 20 decision=paused_transient_loss || leg_fail 4 "probe: no transient loss"
if fx last-player-doc "$FX" > "$E2E_OUT/player-state-device.json"; then
    python3 - "$E2E_OUT/player-state-device.json" "$EPISODES" <<'PY' > "$E2E_OUT/player-state-remote.json"
import json, sys
from datetime import datetime, timedelta, timezone
doc = json.load(open(sys.argv[1]))
n = int(sys.argv[2])
slug = (doc.get("queue") or [doc["current"]])[0]["slug"]
doc["current"] = {"slug": slug, "guid": f"e2e-trans-{n}"}
doc["updatedAt"] = (datetime.now(timezone.utc) + timedelta(seconds=10)).strftime("%Y-%m-%dT%H:%M:%S.000Z")
doc["device"] = "e2e-other-device"
print(json.dumps(doc))
PY
    # Written straight to the test sync store (the device's next pull reads
    # it from there): what another device's client push does.
    python3 - "$E2E_OUT/player-state-remote.json" <<'PY'
import json, sys, urllib.request
body = json.load(open(sys.argv[1]))
url = "http://127.0.0.1:5999/_fixture/player-doc"
req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                             headers={"Content-Type": "application/json"})
with urllib.request.urlopen(req) as r:
    print("remote player:state written:", r.status, "current ->", body["current"]["guid"], file=sys.stderr)
PY
    T4="$(utc_now)"
    cmd --es cmd pull
    wait_tel player_state_adopt 1 20 || note "no player_state_adopt event within 20 s (the fix: nothing was adopted)"
    sleep 6
    GUID_DURING="$(state | jget - nowPlaying guid)"
    ADOPTED="$(fx telemetry "$FX" --since "$T4" --types player_state_adopt | wc -l)"
    KEPT="$(fx telemetry "$FX" --since "$T4" --types remote_current_kept | wc -l)"
    note "during the focus pause: loaded=$GUID_DURING, player_state_adopt events=$ADOPTED, remote_current_kept events=$KEPT, state=$(state | jget - playbackState) pwr=$(state | jget - playWhenReady)"
    if [ "$GUID_DURING" = "$LEG4_BEFORE" ]; then
        leg_ok 4 "loaded episode unchanged by the pulled player:state during a transient loss ($GUID_DURING, doc adopts=$ADOPTED, remote_current_kept=$KEPT)"
    else
        leg_fail 4 "pulled player:state REPLACED the loaded episode during a transient loss: $LEG4_BEFORE -> $GUID_DURING (adopt events=$ADOPTED)"
    fi
else
    leg_fail 4 "the device never pushed a player:state to answer"
fi
cmd --es cmd focus_release
wait_tel playback_focus 2 40 decision=resumed_focus_gain || leg_fail 4 "release: no gain resume"
sleep 3
GUID_AFTER="$(state | jget - nowPlaying guid)"
if [ "$GUID_AFTER" = "$LEG4_BEFORE" ] && [ "$(sess_state)" = "PLAYING(3)" ]; then
    leg_ok 4b "resumed $GUID_AFTER after the loss"
else
    leg_fail 4b "after the loss: playing=$(sess_state) loaded=$GUID_AFTER (was $LEG4_BEFORE)"
fi
cmd --es cmd mark --es msg "'L4 remote adopt during focus pause done'"

# ---- 5: a second transition under the slow-sync regime --------------------
N_END="$(fx telemetry "$FX" --since "$SINCE" --types play_when_ready | grep -c "reason=END_OF_MEDIA_ITEM" || true)"
T5="$(date +%s)"
if wait_tel play_when_ready $((N_END + 1)) $((EP_SEC + 75)) reason=END_OF_MEDIA_ITEM; then
    sleep 6
    G5="$(state | jget - nowPlaying guid)"
    if [ "$G5" != "$GUID_AFTER" ] && [ "$(state | jget - isPlaying)" = "true" ]; then
        leg_ok 5 "second transition at +$(( $(date +%s) - T5 ))s auto-advanced to $G5 while sync writes were slow/failing"
    else
        leg_fail 5 "second transition: loaded=$G5 playing=$(state | jget - isPlaying)"
    fi
else
    leg_fail 5 "no second END_OF_MEDIA_ITEM within $((EP_SEC + 75))s"
fi
cmd --es cmd mark --es msg "'L5 transition 2 seen'"
fx write-control "$FX" delay_ms=0 fail_ratio=0.0 >/dev/null

# ---- 7: a clip preview survives a transient loss ---------------------------
# The preview's auto-stop used to end the preview (with an unconditional
# pause) on any tick that saw isPlaying false. A transient loss clears
# isPlaying, and a seek during the loss moves the playhead, so the next
# tick lands in that window: pre-fix, the preview stopped and paused
# playback for good (a programmatic USER_REQUEST pause, no user action).
# Under the focus policy the claim pauses via playWhenReady (FocusPause
# flags it as resume-pending), and the tick must treat that exactly like
# the old suppression: no preview stop, and the gain resumes playback
# after the probe releases — the leg is the strand's canary.
cmd --es cmd mark --es msg "'L7 clip preview starting'"
T7="$(utc_now)"
cmd --es cmd clip_preview --el startDeltaMs -10000 --el endDeltaMs 90000
wait_tel_since "$T7" clip_preview_start 10 || leg_fail 7 "no clip_preview_start"
sleep 4                                   # previewing at 2x
cmd --es cmd focus --el holdMs 12000
wait_tel playback_focus 3 20 decision=paused_transient_loss || leg_fail 7 "probe: no transient loss"
cmd --es cmd seek --el positionMs 2000    # moves the playhead while focus-paused
sleep 3
PWR_DURING="$(state | jget - playWhenReady)"
STOP_EARLY="$(fx telemetry "$FX" --since "$T7" --types clip_preview_stop | wc -l)"
cmd --es cmd focus_release
wait_tel playback_focus 3 30 decision=resumed_focus_gain || leg_fail 7 "release: no gain resume"
sleep 4
if [ "$PWR_DURING" = "false" ] && [ "$STOP_EARLY" = "0" ] && [ "$(state | jget - playWhenReady)" = "true" ]; then
    leg_ok 7 "clip preview survived the focus pause (FocusPause kept it, playback resumed on the gain)"
else
    leg_fail 7 "clip preview did not survive the focus pause: playWhenReady during=$PWR_DURING clip_preview_stop events=$STOP_EARLY playWhenReady after=$(state | jget - playWhenReady)"
fi
# The designed end: the clip end here is the episode's end, so the preview
# runs into END_OF_MEDIA_ITEM and the queue advances while the preview is
# still open. The preview's stop must not leave its "restore the pre-preview
# position" seek on the NEXT episode (it used to: the stop tick runs inside
# the advance's loadEpisode, before nowPlaying has switched, so the seek
# landed on the new item and its first saved position was the old one).
wait_tel clip_preview_stop 1 90 || leg_fail 7 "preview never reached its clip end"
sleep 3
read -r QA_POS GUARDED <<<"$(python3 - "$FIXTURE" "$FX" "$T7" <<'PY'
import json, subprocess, sys
fx, out, since = sys.argv[1:4]
def tel(types):
    rows = subprocess.run([sys.executable, fx, "telemetry", out, "--since", since, "--json", "--types", types],
                          capture_output=True, text=True).stdout.splitlines()
    return [json.loads(l) for l in rows if l.strip()]
qa = [r["payload"].get("positionMs") for r in tel("player_command") if r["payload"].get("origin") == "queue_advance"]
bad = [(r["payload"].get("keptMs"), r["payload"].get("controllerMs")) for r in tel("position_save_guarded")
       if r["payload"].get("keptMs")]
print(qa[-1] if qa else -1, json.dumps(bad))
PY
)"
if [ "$QA_POS" -ge 0 ] && [ "$QA_POS" -lt 2000 ] && [ "$GUARDED" = "[]" ]; then
    leg_ok 7b "the queue advance behind the preview started the next episode at its start (queue_advance positionMs=$QA_POS, no guarded save of a stale position)"
else
    leg_fail 7b "the preview's restore seek landed on the next episode: queue_advance positionMs=$QA_POS, guarded saves with a stale keptMs=$GUARDED"
fi
cmd --es cmd mark --es msg "'L7 clip preview done'"

# ---- 6: attribution calibration -------------------------------------------
# (a) EXTERNAL controller: the system's media session dispatch, i.e. what a
#     notification / headset / watch press is. (b) the app's OWN controller,
#     what a UI play/pause tap is (the e2e command calls the same
#     PlayerConnection.togglePlayPause). Each must be named by the origin
#     field of its play_when_ready event, and the final sync_push_rollup of
#     (a) lands after its event while (b)'s lands before — the media3
#     controller-masking signature of the incident analysis.
adb_e shell cmd media_session dispatch play >/dev/null   # leg 7 ended paused (by design)
sleep 3
T6="$(utc_now)"
adb_e shell cmd media_session dispatch pause >/dev/null
wait_tel_since "$T6" play_when_ready 15 playWhenReady=false origin=external_controller \
    && leg_ok 6a "external pause reported origin=external_controller" \
    || leg_fail 6a "external pause: no play_when_ready false origin=external_controller ($(false_pauses_since "$T6"))"
sleep 3
T6="$(utc_now)"
adb_e shell cmd media_session dispatch play >/dev/null
wait_tel_since "$T6" play_when_ready 15 playWhenReady=true >/dev/null || leg_fail 6b "external play: no event"
sleep 3
T6="$(utc_now)"
cmd --es cmd pause_app
wait_tel_since "$T6" play_when_ready 15 playWhenReady=false origin=app:e2e_command \
    && leg_ok 6b "app-issued pause reported origin=app:e2e_command" \
    || leg_fail 6b "app pause: no play_when_ready false origin=app:e2e_command ($(false_pauses_since "$T6"))"
sleep 3
adb_e shell cmd media_session dispatch play >/dev/null
sleep 2
python3 - "$FIXTURE" "$FX" "$SINCE" "$E2E_OUT/pause-signatures.txt" <<'PY'
import json, subprocess, sys
from datetime import datetime
fx, out, since, dest = sys.argv[1:5]
def ts(d): return datetime.fromisoformat(d["ts"].replace("Z", "+00:00"))
ev = [json.loads(l) for l in subprocess.run(
    [sys.executable, fx, "telemetry", out, "--since", since, "--json"],
    capture_output=True, text=True).stdout.splitlines() if l.strip()]
pwr = [d for d in ev if d["type"] == "play_when_ready" and d["payload"].get("valueChanged")]
roll = [d for d in ev if d["type"] == "sync_push_rollup"]
cmds = [d for d in ev if d["type"] == "player_command"]
lines = [
    "Every playWhenReady VALUE change of the run, with the final sync_push_rollup relative to it.",
    "A pause issued by the app's own MediaController fires PlayerConnection's isPlaying listener first",
    "(media3 masks the command locally), so its final rollup lands BEFORE the play_when_ready event;",
    "a pause from any other controller reaches the ExoPlayer first and the app's listener a binder hop later.",
]
for d in pwr:
    p = d["payload"]
    if p["playWhenReady"]:
        sig = "(play: no final rollup by definition)"
    else:
        before = [r for r in roll if 0 <= (ts(d) - ts(r)).total_seconds() <= 3]
        after = [r for r in roll if 0 <= (ts(r) - ts(d)).total_seconds() <= 3]
        sig = (f"final rollup {(ts(d) - ts(before[-1])).total_seconds() * 1000:.0f} ms BEFORE the event" if before
               else f"final rollup {(ts(after[0]) - ts(d)).total_seconds() * 1000:.0f} ms AFTER the event" if after
               else "no rollup within 3 s")
    lines.append(f"{d['ts'][11:23]} playWhenReady={p['playWhenReady']} reason={p['reason']} origin={p['origin']} "
                 f"foreground={p.get('foreground')} screenInteractive={p.get('screenInteractive')} | {sig}")
lines.append("")
lines.append("player_command events (via=app: recorded by the app before dispatch; via=session: what reached the session player):")
for d in cmds:
    p = d["payload"]
    lines.append(f"{d['ts'][11:23]} {p.get('cmd')} via={p.get('via')} origin={p.get('origin')} "
                 f"foreground={p.get('foreground')} screenInteractive={p.get('screenInteractive')}")
text = "\n".join(lines)
print(text)
open(dest, "w").write(text + "\n")
PY

# ---- evidence + restore ----------------------------------------------------
fx telemetry "$FX" --since "$SINCE" > "$E2E_OUT/telemetry-excerpt.txt"
python3 - "$FX" > "$E2E_OUT/sync-injections.txt" <<'PY'
import json, sys
from collections import Counter
fx = sys.argv[1]
rows = [json.loads(l) for l in open(f"{fx}/requests.jsonl") if l.strip()]
inj = Counter((r["method"], r["injected"], r["status"]) for r in rows if r["path"].startswith("/podcasts-sync-test"))
print("sync requests through the fixture (method, injected, status) -> count")
for k, v in sorted(inj.items(), key=lambda kv: -kv[1]):
    print(f"  {k}: {v}")
print("\nsync_push_rollup events (count ok fail avgMs maxMs):")
for l in open(f"{fx}/telemetry.jsonl"):
    if not l.strip():
        continue
    d = json.loads(l)
    if d["type"] == "sync_push_rollup":
        p = d["payload"]
        print(f"  {d['ts'][11:23]} count={p['count']} ok={p['ok']} fail={p['fail']} avgMs={p['avgMs']} maxMs={p['maxMs']}")
PY
cp -f "$FX/requests.jsonl" "$E2E_OUT/requests.jsonl" 2>/dev/null || true
kill "$MONITOR_PID" 2>/dev/null; MONITOR_PID=""
cmd --es cmd mark --es msg "'L6 done'"
adb_e shell input keyevent 224 >/dev/null 2>&1   # WAKEUP
sleep 2
adb_e shell wm dismiss-keyguard >/dev/null 2>&1 || true
sleep 2
e2e_screenshot 99-end || true

if grep -q '^FAIL' "$LEGS"; then
    echo "e2e: FAIL - $(grep -c '^FAIL' "$LEGS") leg(s) failed:" >&2
    grep '^FAIL' "$LEGS" >&2
    exit 1
fi
note "passed (evidence: $E2E_OUT/telemetry-excerpt.txt, pause-signatures.txt)"
