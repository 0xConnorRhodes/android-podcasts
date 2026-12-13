#!/usr/bin/env bash
# podcasts: the New page opened right after a cold start — no crash, and
# time to first content.
#
# Connor's recording (2026-11-27, Pixel 9 Pro Fold, large library): open the
# app, tap New at once → spinner forever → dead ~20 s later. Telemetry
# carried three OutOfMemoryError crashes at the 256 MB heap growth limit
# within a minute, and no new_screen_open from any of them: the inbox build
# never completed. "Second most common flow": open the app, check New.
#
# This scenario reproduces exactly that on the real-shaped library
# (coldstart-seed.py PROFILE=real: 27 subscriptions, ~13,200 cached
# episodes, ~36 MB of feed-cache JSON, ~3,300 episode states — the sizes
# measured from the live feeds that day) and benches it: cold launch →
# New at once → first content on the New page, and the process must
# survive. Library, fixture and settle launch are 99-cold-start-bench's:
# seeded via run-as before the first process reads its prefs, every feed
# URL on the loopback fixture so the one-time RefreshWorker run re-fetches
# this data, a settle launch absorbs that run.
#
# Sync is ON for this scenario, against the fake CouchDB serving the
# seed's server-side history (couch-fixture.py over adb reverse tcp:5984;
# sync is configured through the Settings UI below). The real incident's burst
# is part of the shape: the pull adopts ~1,700 episode states the device
# never had, one states-flow emission each, while the New page is open.
# Other scenarios set podcasts_disable_sync=1; this one clears it and
# restores it on exit.
#
# Device-side timing (one `sh` on the device, nothing timed across adb),
# E2E_NEWPAGE_RUNS cold starts (default 5) per mode, medians, ms since
# launch:
#   first_frame_ms  am start -W TotalTime
#   tap_at_ms       the tap on the inbox icon (the one that opened New)
#   screen_ms       the app's marker for the New screen composed
#                   (StartupTrace "new screen composed at=", v306+): splits
#                   the tap → navigation → composition leg (the emulator's
#                   under SwiftShader) from the app's work
#   content_ms      the app's own marker: the inbox built and rendered
#                   (StartupTrace "new inbox at=", v306+); on builds
#                   without it, the first dump with the New page's chip row
#                   (uiautomator waits for idle, so that is an upper bound)
#   crash / anr     the process died / the system declared an ANR before
#                   content or within E2E_NEWPAGE_SETTLE_S after it —
#                   always a failure
#   peak_heap_kb    largest Java heap dumpsys meminfo sampled during the run
# Modes:
#   late  wait for the inbox icon in a dump after the first frame, tap it
#   early tap the icon at (X, Y) 150 ms after the first frame (the icon is
#         in the first frame; a dropped tap is retried), like a user who
#         taps New the moment the list appears
# Asserted: no run crashes or ANRs; every run shows content; the MEDIAN
# run shows content within E2E_NEWPAGE_BUILD_MS of the New screen composing
# (the app's own work — the page is cache-first: the chip row and the warm
# feeds' rows render from memory, the loader fills the rest in) and within
# E2E_NEWPAGE_CONTENT_MS of the New tap (navigation included; generous,
# the emulator's leg); no run beyond twice either (the shared host's load
# varies). Per-run StartupTrace markers land in trace-<tag>-<mode>-<n>.txt. Screenshots + status-bar legibility of the loaded New page; on
# a fold AVD everything runs unfolded AND folded.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "e2e: $*" >&2; }

PKG="${E2E_PKG:?}"
NS="${E2E_NS:-$PKG}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PORT=8131   # own port (8123/8124/8127-8130 belong to other scenarios)
COUCH_PORT=8132  # the fake CouchDB; the app side is 127.0.0.1:5984 via adb reverse
RUNS="${E2E_NEWPAGE_RUNS:-5}"
# Thresholds are the emulator's (SwiftShader, 4 vCPUs, a cold first launch
# runs interpreted, other agents' emulators on the host): the failure this
# guards against was 50-86 s / an OOM. On the Pixel 9 Pro Fold the build is
# a few hundred ms.
BUILD_MS="${E2E_NEWPAGE_BUILD_MS:-3000}"        # New screen composed → content (app marker): the app's work
CONTENT_MS="${E2E_NEWPAGE_CONTENT_MS:-8000}"   # New tap → New page content (navigation leg included; emulator)
SETTLE_S="${E2E_NEWPAGE_SETTLE_S:-20}"         # keep watching for a crash this long
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

