#!/usr/bin/env bash
# podcasts: last-played episode survives app restart + app update (regression
# for the 2026-11 "opened the app and it said nothing playing" bug).
#
# The now-playing bar is derived from the live MediaController, which starts
# empty in a fresh process — nothing used to tell the app WHAT to restore.
# LastPlayedStore is the durable pointer; PlayerConnection restores the
# episode paused at its saved position when the app opens.
#
# Verifies against a fresh emulator:
#   1. play an episode ~5 s, pause, force-stop the app (process death = the
#      overnight kill Android does), relaunch → miniplayer shows the episode
#      PAUSED at the saved position (player screen reads 0:0X)
#   2. install -r the APK over itself (simulated app UPDATE, data retained),
#      relaunch → episode still restored paused
#   3. play a 3 s episode to the end (finished), force-stop, relaunch →
#      restore correctly shows nothing (finished episodes restore nothing,
#      per Connor's 2026-11 choice — and the pointer is never cleared)
#
# Fixture: two real wavs served over loopback via `adb reverse` (streaming,
# same as 10-queue). 60 s keeps the first episode playing through the test
# (legs play ~6 s + ~8 s cumulatively); 3 s plays through to STATE_ENDED for
# the finished leg.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1

# Center of the Nth node (1-based) whose text/content-desc contains TARGET —
# e2e_node_center always returns the first match, which is ambiguous when the
# miniplayer's play button (content-desc "Play") is on screen alongside the
# episode rows' play icons (content-desc "Play" too).
e2e_node_center_nth() { # TARGET N
    e2e_dump | E2E_TARGET="$1" E2E_N="$2" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
nth = int(os.environ["E2E_N"])
seen = 0
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target not in (tm and tm.group(1), dm and dm.group(1)):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    seen += 1
    if seen < nth:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    sys.exit(0)
sys.exit(f"node not found: {target} #{nth}")
'
}

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E Remember</title>
  <item>
    <title>E2E Remember Me</title>
    <guid>rm-1</guid>
    <itunes:duration>60</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/rm-1.wav" type="audio/wav" length="5292104"/>
  </item>
  <item>
    <title>E2E Short One</title>
    <guid>rm-2</guid>
    <itunes:duration>3</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/rm-2.wav" type="audio/wav" length="265308"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/rm-1.wav" "$FIXTURE_DIR/rm-2.wav" <<'EOF'
import wave, math, struct, sys
for path, hz, sec in (sys.argv[1], 520, 60), (sys.argv[2], 660, 3):
    w = wave.open(path, "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * sec):
        frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * hz * i / 44100)))
    w.writeframes(bytes(frames)); w.close()
EOF

python3 -m http.server 8123 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8123 tcp:8123

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Remember" 30

e2e_tap_text "E2E Remember"
e2e_wait_text "E2E Remember Me" 30
e2e_wait_text "E2E Short One" 15

# nothing playing yet: no miniplayer, no Pause button on screen
if e2e_text_on_screen "Pause"; then
    echo "e2e: FAIL — Pause visible before anything was played" >&2
    exit 1
fi

# --- leg 1: play ~5 s, force-stop (process death), relaunch -----------------
# Row play icon: combine the icon's X (first Play node = top row, no
# miniplayer exists yet) with the target row's Y (same trick as 10-queue.sh).
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Remember Me" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30           # full player is up, playing
sleep 6                                # past the 5 s position-save tick
adb_e shell input keyevent 4          # collapse to home; miniplayer shows
e2e_wait_text "Pause" 10              # desc says Pause ⇔ playing
e2e_tap_text "Pause"                  # clean pause → immediate position save
e2e_wait_text "Play" 10               # button flips to Play ⇔ paused

