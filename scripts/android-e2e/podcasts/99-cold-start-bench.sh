#!/usr/bin/env bash
# podcasts: cold-start interaction bench — time to an INTERACTABLE mini player.
#
# The metric (Connor, 2026-11-24: "even though parts of the app are loading,
# it's still several seconds before everything in the app is loaded and I
# can interact with it"): from a cold process start, the time until the mini
# player is rendered AND responsive — tapping it expands the full player and
# pressing play there starts the last-played episode. First frame alone does
# not count if the bar still pops in late or ignores taps.
#
# Library shape = the real one (13 subscriptions, ~4,600 episode states,
# feed caches up to 2.3 MB — coldstart-seed.py), copied in via run-as before
# the app's first process reads its prefs. The last-played pointer carries
# its mini-player card (v303): title, podcast, cover, position — what every
# load and position save write next to the pointer, so the bar can render
# from ~200 bytes of prefs at first frame instead of waiting on the states
# parse, the feed warm-up and the controller connect. Every feed URL points
# at the loopback fixture, so the one-time RefreshWorker run at the first
# launch re-fetches this data instead of the real feeds (whose GUIDs would
# make the pointer UNRESTORABLE and clear it mid-bench); the last-played and
# queued episodes stream from the fixture too.
#
# Device-side timing (one `sh` on the device: am -W, uiautomator, dumpsys,
# logcat — nothing measured across adb), E2E_COLD_RUNS cold starts (default
# 5) per mode, medians, all ms since launch:
#   first_frame_ms  (a) am start -W TotalTime
#   list_ms         (b) first dump (timed when it returns) with a row title
#   mini_ms         (c) ... with the mini player's episode title
#   tap_at_ms / expanded_ms (d) tap on the bar / "Collapse" on screen
#   play_press_at_ms / playing_ms (e) press / the app's isPlaying marker
#   session_ms      media session PAUSED/PLAYING (250 ms polls) = the live
#                   restore landing, i.e. when the bar appeared before v303
#   marker_*_ms     the app's own StartupTrace wall-clock markers
# uiautomator only snapshots once the UI went idle, so each dump costs
# ~1-3 s: dump numbers are "on screen by" upper bounds, reported but not
# asserted. Asserted on the markers and the session polls:
#   late   wait for the bar in a dump, tap it, press the player's play:
#          (c) the bar composed within E2E_COLD_MINI_LAG_MS of the first
#          frame; (d) tap → player composed within E2E_COLD_EXPAND_MS;
#          (e) press → playing within E2E_COLD_PLAY_MS, launch → playing
#          under E2E_COLD_TOTAL_MS.
#   early  tap the bar 150 ms after the first frame (retried when dropped),
#          then press the expanded player's play: (d) and (e) as above.
#   eager the mini player's OWN play button 150 ms after the first frame
#          (no dumps): a press taken on the card must start playback when
#          the restore lands — tap → playing within E2E_COLD_PLAY_MS.
# Also: the bar never moves between its first dump and fully-loaded (no
# layout shift) and the player opens on the card's saved position.
# Screenshots + status-bar legibility at every step; on a fold AVD
# everything runs unfolded AND folded.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

# Cold-boot ANRs under host load ("System UI isn't responding" — the
# pooled-runner gotcha from the android-dev skill) cover the app with a
# system dialog; the timed runs themselves must never see one.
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


PKG="${E2E_PKG:?}"
NS="${E2E_NS:-$PKG}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PORT=8130   # own port (8123/8124/8127/8128/8129 belong to other scenarios)
RUNS="${E2E_COLD_RUNS:-5}"
MINI_LAG_MS="${E2E_COLD_MINI_LAG_MS:-600}"     # bar composed after first frame
EXPAND_MS="${E2E_COLD_EXPAND_MS:-2500}"          # tap on the bar → player composed
PLAY_MS="${E2E_COLD_PLAY_MS:-6000}"              # play press → playing
TOTAL_MS="${E2E_COLD_TOTAL_MS:-15000}"           # launch → PLAYING (eager flow)
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

# --- fixture: real-shaped library + loopback feeds/audio --------------------
SEED="$(mktemp -d)"
python3 "$HERE/coldstart-seed.py" "$SEED" "file:///data/user/0/$PKG/files" "http://127.0.0.1:$PORT" |
    tee "$E2E_OUT/seed.txt" >&2