dismiss_anr() {
    local i
    for i in 1 2 3; do
        if e2e_text_on_screen "isn't responding"; then
            note "dismissing an ANR dialog"
            e2e_tap_text "Wait" || adb_e shell input keyevent 4
            sleep 2
        else
            return 0
        fi
    done
}

# --- fixture: real-shaped library + loopback feeds/audio --------------------
SEED="$(mktemp -d)"
PROFILE=real python3 "$HERE/coldstart-seed.py" "$SEED" "file:///data/user/0/$PKG/files" "http://127.0.0.1:$PORT" |
    tee "$E2E_OUT/seed.txt" >&2
NSUBS=$(grep -oE 'seeded: [0-9]+ subs' "$E2E_OUT/seed.txt" | grep -oE '[0-9]+')
ROW_TITLE="Kernel Radio"   # a home row that is on screen in both postures

python3 -m http.server "$PORT" --directory "$SEED/fixture" >/dev/null 2>&1 &
HTTPD_PID=$!
python3 "$HERE/couch-fixture.py" "$SEED/fixture/couch/all_docs.json" "$COUCH_PORT" "$E2E_OUT/telemetry.jsonl" >/dev/null 2>&1 &
COUCH_PID=$!
cleanup() {
    kill "$HTTPD_PID" "$COUCH_PID" 2>/dev/null || true
    adb_e reverse --remove "tcp:$PORT" >/dev/null 2>&1 || true
    adb_e reverse --remove tcp:5984 >/dev/null 2>&1 || true
    adb_e shell settings put global podcasts_disable_sync 1 >/dev/null 2>&1 || true
}
trap cleanup EXIT
for _ in 1 2 3 4 5; do curl -s -o /dev/null "http://127.0.0.1:$PORT/audio/last.wav" && break; sleep 0.5; done
for _ in 1 2 3 4 5; do curl -s -o /dev/null "http://127.0.0.1:$COUCH_PORT/podcasts-sync" && break; sleep 0.5; done
adb_e reverse "tcp:$PORT" "tcp:$PORT"
adb_e reverse tcp:5984 "tcp:$COUCH_PORT"
# Sync ON for this scenario (the fake answers; nothing real is reachable
# from an e2e build). Restored to 1 by the exit trap for the next scenario.
adb_e shell settings put global podcasts_disable_sync 0
# Debug builds log every StrictMode violation with a stack; the default
# 256 KiB ring evicts the run's StartupTrace markers under that flood.
adb_e logcat -G 8M >/dev/null 2>&1 || true

# --- install the seed before the app's first process reads its prefs --------
adb_e shell am force-stop "$PKG"
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
tar -C "$SEED/app" -czf "$E2E_OUT/seed.tgz" shared_prefs files
adb_e push "$E2E_OUT/seed.tgz" /data/local/tmp/np_seed.tgz >/dev/null
adb_e shell "run-as $PKG sh -c 'tar xzf /data/local/tmp/np_seed.tgz && ls shared_prefs files/feeds files/covers'" |
    tr -d '\r' > "$E2E_OUT/seed-installed.txt"
grep -q "lastplayed.xml" "$E2E_OUT/seed-installed.txt" ||
    { echo "e2e: FAIL — seed not installed" >&2; cat "$E2E_OUT/seed-installed.txt"; exit 1; }

# Settle launch: the periodic RefreshWorker runs once at the first launch
# and re-fetches every feed (loopback, same episodes). Let it finish before
# the timed runs (99-cold-start-bench's rationale). Then sync is configured
# through the REAL Settings UI (settings-first — no baked URL): the fake
# CouchDB answers any database name over the reverse tunnel. The typed
# settings are captured into their own tar that every reseed() restores
# alongside the seed, so the bench's cold starts launch configured.
adb_e shell "run-as $PKG touch files/.seed_marker"
e2e_launch "$PKG/.MainActivity"
for _ in $(seq 1 30); do
    dismiss_anr
    e2e_text_on_screen "$ROW_TITLE" && break
    sleep 2
done
e2e_wait_text "$ROW_TITLE" 30
n=0
for _ in $(seq 1 90); do
    n=$(adb_e shell "run-as $PKG sh -c 'n=0; for f in files/feeds/*.json; do [ \"\$f\" -nt files/.seed_marker ] && n=\$((n+1)); done; echo \$n'" | tr -d '\r')
    [ "${n:-0}" -ge "$NSUBS" ] && break
    sleep 1