# The pointer + position must already be on disk before we kill the process
# (SharedPreferences apply() flushes async — poll briefly).
POS_OK=""
for i in $(seq 1 20); do
    POS_JSON=$(adb_e shell run-as "$PKG" cat shared_prefs/episodes.xml 2>/dev/null || true)
    # quotes are &quot;-escaped inside the prefs XML; [^0-9]+ bridges that
    # and still fails on positionMs=0 (the digit 0 stops the span)
    if echo "$POS_JSON" | grep -qE 'positionMs[^0-9]+[1-9][0-9]+'; then
        POS_OK=1
        POS_MS=$(echo "$POS_JSON" | grep -oE 'positionMs[^0-9]+[0-9]+' | head -1 | grep -oE '[0-9]+$')
        echo "saved positionMs: $POS_MS"
        break
    fi
    sleep 1
done
[ -n "$POS_OK" ] || {
    echo "e2e: FAIL — no nonzero positionMs persisted in episodes prefs" >&2
    exit 1
}
adb_e shell am force-stop "$PKG"      # the overnight process death
sleep 2
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "E2E Remember" 30

# THE FIX: miniplayer is back, showing the episode, PAUSED (no surprise audio)
e2e_wait_text "E2E Remember Me" 15
e2e_assert_text "Play"                # paused, ready to continue
if e2e_text_on_screen "Pause"; then
    echo "e2e: FAIL — restored episode started playing by itself" >&2
    exit 1
fi
e2e_screenshot 01-restored-after-force-stop

# restored position: open the player and require the exact m:ss label the
# saved positionMs formats to (floor, same as formatMs) — proves the position
# came back from disk, not just the episode title
e2e_tap_text "E2E Remember Me"
e2e_wait_text "Collapse" 10
POS_LABEL=$(python3 -c "ms=$POS_MS//1000; print(f'{ms//60}:{ms%60:02d}')")
e2e_assert_text "$POS_LABEL"
e2e_screenshot 02-restored-position
note "episode restored paused at saved position ($POS_LABEL) after force-stop"
adb_e shell input keyevent 4          # back to home
sleep 1

# --- leg 2: app UPDATE (install -r over the running install) ----------------
adb_e install -r "$E2E_APK" >/dev/null
sleep 2                                # package replace kills the process
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "E2E Remember" 30
e2e_wait_text "E2E Remember Me" 15    # survived the update
e2e_assert_text "Play"                 # still paused, not auto-playing
if e2e_text_on_screen "Pause"; then
    echo "e2e: FAIL — restored episode playing after update" >&2
    exit 1
fi
e2e_screenshot 03-restored-after-update
note "episode restored after app update (install -r)"
e2e_tap_text "E2E Remember Me"
e2e_wait_text "Collapse" 10
adb_e shell input keyevent 4          # back to home
sleep 1

# --- leg 3: resume position survives a kill MID-PLAYBACK (no pause) --------
# The 2026-11-09 bug: Connor's episode reopened at 0:00 after the process
# died while playing. The save path looked fine (5 s ticks), but the
# RESTORE's own playbackParameters set fired a saveCurrent that read the
# controller's not-yet-loaded position (0) and clobbered the stored one —
# so the SECOND open resumed from 0. Regression: play, never pause,
# force-stop (the exact overnight shape), relaunch, require the persisted
# position (read from prefs, non-zero) to be the restored position AND to
# survive the restore untouched.
e2e_tap_text "E2E Remember"
e2e_wait_text "E2E Remember Me" 15
ROW_Y=$(e2e_node_center "E2E Remember Me" | cut -d" " -f2)
for N in 1 2 3; do
    PLAY_X=$(e2e_node_center_nth "Play" "$N" | cut -d" " -f1)
    adb_e shell input tap "$PLAY_X" "$ROW_Y"
    if e2e_wait_text "Collapse" 5; then break; fi
    [ "$N" = 3 ] && {
        echo "e2e: FAIL — could not start playback for the mid-play kill" >&2
        exit 1
    }