LAST_TITLE=$(grep '^LAST_TITLE=' "$E2E_OUT/seed.txt" | cut -d= -f2-)
LAST_POS_MS=$(grep '^LAST_POSITION_MS=' "$E2E_OUT/seed.txt" | cut -d= -f2-)
POS_LABEL=$(python3 -c "ms=$LAST_POS_MS//1000; print(f'{ms//60}:{ms%60:02d}')")
ROW_TITLE="The Daily Ledger"

python3 -m http.server "$PORT" --directory "$SEED/fixture" >/dev/null 2>&1 &
HTTPD_PID=$!
cleanup() {
    kill "$HTTPD_PID" 2>/dev/null || true
    adb_e reverse --remove "tcp:$PORT" >/dev/null 2>&1 || true
}
trap cleanup EXIT
for _ in 1 2 3 4 5; do curl -s -o /dev/null "http://127.0.0.1:$PORT/audio/last.wav" && break; sleep 0.5; done
adb_e reverse "tcp:$PORT" "tcp:$PORT"

# --- install the seed before the app's first process reads its prefs --------
adb_e shell am force-stop "$PKG"
adb_e shell pm clear "$PKG" >/dev/null
# No permission dialog over the UI being measured.
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
tar -C "$SEED/app" -czf "$E2E_OUT/seed.tgz" shared_prefs files
adb_e push "$E2E_OUT/seed.tgz" /data/local/tmp/cs_seed.tgz >/dev/null
# run-as starts in the app's data dir; files land owned + labeled by the app.
adb_e shell "run-as $PKG sh -c 'tar xzf /data/local/tmp/cs_seed.tgz && ls shared_prefs files/feeds files/covers'" |
    tr -d '\r' > "$E2E_OUT/seed-installed.txt"
grep -q "lastplayed.xml" "$E2E_OUT/seed-installed.txt" ||
    { echo "e2e: FAIL — seed not installed" >&2; cat "$E2E_OUT/seed-installed.txt"; exit 1; }

# Settle launch: the periodic RefreshWorker runs once at the first launch
# with connectivity and re-fetches every feed (loopback here, same episodes).
# Let it finish before the timed runs so no run is killed mid-refresh and
# retried on the next one; all timed cold starts then start from the same
# on-disk state, exactly what a daily open of an installed app sees.
adb_e shell "run-as $PKG touch files/.seed_marker"
e2e_launch "$PKG/.MainActivity"
for _ in $(seq 1 30); do
    dismiss_anr
    e2e_text_on_screen "$ROW_TITLE" && break
    sleep 2
done
e2e_wait_text "$ROW_TITLE" 30
n=0
for _ in $(seq 1 45); do
    n=$(adb_e shell "run-as $PKG sh -c 'n=0; for f in files/feeds/*.json; do [ \"\$f\" -nt files/.seed_marker ] && n=\$((n+1)); done; echo \$n'" | tr -d '\r')
    [ "${n:-0}" -ge 13 ] && break
    sleep 1
done
note "settle launch done ($n/13 feed caches refreshed by the worker)"
adb_e shell am force-stop "$PKG"
sleep 2

# Restore the seeded prefs + feed caches (the tgz is already on the device):
# every timed mode starts from exactly the same on-disk state, and a run
# that ever ended on a queue entry or an error cannot change what the next
# cold start restores.
reseed() {
    adb_e shell am force-stop "$PKG"
    adb_e shell "run-as $PKG sh -c 'tar xzf /data/local/tmp/cs_seed.tgz'" >/dev/null
    sleep 1
}

# Media session state + metadata description of the podcasts session
# (97-media-session's parser).
session_state_and_meta() {
    adb_e shell dumpsys media_session | python3 -c '
import re, sys
txt = sys.stdin.read()
tail = ""
for m in re.finditer(r"com\.connor\.podcasts2[\s\S]*?(?=androidx\.media3\.session\.id\. com\.connor|$)", txt):
    tail = m.group(0)
st = re.search(r"state=PlaybackState \{state=(?:[A-Z_]+\()?(\d+)", tail)
md = re.search(r"metadata: size=(\d+), description=([^\n]*)", tail)
print(st.group(1) if st else "", (md.group(2).strip() if md else ""), "size=" + (md.group(1) if md else "0"))
'
}