done
note "settle launch done ($n/$NSUBS feed caches refreshed by the worker)"
e2e_configure_sync "http://127.0.0.1:5984" "podcasts-sync" "e2e" "e2e-password"
adb_e shell "run-as $PKG sh -c 'tar czf /data/local/tmp/np_settings.tgz shared_prefs'"
adb_e shell am force-stop "$PKG"
sleep 2

reseed() {
    adb_e shell am force-stop "$PKG"
    adb_e shell "run-as $PKG sh -c 'tar xzf /data/local/tmp/np_seed.tgz'" >/dev/null
    adb_e shell "run-as $PKG sh -c 'tar xzf /data/local/tmp/np_settings.tgz'" >/dev/null
    sleep 1
}

# --- leg A: one cold open of New with screenshots, per posture --------------
# Writes "X Y" (the inbox icon's center in this posture = the early-tap
# target) to $E2E_OUT/<tag>-icon.txt. A crash or an endless spinner here
# is recorded and screenshotted, not fatal: leg B owns the verdict.
cold_open_new() { # tag shot-function
    local tag="$1" shot="$2" icon0 icon1 ok=0
    reseed
    sleep 1
    e2e_launch "$PKG/.MainActivity"
    sleep 2; dismiss_anr
    e2e_wait_text "New episodes" 40                 # the inbox icon (top bar)
    e2e_wait_text "$ROW_TITLE" 40
    icon0=$(e2e_node_bounds "New episodes")
    e2e_node_center "New episodes" > "$E2E_OUT/$tag-icon.txt"
    e2e_tap_text "New episodes"
    if e2e_wait_text "All · " 60; then                # the chip row = content
        ok=1
    else
        note "$tag: New page showed no content within 60 s (crash or endless spinner)"
    fi
    "$shot" "$tag-1-new-page" || true
    e2e_assert_status_bar_legible "$E2E_OUT/$tag-1-new-page.png" "$tag new page" || true
    [ "$ok" = 1 ] || { adb_e shell am force-stop "$PKG"; return 0; }
    adb_e shell input keyevent 4
    e2e_wait_text "$ROW_TITLE" 20
    icon1=$(e2e_node_bounds "New episodes")
    [ "$icon0" = "$icon1" ] || note "$tag: inbox icon moved after load: $icon0 → $icon1"
}

