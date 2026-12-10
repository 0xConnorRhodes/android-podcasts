#!/usr/bin/env bash
# podcasts: the assistant's remote "play" command (the Music Player pattern) —
# the assistant launcher fires the launcher's `intent` at
# com.connor.podcasts.remote.RemoteCommandActivity with
# --es cmd '{"action":"play"}' --es command_id <id>; the app opens and
# resumes the last-played episode at its saved position, cold process
# included. Regression scenario: none of this exists before the remote
# front door lands (the component is missing, so the command never runs).
#
#   1. subscribe + play the fixture episode ~6 s, pause (position saved)
#   2. force-stop the app (process death), adb root (the activity is
#      guarded by the Forge signature permission — same as the music
#      player), fire the EXACT intent spec the launcher builds
#   3. assert: RemoteCommand logcat line status=started, the media session
#      reaches PLAYING with the episode title, the app is up with the
#      miniplayer playing (Pause desc), and the persisted positionMs
#      advances past the saved one
#
# Fixture: 60 s wav over loopback (streaming, same as 35-remember-last).
# Port 8129 (own port — stray 8123 squatters, 8128 is 97-media-session's).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
NS="${E2E_NS:-$PKG}"
COMMAND_ID="e2e-remote-$(date +%s)"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

# PlaybackState (state number + positionMs) of the podcasts media session,
# the LAST record for the package (STATE_PLAYING=3, STATE_PAUSED=2).
session_state_pos() {
    adb_e shell dumpsys media_session | python3 -c '
import re, sys
txt = sys.stdin.read()
tail = ""
for m in re.finditer(r"com\.connor\.podcasts2[\s\S]*?(?=androidx\.media3\.session\.id\. com\.connor|$)", txt):
    tail = m.group(0)
st = re.search(r"state=PlaybackState \{state=(?:[A-Z_]+\()?(\d+)", tail)
pos = re.search(r"position=(-?\d+)", tail)
print(st.group(1) if st else "", pos.group(1) if pos else "")
'
}

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E Remote Show</title>
  <item>
    <title>E2E Remote Episode</title>
    <guid>remote-1</guid>
    <itunes:duration>60</itunes:duration>
    <enclosure url="http://127.0.0.1:8129/remote-1.wav" type="audio/wav" length="5292104"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR/remote-1.wav" <<'EOF'
import wave, math, struct, sys
w = wave.open(sys.argv[1], "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 60):
    frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * 520 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF

python3 -m http.server 8129 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8129 tcp:8129

adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'http://127.0.0.1:8129/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Remote Show" 30
e2e_tap_text "E2E Remote Show"
e2e_wait_text "E2E Remote Episode" 30

# play ~6 s, pause → position on disk (same legs as 35-remember-last)
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Remote Episode" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
sleep 6
adb_e shell input keyevent 4
e2e_wait_text "Pause" 10
e2e_tap_text "Pause"
e2e_wait_text "Play" 10

SAVED_MS=""
for i in $(seq 1 20); do
    P=$(adb_e shell run-as "$PKG" cat shared_prefs/episodes.xml 2>/dev/null \
        | grep -oE 'positionMs[^0-9]+[0-9]+' | head -1 | grep -oE '[0-9]+$' || true)
    if [ -n "$P" ] && [ "$P" -gt 3000 ]; then SAVED_MS="$P"; break; fi
    sleep 1
done
[ -n "$SAVED_MS" ] || { echo "e2e: FAIL — no nonzero position saved before the remote command" >&2; exit 1; }
note "saved positionMs=$SAVED_MS; force-stopping and firing the remote play"

# --- the remote command, exactly what the launcher delivers --------------------
adb_e shell am force-stop "$PKG"
sleep 1
adb_e root >/dev/null 2>&1; sleep 2; adb_e wait-for-device
# adb root restarted adbd: reversals are dropped, and the resumed episode
# streams over this one.
adb_e reverse tcp:8129 tcp:8129
adb_e logcat -c

# One device-side command string, payload single-quoted: bare double quotes
# would split the JSON on its spaces (see adb-shell-json learning). Full
# class path (com.connor.podcasts.remote.*), not pkg/.Class — the e2etest
# applicationIdSuffix would break the shorthand.
adb_e shell "am start -n $PKG/com.connor.podcasts.remote.RemoteCommandActivity \
    -a com.connor.podcasts2.remote.COMMAND \
    --es cmd '{\"action\":\"play\"}' \
    --es command_id $COMMAND_ID"

# the command activity's own result line (RemoteCommand logcat)
i=0
until adb_e logcat -d -s RemoteCommand:* 2>/dev/null | grep -q "status=started"; do
    [ "$i" -lt 40 ] || { echo "scenario: remote command never reported started" >&2
                         adb_e logcat -d -s RemoteCommand:* | tail -5 >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
note "cold intent -> command started ($((i))s)"

# session reaches PLAYING with the episode's metadata
STATE=""; META_OK=""
for i in $(seq 1 30); do
    OUT=$(session_state_pos)
    STATE=${OUT%% *}
    if [ "$STATE" = "3" ]; then
        if adb_e shell dumpsys media_session | grep -q "E2E Remote Episode"; then META_OK=1; fi
        break
    fi
    sleep 1
done
[ "$STATE" = "3" ] || { echo "e2e: FAIL — session never PLAYING after remote play (last state=$STATE)" >&2; exit 1; }
[ -n "$META_OK" ] || { echo "e2e: FAIL — session metadata missing the episode title" >&2; exit 1; }
note "session PLAYING with episode metadata"

# the app opened: miniplayer playing (desc says Pause ⇔ playing)
e2e_wait_text "Pause" 20

# persisted position advances past the saved one (the 5 s tick + the
# immediate on-playing save write through)
POS_ADV=""
for i in $(seq 1 20); do
    P=$(adb_e shell run-as "$PKG" cat shared_prefs/episodes.xml 2>/dev/null \
        | grep -oE 'positionMs[^0-9]+[0-9]+' | head -1 | grep -oE '[0-9]+$' || true)
    if [ -n "$P" ] && [ "$P" -gt "$SAVED_MS" ]; then POS_ADV="$P"; break; fi
    sleep 1
done
[ -n "$POS_ADV" ] || { echo "e2e: FAIL — position never advanced past $SAVED_MS after remote play" >&2; exit 1; }
note "position advanced: saved=$SAVED_MS -> $POS_ADV"
e2e_screenshot 01-remote-play-resumed

adb_e logcat -d -b crash > "$E2E_OUT/crash.log" 2>&1 || true
note "PASS — remote play resumed the last episode at its saved position"