# Tap the expanded player's transport play button: of the "Play" nodes in
# the dump, the one centered horizontally (rows' play icons sit at the right
# edge; the transport row is centered).
transport_play_xy() { # "x y" of the expanded player's transport play button
    local w
    w=$(e2e_disp_size | cut -d" " -f1)
    e2e_dump | E2E_W="$w" python3 -c '
import os, re, sys
xml = sys.stdin.read()
half = int(os.environ["E2E_W"]) / 2
best = None
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    if not re.search(r"content-desc=\"Play\"", tag):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    d = abs((x1 + x2) / 2 - half)
    if best is None or d < best[0]:
        best = (d, (x1 + x2) // 2, (y1 + y2) // 2)
if best is None:
    sys.exit("no Play button on screen")
print(best[1], best[2])
'
}
tap_transport_play() {
    local xy
    xy=$(transport_play_xy) || return 1
    adb_e shell input tap $xy
}
# "x y" of the mini player's own play button on the home screen: the
# rightmost "Play" node (the list rows' play icons sit further left on this
# wide window; the bar's is the last one).
bar_play_xy() {
    e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
best = None
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    if not re.search(r"content-desc=\"Play\"", tag):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    if best is None or x2 > best[0]:
        best = (x2, (x1 + x2) // 2, (y1 + y2) // 2)
if best is None:
    sys.exit("no Play button on screen")
print(best[1], best[2])
'
}

# --- leg A: cold start → bar → expand → play, with screenshots ---------------
# Prints "X Y": the bar title's center in this posture (the early-tap target).
cold_open_and_play() { # tag shot-function
    local tag="$1" shot="$2" first bounds state
    reseed
    sleep 1
    e2e_launch "$PKG/.MainActivity"
    sleep 2; dismiss_anr
    e2e_wait_text "$LAST_TITLE" 40                 # the bar is up
    e2e_assert_text "Play"                          # paused card, never surprise audio
    if e2e_text_on_screen "Pause"; then
        echo "e2e: FAIL — cold start began playing by itself" >&2; exit 1
    fi
    # Where the bar sits when it first appears = where it must stay once
    # artwork, counts and the live restore have landed (no layout shift).
    first=$(e2e_node_bounds "$LAST_TITLE")
    local xy bpxy
    xy=$(e2e_node_center "$LAST_TITLE")
    bpxy=$(bar_play_xy)
    "$shot" "$tag-1-home-mini-player"
    e2e_assert_status_bar_legible "$E2E_OUT/$tag-1-home-mini-player.png" "$tag home"
    e2e_tap_text "$LAST_TITLE"                     # tap the bar itself
    e2e_wait_text "Collapse" 30                    # expanded player
    e2e_assert_text "$POS_LABEL"                   # seek label reads the card's position
    "$shot" "$tag-2-player-expanded"
    e2e_assert_status_bar_legible "$E2E_OUT/$tag-2-player-expanded.png" "$tag player"
    local pxy
    pxy=$(transport_play_xy)
    tap_transport_play
    e2e_wait_text "Pause" 30                       # playing
    state=$(session_state_and_meta)
    case "$state" in "3 $LAST_TITLE,"*) ;; *)
        echo "e2e: FAIL — session not playing the last episode: [$state]" >&2; exit 1 ;;
    esac
    "$shot" "$tag-3-playing"
    e2e_assert_status_bar_legible "$E2E_OUT/$tag-3-playing.png" "$tag playing"
    adb_e shell input keyevent 4                   # collapse back to the list
    sleep 4                                        # let the home rows fully load
    e2e_wait_text "episodes" 20
    bounds=$(e2e_node_bounds "$LAST_TITLE")
    [ "$bounds" = "$first" ] || {
        echo "e2e: FAIL — mini player moved after load: $first → $bounds" >&2; exit 1
    }
    "$shot" "$tag-4-loaded"
    e2e_assert_status_bar_legible "$E2E_OUT/$tag-4-loaded.png" "$tag loaded"
    note "$tag: bar at [$bounds] before and after load; session ${state%% size=*}"
    # Early-tap targets for the bench in this posture: the bar's title, the
    # expanded player's transport play button, the bar's own play button.
    echo "$xy $pxy $bpxy" > "$E2E_OUT/$tag-targets.txt"
}