# --- leg B: the timed bench (device-side) -----------------------------------
cat > "$E2E_OUT/np_bench.sh" <<'SH'
#!/system/bin/sh
# New-page cold bench, run ON the device. Args: PKG ACT ROW RUNS MODE [X Y]
# MODE=late: dump → tap the "New episodes" icon; MODE=early: tap (X, Y)
# 150 ms after the first frame (retried when the page did not open).
# One "run=..." line per cold start, ms since launch (see the scenario
# header for the keys).
P=$1; A=$2; ROW=$3; RUNS=$4; MODE=${5:-late}; EX=$6; EY=$7
F=/data/local/tmp/np_bench.xml
HEAP=/data/local/tmp/np_heap.txt
now() { date +%s%N; }
elapsed() { awk "BEGIN{printf \"%.0f\", ($1 - $2)/1000000}" "$1" "$2"; }
wall_elapsed() { awk "BEGIN{printf \"%.0f\", ($1 * 1000000 - $2)/1000000}" "$1" "$2"; }
secs() { awk "BEGIN{printf \"%.0f\", ($1 - $2)/1000000000}" "$1" "$2"; }
within() { [ "$(awk "BEGIN{d=$1-$2; if (d < $3) print 1; else print 0}" "$1" "$2" "$3")" = 1 ]; } # NOW SINCE_NS LIMIT_NS
dump() { rm -f "$F"; uiautomator dump "$F" >/dev/null 2>&1; [ -f "$F" ]; }
alive() { [ -n "$(pidof "$P" 2>/dev/null)" ]; }
# Center of the first node with content-desc/text == TARGET (one node per
# line first: a [^>]* regex over the single-line dump segfaults toybox grep).
center() { # FILE TARGET
  tr '>' '\n' < "$1" | grep -F -- "$2" | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' |
    sed -E 's/^bounds="//; s/"$//; s/[][,]/ /g' | awk 'NF==4 {printf "%.0f %.0f\n", ($1+$3)/2, ($2+$4)/2; exit}'
}
# The app's own markers: New screen composed / inbox built + rendered.
# Words before " at=" → ms since launch.
marker() { # "new screen composed" | "new inbox"
  m=$(logcat -d -s StartupTrace 2>/dev/null | grep -o "$1 at=[0-9]*" | head -1 | grep -oE '[0-9]+$')
  [ -n "$m" ] && wall_elapsed "$m" "$T0"
}
# Java heap of the app in kB (dumpsys meminfo's "Java Heap" row), or "".
heap_kb() { dumpsys meminfo "$P" 2>/dev/null | awk '/Java Heap:/ {print $3; exit}'; }
i=0; FAILS=0
while [ "$i" -lt "$RUNS" ]; do
  i=$((i+1))
  am force-stop "$P"; sleep 2.5; logcat -c
  rm -f "$HEAP"
  T0=$(now)
  OUT=$(am start -W -n "$P/$A")
  FIRST=$(echo "$OUT" | grep -oE 'TotalTime: [0-9]+' | grep -oE '[0-9]+')
  # Background sampler: Java heap every ~1 s, stamped ms since launch.
  ( while alive; do echo "$(elapsed "$(now)" "$T0") $(heap_kb)" >> "$HEAP"; sleep 0.7; done ) &
  SAMPLER=$!
  X=""; Y=""; TAPS=0; TAPS_T=""; OPENED=""
  if [ "$MODE" = early ]; then
    sleep 0.15
    while [ "$TAPS" -lt 3 ]; do
      TAPS_T="$TAPS_T $(now)"; input tap "$EX" "$EY"; TAPS=$((TAPS + 1)); W=$(now)
      WIN=3000000000; [ "$TAPS" = 1 ] && WIN=2000000000
      while within "$(now)" "$W" "$WIN"; do
        if dump && grep -qF 'text="New"' "$F"; then OPENED=1; break; fi
        alive || break
        sleep 0.1
      done
      [ -n "$OPENED" ] && break
      alive || break
      sleep 0.15
    done
  else
    while [ -z "$OPENED" ]; do
      if dump && grep -qF 'content-desc="New episodes"' "$F"; then
        set -- $(center "$F" 'content-desc="New episodes"'); X=$1; Y=$2
        TAPS_T="$(now)"; TAPS=1; input tap "$X" "$Y"; OPENED=1
      fi
      N=$(now); [ "$(secs "$N" "$T0")" -ge 30 ] && break
      alive || break
      sleep 0.1
    done
  fi
  # Content: the app marker when the build logs it, else the chip row in a dump.
  SCREEN=""; CONTENT=""; DUMP_CONTENT=""; CRASH=""
  while :; do
    N=$(now)
    [ -z "$SCREEN" ] && SCREEN=$(marker "new screen composed")
    c=$(marker "new inbox"); [ -n "$c" ] && [ -z "$CONTENT" ] && CONTENT=$c
    # (timed AFTER the dump returns: uiautomator only snapshots once idle,
    # so the end of the dump is the conservative "visible by")
    if [ -z "$DUMP_CONTENT" ] && dump && grep -qF 'text="All · ' "$F"; then DUMP_CONTENT=$(elapsed "$(now)" "$T0"); fi
    if ! alive; then CRASH=$(elapsed "$N" "$T0"); break; fi
    if [ -n "$CONTENT" ] || [ -n "$DUMP_CONTENT" ]; then
      if [ "$(secs "$N" "$T0")" -ge "$(( ${CONTENT:-${DUMP_CONTENT}} / 1000 + SETTLE ))" ]; then break; fi
    fi
    [ "$(secs "$N" "$T0")" -ge 90 ] && break
    sleep 0.2
  done
  kill "$SAMPLER" 2>/dev/null
  cp "$HEAP" "/data/local/tmp/np_heap_$i.txt" 2>/dev/null
  # The run's own markers (feed parses, builds, inbox): the diagnosis trail.
  logcat -d -v threadtime -s StartupTrace 2>/dev/null | grep -v StrictMode > "/data/local/tmp/np_trace_$i.txt" 2>/dev/null
  PEAK=$(awk 'NF==2 && $2+0 > m {m = $2 + 0} END {print m+0}' "$HEAP" 2>/dev/null)
  LAST=$(awk 'NF==2 {l = $2 + 0} END {print l+0}' "$HEAP" 2>/dev/null)
  if [ -z "$CRASH" ] && ! alive; then CRASH=$(elapsed "$(now)" "$T0"); fi
  # A hung main thread shows as the system's ANR dialog ("Close app" is
  # how the recording ended on a system that did not OOM first).
  ANR=no; logcat -d 2>/dev/null | grep -q "ANR in $P" && ANR=yes
  if [ -n "$CRASH" ] || [ "$ANR" = yes ]; then
    logcat -d -v threadtime > "/data/local/tmp/np_crash_$i.log" 2>/dev/null
    FAILS=$((FAILS + 1))
  fi
  [ -n "$CONTENT$DUMP_CONTENT" ] || FAILS=$((FAILS + 1))
  # The tap that did it: the latest attempt not after the content (a retry
  # after the page already opened would be a tap on the page itself).
  BEST=""
  for t in $TAPS_T; do
    e=$(elapsed "$t" "$T0")
    lim=${CONTENT:-${DUMP_CONTENT:-999999}}
    [ "$e" -le "$lim" ] && BEST=$e
  done
  echo "run=$i mode=$MODE first_frame_ms=${FIRST:-?} tap_at_ms=${BEST:-none} taps=$TAPS screen_ms=${SCREEN:-none} content_ms=${CONTENT:-none} dump_content_ms=${DUMP_CONTENT:-none} crash=${CRASH:-no} anr=$ANR peak_heap_kb=${PEAK:-?} last_heap_kb=${LAST:-?}"