done
sleep 8                                # ≥1 five-second position-save tick
adb_e shell am force-stop "$PKG"       # kill MID-PLAYBACK: no pause, no save
sleep 2
# The last tick save is what's on disk; must be non-zero.
NO_PAUSE_MS=""
for i in $(seq 1 20); do
    P=$(adb_e shell run-as "$PKG" cat shared_prefs/episodes.xml 2>/dev/null \
        | grep -oE 'positionMs[^0-9]+[0-9]+' | head -1 | grep -oE '[0-9]+$' || true)
    if [ -n "$P" ] && [ "$P" -ge 5000 ]; then NO_PAUSE_MS=$P; break; fi
    sleep 1
done
[ -n "$NO_PAUSE_MS" ] || {
    echo "e2e: FAIL — no ≥5s position persisted after mid-playback kill" >&2
    exit 1
}
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "E2E Remember Me" 30
e2e_assert_text "Play"                 # restored paused
e2e_tap_text "E2E Remember Me"
e2e_wait_text "Collapse" 10
NP_LABEL=$(python3 -c "ms=$NO_PAUSE_MS//1000; print(f'{ms//60}:{ms%60:02d}')")
e2e_assert_text "$NP_LABEL"
# The restore must not have clobbered it back to 0 (the bug's exact damage:
# pos was rewritten to 0 milliseconds after the restore event).
POST_MS=$(adb_e shell run-as "$PKG" cat shared_prefs/episodes.xml 2>/dev/null \
    | grep -oE 'positionMs[^0-9]+[0-9]+' | head -1 | grep -oE '[0-9]+$' || true)
[ -n "$POST_MS" ] && [ "$POST_MS" -ge 5000 ] || {
    echo "e2e: FAIL — restore clobbered positionMs ($POST_MS); bug regression" >&2
    exit 1
}
e2e_screenshot 06-restored-mid-play-kill
note "mid-playback kill resumed at $NP_LABEL and kept positionMs=$POST_MS after restore"
adb_e shell input keyevent 4
sleep 1

# --- leg 4: finished episode restores NOTHING (pointer kept, not cleared) ---
# Since v90 keep-current, playing Short One while the restored Remember Me
# is loaded QUEUES Remember Me; when the 3 s Short One ends, the queue
# advance legitimately RESUMES Remember Me, so the pointer moves forward to
# it and the relaunch restores Remember Me paused. The leg's core claim is
# unchanged: the FINISHED episode (Short One) restores nothing.
e2e_tap_text "E2E Remember"
e2e_wait_text "E2E Short One" 15
# The restored miniplayer's play button (desc "Play") and the rows' play
# icons (desc "Play") are BOTH on screen now. Tap a row play icon and verify
# it actually started playback ("Collapse" = full player opened); if not,
# the first match was the miniplayer button — try the next one.
ROW_Y=$(e2e_node_center "E2E Short One" | cut -d" " -f2)
for N in 1 2 3; do
    PLAY_X=$(e2e_node_center_nth "Play" "$N" | cut -d" " -f1)
    adb_e shell input tap "$PLAY_X" "$ROW_Y"
    if e2e_wait_text "Collapse" 5; then break; fi
    [ "$N" = 3 ] && {
        echo "e2e: FAIL — could not start E2E Short One" >&2
        exit 1
    }
done
sleep 8                                # 3 s episode ends → advance resumes Remember Me
e2e_screenshot 04-short-finished
adb_e shell input keyevent 4
sleep 1
adb_e shell am force-stop "$PKG"
sleep 2
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "E2E Remember" 30
sleep 2                                # give the restore path time to decide
if e2e_text_on_screen "E2E Short One"; then
    echo "e2e: FAIL — finished episode was restored on open" >&2
    exit 1
fi
# Remember Me resumed from the queue after Short One finished (keep-current
# + auto-advance), so IT is the restored last-played now.
e2e_assert_text "E2E Remember Me"
e2e_screenshot 05-finished-restores-nothing
note "finished episode restored nothing; pointer kept (not cleared)"

echo "e2e: PASS — last-played survives restart + update; finished restores nothing"