# --- leg B: the timed bench (device-side) ------------------------------------
cat > "$E2E_OUT/cs_bench.sh" <<'SH'
#!/system/bin/sh
# Cold-start interaction bench, run ON the device (nothing timed across adb).
# Args: PKG ACT ROWTITLE TITLE RUNS MODE [X Y [PX PY [BX BY]]]
#   MODE=late  : wait until the mini player is in a dump, then tap it
#   MODE=early : tap the bar at (X, Y) ~150 ms after the first frame, then
#                the expanded player's transport play button at (PX, PY)
#   MODE=eager : the mini player's own play button at (BX, BY) ~150 ms after
#                the first frame (no dumps at all): the fastest a user can
#                get from the icon to audio
# Prints one "run=... key=value" line per cold start, ms since launch:
#   first_frame_ms  (a) am start -W TotalTime
#   list_ms         (b) first dump (timed when it returns) with a row title
#   mini_ms         (c) ... with the mini player's episode title
#   tap_at_ms / expanded_ms (d) tap on the bar / first dump with "Collapse"
#   play_press_at_ms / playing_ms (e) press in the player / isPlaying
#   taps= presses=  how many attempts the tap / the press took (1 = first)
#   session_ms      first poll (250 ms) seeing the media session PAUSED/PLAYING:
#                   the live restore landing — when the bar appeared before v303
#   bar_x/bar_y     the bar title's center in this posture (early-tap target)
#   marker_*_ms     the app's own StartupTrace wall-clock markers (v303+):
#                   composition times under the dumps' ~1-3 s grain
P=$1; A=$2; ROW=$3; TITLE=$4; RUNS=$5; MODE=${6:-late}; EX=$7; EY=$8; PPX=$9; PPY=${10}; BPX=${11}; BPY=${12}
F=/data/local/tmp/cs_bench.xml
now() { date +%s%N; }
elapsed() { awk "BEGIN{printf \"%.0f\", ($1 - $2)/1000000}" "$1" "$2"; }
wall_elapsed() { awk "BEGIN{printf \"%.0f\", ($1 * 1000000 - $2)/1000000}" "$1" "$2"; }
# Android's mksh does 32-bit arithmetic — epoch nanoseconds wrap, so every
# comparison goes through awk too.
secs() { awk "BEGIN{printf \"%.0f\", ($1 - $2)/1000000000}" "$1" "$2"; }
# (a bare `print (x) < y` parses as an output redirection in awk)
within() { [ "$(awk "BEGIN{d=$1-$2; if (d < $3) print 1; else print 0}" "$1" "$2" "$3")" = 1 ]; } # NOW SINCE_NS LIMIT_NS
dump() { rm -f "$F"; uiautomator dump "$F" >/dev/null 2>&1; [ -f "$F" ]; }
# Center "x y" of the match whose center is nearest XTARGET (the transport
# play button is the horizontally centered "Play"; row play icons are not).
nearest() { # FILE PATTERN XTARGET
  # One node per line FIRST: a `[^>]*` regex over uiautomator's single
  # multi-KB line segfaults toybox grep on the API 35 emulator (bionic
  # regexec), which silently cost the tap its coordinates.
  tr '>' '\n' < "$1" | grep -F -- "$2" | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' |
    sed -E 's/^bounds="//; s/"$//; s/[][,]/ /g' | awk -v t="$3" 'NF==4 {cx=($1+$3)/2; cy=($2+$4)/2; d=cx-t; if (d<0) d=-d; if (best=="" || d<best) {best=d; x=cx; y=cy}} END{printf "%.0f %.0f\n", x, y}'
}
playing() { dumpsys media_session 2>/dev/null | grep -qE 'state=PlaybackState \{state=[A-Z_]*\(?3[,)]'; }
# The session holds the episode (PAUSED=2 after a restore, PLAYING=3) or is
# starting it (BUFFERING=6).
session_has_item() { dumpsys media_session 2>/dev/null | grep -qE 'state=PlaybackState \{state=[A-Z_]*\(?[23][,)]'; }
session_starting() { dumpsys media_session 2>/dev/null | grep -qE 'state=PlaybackState \{state=[A-Z_]*\(?[36][,)]'; }
marker() { # words before " at=" -> ms since launch, or "" (older builds log none)
  m=$(logcat -d -s StartupTrace 2>/dev/null | grep -o "$1"" at=[0-9]*" | head -1 | grep -oE '[0-9]+$')
  [ -n "$m" ] && wall_elapsed "$m" "$T0"
}
session_ms() { [ -f /data/local/tmp/cs_session ] && elapsed "$(cat /data/local/tmp/cs_session)" "$T0"; }
# The tap/press that DID it: the latest recorded device-clock time (ns,
# space separated) that is not after LIMIT ms since launch — a retry loop's
# later attempt may have landed after the effect an earlier one triggered.
last_before() { # "t1 t2 ..." LIMIT_MS
  for t in $1; do
    e=$(elapsed "$t" "$T0")
    [ "$e" -le "$2" ] && best=$e
  done
  echo "${best:-${e:-0}}"
}
WMW=$(wm size | grep -oE '[0-9]+x[0-9]+' | head -1 | cut -dx -f1)
i=0; FAILS=0
while [ "$i" -lt "$RUNS" ]; do
  i=$((i+1))
  am force-stop "$P"; sleep 2.5; logcat -c
  T0=$(now)
  OUT=$(am start -W -n "$P/$A")
  FIRST=$(echo "$OUT" | grep -oE 'TotalTime: [0-9]+' | grep -oE '[0-9]+')
  LIST=""; MINI=""; EXP=""; PLAY=""; PX=""; PY=""; X=""; Y=""; BX=""; BY=""
  TAPS=0; TAPS_T=""; PRESSES=0; PRESSES_T=""; PM=""
  # Parallel 250 ms poll of the media session: when the live player took
  # the episode (what the bar waited for before v303). Background subshell,
  # one line: the device clock when it first saw it.
  rm -f /data/local/tmp/cs_session
  ( while :; do if session_has_item; then date +%s%N > /data/local/tmp/cs_session; break; fi; sleep 0.25; done ) &
  POLLER=$!
  if [ "$MODE" != late ]; then
    # A tap 150 ms after the first frame, like a user who sees the bar
    # appear. The platform drops touches until the window takes input — on
    # a loaded emulator that can be a beat after the frame is reported
    # drawn — so a tap with no reaction within 1.5 s is tapped again (at
    # most 3 times, 3 s apart after the first). The reaction is the app's
    # own marker: the player composing (early) / the card taking the play
    # press (eager); older builds log neither and fall through to the dumps.
    m=""
    sleep 0.15
    while [ "$TAPS" -lt 3 ]; do
      TAPS_T="$TAPS_T $(now)"
      if [ "$MODE" = eager ]; then input tap "$BPX" "$BPY"; else input tap "$EX" "$EY"; fi
      TAPS=$((TAPS + 1)); W=$(now)
      WIN=3000000000; [ "$TAPS" = 1 ] && WIN=1500000000
      while within "$(now)" "$W" "$WIN"; do
        if [ "$MODE" = eager ]; then
          m=$(logcat -d -s StartupTrace 2>/dev/null | grep -oE "(play pressed on card|playing) at=[0-9]*" | head -1 | grep -oE '[0-9]+$')
        else
          m=$(logcat -d -s StartupTrace 2>/dev/null | grep -o "player composed at=[0-9]*" | head -1 | grep -oE '[0-9]+$')
        fi
        [ -n "$m" ] && break
        sleep 0.05
      done
      [ -n "$m" ] && break
      sleep 0.15
    done
    [ -n "$m" ] && [ "$MODE" = early ] && EXP=$(wall_elapsed "$m" "$T0")
  fi
  if [ "$MODE" = eager ]; then
    # A press on the card is honored when the restore lands (v303); the
    # session is PLAYING once the stream starts. No dumps, no settle.
    W=$(now)
    PM=""
    while within "$(now)" "$W" 25000000000; do
      PM=$(logcat -d -s StartupTrace 2>/dev/null | grep -o "playing at=[0-9]*" | head -1 | grep -oE '[0-9]+$')
      [ -n "$PM" ] && break
      sleep 0.15
    done
    kill "$POLLER" 2>/dev/null
    MKP=$(marker "player composed"); MKG=$(marker "playing")
    if [ -z "$PM" ]; then
      echo "run=$i mode=$MODE first_frame_ms=${FIRST:-?} tap_at_ms=$(last_before "$TAPS_T" 999999) taps=$TAPS playing_ms=timeout session_ms=$(session_ms) marker_mini_ms=$(marker "mini composed") marker_player_ms=$MKP marker_playing_ms=$MKG"
      FAILS=$((FAILS + 1)); continue
    fi
    PLAY=$(wall_elapsed "$PM" "$T0")
    echo "run=$i mode=$MODE first_frame_ms=${FIRST:-?} tap_at_ms=$(last_before "$TAPS_T" "${MKG:-$PLAY}") taps=$TAPS presses=1 playing_ms=$PLAY session_ms=$(session_ms) marker_mini_ms=$(marker "mini composed") marker_player_ms=$MKP marker_playing_ms=$MKG"
    continue
  fi
  # (b)/(c)/(d): one dump per poll, timed AFTER it returns (uiautomator
  # snapshots only once the UI went idle: the end of the dump is the
  # conservative "visible by").
  while [ "$MODE" != eager ]; do
    if dump; then
      N=$(now)
      if [ -z "$LIST" ] && grep -qF "text=\"$ROW\"" "$F"; then LIST=$(elapsed "$N" "$T0"); fi
      if [ -z "$MINI" ] && grep -qF "text=\"$TITLE\"" "$F"; then MINI=$(elapsed "$N" "$T0"); fi
      if [ -z "$EXP" ] && grep -qF 'content-desc="Collapse"' "$F"; then EXP=$(elapsed "$N" "$T0"); fi
      if [ "$MODE" = late ] && [ -n "$MINI" ]; then
        set -- $(nearest "$F" "text=\"$TITLE\"" 0); X=$1; Y=$2; BX=$1; BY=$2
      fi
      if [ -n "$EXP" ]; then
        set -- $(nearest "$F" 'content-desc="Play"' $((WMW / 2))); PX=$1; PY=$2
      fi
    fi
    N=$(now)
    # early: the marker says the player composed, but the dump that also
    # yields the settled play button can still catch the pane mid-slide —
    # keep dumping until both are in hand.
    if [ "$MODE" = late ]; then [ -n "$MINI" ] && [ -n "$X" ] && break; else [ -n "$EXP" ] && [ -n "$PX" ] && break; fi
    [ "$(secs "$N" "$T0")" -ge 30 ] && break
    sleep 0.1
  done
  if [ "$MODE" = late ]; then
    [ -n "$MINI" ] || { echo "run=$i mode=$MODE first_frame_ms=${FIRST:-?} list_ms=${LIST:-timeout} mini_ms=timeout"; kill "$POLLER" 2>/dev/null; FAILS=$((FAILS + 1)); continue; }
    TAPS_T="$(now)"; TAPS=1; input tap "$X" "$Y"
    while [ -z "$EXP" ]; do
      if dump; then
        N=$(now)
        if grep -qF 'content-desc="Collapse"' "$F"; then
          EXP=$(elapsed "$N" "$T0")
          set -- $(nearest "$F" 'content-desc="Play"' $((WMW / 2))); PX=$1; PY=$2
        fi
      fi
      N=$(now)
      [ "$(secs "$N" "$T0")" -ge 30 ] && break
      sleep 0.1
    done
  fi
  if [ -z "$EXP" ]; then
    kill "$POLLER" 2>/dev/null
    echo "run=$i mode=$MODE first_frame_ms=${FIRST:-?} list_ms=${LIST:-timeout} mini_ms=${MINI:-timeout} tap_at_ms=$(last_before "$TAPS_T" 999999) taps=${TAPS:-1} expanded_ms=timeout session_ms=$(session_ms)"
    FAILS=$((FAILS + 1)); continue
  fi
  [ -n "$PX" ] || { echo "run=$i mode=$MODE expanded_ms=$EXP error=no-play-button"; kill "$POLLER" 2>/dev/null; exit 1; }
  # (e) The play press. Verified through the app's own isPlaying marker
  # (media session PLAYING/BUFFERING on builds without it): a press the
  # player did not take within 3 s is pressed again, at most 3 times.
  while [ "$PRESSES" -lt 3 ]; do
    PRESSES_T="$PRESSES_T $(now)"; input tap "$PX" "$PY"; PRESSES=$((PRESSES + 1)); W=$(now)
    PM=""
    while within "$(now)" "$W" 3000000000; do
      PM=$(logcat -d -s StartupTrace 2>/dev/null | grep -o "playing at=[0-9]*" | head -1 | grep -oE '[0-9]+$')
      [ -n "$PM" ] && break
      session_starting && break
      sleep 0.15
    done
    [ -n "$PM" ] && break
    session_starting && break
    sleep 0.2
  done
  if [ -n "$PM" ]; then
    PLAY=$(wall_elapsed "$PM" "$T0")
  else
    while :; do
      N=$(now)
      if playing; then PLAY=$(elapsed "$N" "$T0"); break; fi
      [ "$(secs "$N" "$T0")" -ge 45 ] && break
      sleep 0.1
    done
  fi
  sleep 0.3; kill "$POLLER" 2>/dev/null
  [ -n "$PLAY" ] || FAILS=$((FAILS + 1))
  MKP=$(marker "player composed"); MKG=$(marker "playing")
  echo "run=$i mode=$MODE first_frame_ms=${FIRST:-?} list_ms=${LIST:-timeout} mini_ms=${MINI:-timeout} tap_at_ms=$(last_before "$TAPS_T" "${MKP:-$EXP}") taps=${TAPS:-1} expanded_ms=$EXP play_press_at_ms=$(last_before "$PRESSES_T" "${MKG:-999999}") presses=$PRESSES playing_ms=${PLAY:-timeout} session_ms=$(session_ms) bar_x=$BX bar_y=$BY marker_mini_ms=$(marker "mini composed") marker_player_ms=$MKP marker_playing_ms=$MKG"