done
[ "$FAILS" -eq 0 ]
SH
SETTLE="$SETTLE_S"
adb_e push "$E2E_OUT/np_bench.sh" /data/local/tmp/np_bench.sh >/dev/null

run_bench() { # tag mode [x y]
    local tag="$1" mode="$2" out
    # The device script exits non-zero on a failed run; keep going so the
    # analysis below prints every run and names the failures.
    out=$(adb_e shell "SETTLE=$SETTLE sh /data/local/tmp/np_bench.sh $PKG $NS.MainActivity '$ROW_TITLE' $RUNS $mode ${3:-} ${4:-}" |
        tr -d '\r' | tee "$E2E_OUT/bench-$tag-$mode.txt") || true
    for i in $(seq 1 "$RUNS"); do
        if adb_e shell "[ -f /data/local/tmp/np_crash_$i.log ]"; then
            adb_e pull "/data/local/tmp/np_crash_$i.log" "$E2E_OUT/crash-$tag-$mode-run$i-logcat.txt" >/dev/null
            adb_e shell rm -f "/data/local/tmp/np_crash_$i.log"
        fi
        adb_e pull "/data/local/tmp/np_heap_$i.txt" "$E2E_OUT/heap-$tag-$mode-run$i.txt" >/dev/null 2>&1 || true
        adb_e shell rm -f "/data/local/tmp/np_heap_$i.txt"
        adb_e pull "/data/local/tmp/np_trace_$i.txt" "$E2E_OUT/trace-$tag-$mode-run$i.txt" >/dev/null 2>&1 || true
        adb_e shell rm -f "/data/local/tmp/np_trace_$i.txt"
    done
    python3 - "$E2E_OUT/bench-$tag-$mode.txt" "$tag $mode" "$BUILD_MS" "$CONTENT_MS" <<'PY' || return 1
import re, statistics, sys
path, tag, build_limit, limit = sys.argv[1:5]
build_limit, limit = int(build_limit), int(limit)
rows = [dict(re.findall(r"(\w+)=(\S+)", l)) for l in open(path) if l.startswith("run=")]
NA = (None, "none", "?", "")
def med(key):
    vals = [int(r[key]) for r in rows if r.get(key) not in NA]
    return int(statistics.median(vals)) if vals else None
def fmt(v): return "-" if v is None else str(v)
first, tap = med("first_frame_ms"), med("tap_at_ms")
screen, content, dumpc = med("screen_ms"), med("content_ms"), med("dump_content_ms")
def lag_of(a, b):
    vals = [int(r[b]) - int(r[a]) for r in rows if r.get(a) not in NA and r.get(b) not in NA]
    return int(statistics.median(vals)) if vals else None
tap_to_screen = lag_of("tap_at_ms", "screen_ms")
screen_to_content = lag_of("screen_ms", "content_ms")
tap_to_content = lag_of("tap_at_ms", "content_ms")
tap_to_dump = lag_of("tap_at_ms", "dump_content_ms")
crashes = [r.get("run") for r in rows if r.get("crash") not in NA + ("no",)]
anrs = [r.get("run") for r in rows if r.get("anr") == "yes"]
print(f"new-page cold bench [{tag}] medians over {len(rows)} runs (ms since launch):")
print(f"  first frame          {fmt(first)}")
print(f"  New tapped at        {fmt(tap)}")
print(f"  New screen composed  {fmt(screen)} since launch, +{fmt(tap_to_screen)} after the tap (navigation/composition; emulator leg)")
if content is not None:
    print(f"  New page content     {fmt(content)} since launch, {fmt(screen_to_content)} after the screen composed (app work; limit {build_limit}),"
          f" {fmt(tap_to_content)} after the tap (limit {limit})   · on screen by (dump) {fmt(dumpc)} / +{fmt(tap_to_dump)}")
else:
    print(f"  New page content     {fmt(dumpc)} since launch, {fmt(tap_to_dump)} after the tap (dump only — no app marker; limit {limit})")
print(f"  peak Java heap       {fmt(med('peak_heap_kb'))} kB")
print(f"  crashes              {len(crashes)}{'' if not crashes else ' — runs ' + ','.join(crashes)}"
      f"   ANRs {len(anrs)}{'' if not anrs else ' — runs ' + ','.join(anrs)}")
problems = []
if crashes:
    problems.append(f"crashed runs: {crashes} (see crash-*-logcat.txt)")
if anrs:
    problems.append(f"ANR runs: {anrs}")
# Medians must sit under the limits; a single run may go to twice that
# (the shared host's load varies: another agent's emulator, a slow boot)
# before it counts. Every run must show content, and nothing may crash.
for r in rows:
    c = r.get("content_ms") if r.get("content_ms") not in NA else r.get("dump_content_ms")
    if c in NA:
        problems.append(f"run {r['run']}: no content on the New page")
if screen_to_content is not None and screen_to_content > build_limit:
    problems.append(f"content {screen_to_content} ms after the screen composed (median) > {build_limit}")
if any(r.get("screen_ms") not in NA and r.get("content_ms") not in NA and
       int(r["content_ms"]) - int(r["screen_ms"]) > 2 * build_limit for r in rows):
    problems.append(f"a run took > {2 * build_limit} ms from the screen composing to content")
if tap_to_content is not None and tap_to_content > limit:
    problems.append(f"content {tap_to_content} ms after the tap (median) > {limit}")
if any(r.get("tap_at_ms") not in NA and r.get("content_ms") not in NA and
       int(r["content_ms"]) - int(r["tap_at_ms"]) > 2 * limit for r in rows):
    problems.append(f"a run took > {2 * limit} ms from the tap to content")
if problems:
    print("e2e: FAIL — " + "; ".join(problems), file=sys.stderr)
    sys.exit(1)
PY
    note "$tag $mode: $(grep -c '^run=' "$E2E_OUT/bench-$tag-$mode.txt") runs"
}

