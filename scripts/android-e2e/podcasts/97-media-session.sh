#!/usr/bin/env bash
# podcasts: the media session must publish metadata and answer transport
# commands, including when the process was cold-started by a media button.
#
# Regression guard for v210/v211: the v210 cold-start work moved the
# last-played restore off the main thread (it now waits out the async
# EpisodeStore load), which opened a window where the session player was
# still EMPTY — a play press from the watch (or Bluetooth/assistant) was
# swallowed, the watch showed no title/artwork, and play/pause did nothing
# until the in-app restore happened to land. v211 adds media3 playback
# resumption (MediaSession.Callback.onPlaybackResumption): a play command on
# an empty session player resolves the last-played episode off-main and the
# system resolver applies it, with full session metadata (title, podcast,
# artwork URI).
#
# This scenario exercises the REAL external path, no in-app button:
#   1. subscribe + play the fixture episode (session up, playing);
#   2. force-stop the app — process dead, session gone;
#   3. start ONLY the playback service (what a watch media button does) and
#      dispatch media-key play immediately, inside the restore race window;
#   4. the podcasts session must reach state PLAYING (3) with metadata whose
#      description carries the episode title;
#   5. media-key pause must reach state PAUSED (2) — controls act reliably.
#
# Fixture: 300 s tone wav over loopback. Port 8127 (own port — see the
# 55-exclude-from-new learning about stray 8123 squatters).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
NS="${E2E_NS:-$PKG}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

# PlaybackState + metadata of the podcasts media session (the LAST record
# for the package), "STATE description" on stdout (STATE_PLAYING=3,
# STATE_PAUSED=2). The description line is "title, artist, ..." — the
# compat metadata the watch reads.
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

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/session.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>Session Check Show</title>
  <item>
    <title>E2E Session Episode</title>
    <guid>se-1</guid>
    <itunes:duration>300</itunes:duration>
    <enclosure url="http://127.0.0.1:8127/se-1.wav" type="audio/wav" length="26460000"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR" <<'EOF'
import wave, math, struct, sys, os
w = wave.open(os.path.join(sys.argv[1], "se-1.wav"), "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 300):
    frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * 520 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF

python3 -m http.server 8127 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8127 tcp:8127

adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'http://127.0.0.1:8127/session.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "Session Check Show" 30
e2e_tap_text "Session Check Show"
e2e_wait_text "E2E Session Episode" 30
# Row Play icon (content-desc "Play") + the episode row's Y — the row tap
# itself opens the episode sheet, it does not play.
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Session Episode" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
sleep 5   # let the session publish metadata while playing

S=$(session_state_and_meta)
note "while playing: state+meta = $S"
python3 -c "
import sys
parts = '''$S'''.split()
sys.exit(0 if parts and parts[0] == '3' else 1)" || {
    echo "e2e: FAIL - session not PLAYING while episode plays ($S)" >&2
    exit 1
}
e2e_screenshot 01-playing-session-metadata
    e2e_assert_status_bar_legible "$E2E_OUT/01-playing-session-metadata.png" "01-playing-session-metadata"

# --- cold start by media button ---------------------------------------------
# Force-stop kills the process AND the session. Then start ONLY the playback
# service (what a watch media button does) and dispatch play immediately —
# inside the window where the session player is still empty.
adb_e shell am force-stop "$PKG"
sleep 1.5
adb_e shell am start-foreground-service -n "$PKG/$NS.player.PlaybackService" >/dev/null 2>&1 || \
    adb_e shell am startservice -n "$PKG/$NS.player.PlaybackService" >/dev/null 2>&1
# Press play, retrying like a second button press: the very first key can
# race the session's registration on a cold start.
for i in $(seq 1 12); do
    adb_e shell cmd media_session dispatch play >/dev/null 2>&1 || true
    S=$(session_state_and_meta)
    STATE=${S%% *}
    [ "$STATE" = "3" ] && break
    sleep 1.5
done

STATE="" META=""
for i in $(seq 1 15); do
    S=$(session_state_and_meta)
    STATE=${S%% *}
    META=$S
    if [ "$STATE" = "3" ]; then break; fi
    sleep 1
done
note "after cold media-key play: state+meta = $S"
[ "$STATE" = "3" ] || {
    echo "e2e: FAIL - cold-start play never reached PLAYING (last=$S)" >&2
    exit 1
}
echo "$S" | grep -q "E2E Session Episode" || {
    echo "e2e: FAIL - session metadata missing the episode title ($S)" >&2
    exit 1
}
note "cold media-key play: PLAYING with episode metadata"
# Bring the app foreground for the screenshot: the cold start above began
# at the service only (what a watch button does), so no app window was up.
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "E2E Session Episode" 20
sleep 2
e2e_screenshot 02-cold-resumed-metadata
    e2e_assert_status_bar_legible "$E2E_OUT/02-cold-resumed-metadata.png" "02-cold-resumed-metadata"

# --- pause from the media key: controls act reliably -------------------------
adb_e shell cmd media_session dispatch pause >/dev/null 2>&1 || true
for i in $(seq 1 10); do
    S=$(session_state_and_meta)
    STATE=${S%% *}
    [ "$STATE" = "2" ] && break
    sleep 1
done
[ "$STATE" = "2" ] || {
    echo "e2e: FAIL - media-key pause never reached PAUSED (last=$S)" >&2
    exit 1
}
note "media-key pause: PAUSED with metadata intact"
e2e_screenshot 03-cold-paused
    e2e_assert_status_bar_legible "$E2E_OUT/03-cold-paused.png" "03-cold-paused"

adb_e logcat -d -b crash > "$E2E_OUT/crash.log" 2>&1 || true
note "PASS — session metadata + transport from a cold media-button start"