done
[ "$FAILS" -eq 0 ]
SH
adb_e push "$E2E_OUT/cs_bench.sh" /data/local/tmp/cs_bench.sh >/dev/null

run_bench() { # tag mode [x y]
    local tag="$1" mode="$2" out
    reseed
    sleep 1
    out=$(adb_e shell "sh /data/local/tmp/cs_bench.sh $PKG $NS.MainActivity '$ROW_TITLE' '$LAST_TITLE' $RUNS $mode ${3:-} ${4:-} ${5:-} ${6:-} ${7:-} ${8:-}" |
        tr -d '\r' | tee "$E2E_OUT/bench-$tag-$mode.txt")
    python3 - "$E2E_OUT/bench-$tag-$mode.txt" "$tag $mode" "$MINI_LAG_MS" "$EXPAND_MS" "$PLAY_MS" "$TOTAL_MS" <<'PY' || return 1
import re, statistics, sys
path, tag, lag, expand, play, total = sys.argv[1:7]
lag, expand, play, total = map(int, (lag, expand, play, total))
rows = [dict(re.findall(r"(\w+)=(\S+)", l)) for l in open(path) if l.startswith("run=")]
mode = tag.split()[-1]
NA = (None, "timeout", "?", "")
def med(key):
    vals = [int(r[key]) for r in rows if r.get(key) not in NA]
    return int(statistics.median(vals)) if vals else None
def fmt(v): return "-" if v is None else str(v)
def lag_of(a, b):
    vals = [int(r[b]) - int(r[a]) for r in rows if r.get(a) not in NA and r.get(b) not in NA]
    return int(statistics.median(vals)) if vals else None
first, lst, mini = med("first_frame_ms"), med("list_ms"), med("mini_ms")
exp, exp_dump = med("expanded_ms"), lag_of("tap_at_ms", "expanded_ms")           # dump-confirmed
exp_app = lag_of("tap_at_ms", "marker_player_ms")                               # app marker
playg, play_lag = med("playing_ms"), lag_of("play_press_at_ms", "playing_ms")    # app marker / session polls
mini_lag = lag_of("first_frame_ms", "marker_mini_ms")                           # app marker
print(f"cold-start bench [{tag}] medians over {len(rows)} runs (ms since launch):")
print(f"  (a) first frame       {fmt(first)}")
if mode == "late":
    print(f"  (b) list usable (dump) {fmt(lst)}")
    print(f"  (c) mini player (dump) {fmt(mini)}   ·  composed (marker) {fmt(med('marker_mini_ms'))}, "
          f"{fmt(mini_lag)} after first frame (limit {lag})")
if mode == "eager":
    print(f"  (d)+(e) bar play→playing {fmt(lag_of('tap_at_ms', 'playing_ms'))} (tapped at {fmt(med('tap_at_ms'))}, "
          f"taps median {fmt(med('taps'))}; limit {play})")
else:
    print(f"  (d) tap→player        {fmt(exp_app)} (marker; tapped at {fmt(med('tap_at_ms'))}, limit {expand})"
          f"   · on screen by (dump) +{fmt(exp_dump)} → {fmt(exp)}")
    print(f"  (e) press→playing     {fmt(play_lag)} (pressed at {fmt(med('play_press_at_ms'))}, limit {play})")
print(f"  total to interactive  {fmt(playg)} (limit {total})")
print(f"  live restore landed   {fmt(med('session_ms'))} (media session PAUSED/PLAYING, 250 ms polls)")
problems = []
need = ["first_frame_ms", "playing_ms"] + (["list_ms", "mini_ms", "marker_mini_ms"] if mode == "late" else [])
if mode == "early":
    need += ["expanded_ms", "marker_player_ms"]
if mode == "late":
    need += ["marker_player_ms"]
missing = [r.get("run") for r in rows if any(r.get(k) in NA for k in need)]
if missing:
    problems.append(f"runs timed out or logged no marker: {missing}")
if mode == "late" and mini_lag is not None and mini_lag > lag:
    problems.append(f"mini player composed {mini_lag} ms after first frame > {lag}")
if mode == "early" and exp_app is not None and exp_app > expand:
    problems.append(f"tap→player {exp_app} ms > {expand}")
if play_lag is not None and play_lag > play:
    problems.append(f"play→playing {play_lag} ms > {play}")
if mode == "eager":
    tl = lag_of("tap_at_ms", "playing_ms")
    if tl is not None and tl > play:
        problems.append(f"bar play tap→playing {tl} ms > {play}")
if playg is not None and playg > total:
    problems.append(f"total {playg} ms > {total}")
if problems:
    print("e2e: FAIL — cold-start interaction over threshold: " + "; ".join(problems), file=sys.stderr)
    sys.exit(1)
PY
    note "$tag $mode: $(grep -c '^run=' "$E2E_OUT/bench-$tag-$mode.txt") runs"
}