FAILED=0
cold_open_new unfolded e2e_screenshot_matching_display
read -r ICON_X ICON_Y < "$E2E_OUT/unfolded-icon.txt"
note "unfolded inbox icon at $ICON_X $ICON_Y"
run_bench unfolded late || FAILED=1
run_bench unfolded early "$ICON_X" "$ICON_Y" || FAILED=1

# --- fold leg ---------------------------------------------------------------
if e2e_is_fold_avd; then
    e2e_set_posture CLOSED
    note "folded: $(adb_e shell wm size | tr -d '\r')"
    cold_open_new folded e2e_shot_active_display
    read -r ICON_X ICON_Y < "$E2E_OUT/folded-icon.txt"
    note "folded inbox icon at $ICON_X $ICON_Y"
    run_bench folded late || FAILED=1
    run_bench folded early "$ICON_X" "$ICON_Y" || FAILED=1
    e2e_set_posture OPENED
else
    note "not a fold AVD — single posture"
fi

adb_e shell am force-stop "$PKG"
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell rm -f /data/local/tmp/np_bench.sh /data/local/tmp/np_seed.tgz /data/local/tmp/np_settings.tgz /data/local/tmp/np_bench.xml /data/local/tmp/np_heap.txt /data/local/tmp/np_trace_*.txt
[ "$FAILED" = 0 ] || { echo "e2e: FAIL — new-page cold bench" >&2; exit 1; }
note "new-page cold bench passed"