cold_open_and_play unfolded e2e_screenshot_matching_display
read -r BAR_X BAR_Y PLAY_X PLAY_Y BPLAY_X BPLAY_Y < "$E2E_OUT/unfolded-targets.txt"
note "unfolded targets: bar $BAR_X $BAR_Y, player play $PLAY_X $PLAY_Y, bar play $BPLAY_X $BPLAY_Y"
run_bench unfolded late
run_bench unfolded early "$BAR_X" "$BAR_Y" "$PLAY_X" "$PLAY_Y"
run_bench unfolded eager "$BAR_X" "$BAR_Y" "$PLAY_X" "$PLAY_Y" "$BPLAY_X" "$BPLAY_Y"

# --- fold leg: same bench on the cover display --------------------------------
if e2e_is_fold_avd; then
    e2e_set_posture CLOSED
    note "folded: $(adb_e shell wm size | tr -d '\r')"
    cold_open_and_play folded e2e_shot_active_display
    read -r BAR_X BAR_Y PLAY_X PLAY_Y BPLAY_X BPLAY_Y < "$E2E_OUT/folded-targets.txt"
    note "folded targets: bar $BAR_X $BAR_Y, player play $PLAY_X $PLAY_Y, bar play $BPLAY_X $BPLAY_Y"
    run_bench folded late
    run_bench folded early "$BAR_X" "$BAR_Y" "$PLAY_X" "$PLAY_Y"
    run_bench folded eager "$BAR_X" "$BAR_Y" "$PLAY_X" "$PLAY_Y" "$BPLAY_X" "$BPLAY_Y"
    e2e_set_posture OPENED
else
    note "not a fold AVD — single posture"
fi

# Leave the next scenario a pristine app (it pm-clears anyway; belt and braces).
adb_e shell am force-stop "$PKG"
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell rm -f /data/local/tmp/cs_bench.sh /data/local/tmp/cs_seed.tgz /data/local/tmp/cs_bench.xml
note "cold-start interaction bench passed"
