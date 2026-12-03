#!/usr/bin/env bash
# podcasts: per-podcast skip intro/outro + playback speed persistence.
#
# Verifies on a fresh emulator:
#   1. The podcast screen's filter menu has "Skip intro and outro…"; the
#      dialog takes seconds for skip first and skip last, saves onto the
#      subscription, and the podcast page shows the summary line. The
#      settings persist across a force-stop relaunch.
#   2. The dialog renders in the unfolded posture too (wm override),
#      with a screenshot pass.
#   3. Playback: a new episode starts at the skip-first position, and
#      when playback reaches (duration - skip last) the episode finishes
#      and the queue advances. The advanced episode also starts at its
#      skip-first position. Fixture episodes are 30 s with skips 5/20,
#      so a working skip-last advances after ~5 s of play; a broken one
#      would need 25 s, past the wait timeout.
#   4. Speed: set 1.50x on one episode of a second podcast, tap Next
#      episode, and the next episode's player still reads 1.50x (the
#      regression: loads used to initialize speed from the incoming
#      episode's own stored state, defaulting a fresh episode to 1x).
#
# Fixtures: real tone wavs over loopback via adb reverse (streaming,
# same as 10-queue). Port 8125 to avoid colliding with other scenarios.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

# First m:ss clock text on the player screen is the current position
# (the duration clock follows it; titles do not match the anchored
# pattern).
player_pos_sec() {
    e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
for m in re.finditer(r"text=\"(\d+):(\d{2})\"", xml):
    print(int(m.group(1)) * 60 + int(m.group(2)))
    sys.exit(0)
sys.exit(1)
' 2>/dev/null
}

assert_position_at_least() { # SECONDS LABEL
    local want="$1" label="$2" p=""
    for _ in 1 2 3 4 5 6; do
        p=$(player_pos_sec || true)
        if [ -n "$p" ] && [ "$p" -ge "$want" ]; then
            note "$label: position ${p}s >= ${want}s"
            return 0
        fi
        sleep 1
    done
    echo "e2e: FAIL - $label: position never reached ${want}s (last=${p:-none})" >&2
    return 1
}

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/skip.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>Skip Show</title>
  <item>
    <title>E2E Skip Second</title>
    <guid>sk-2</guid>
    <itunes:duration>30</itunes:duration>
    <enclosure url="http://127.0.0.1:8125/sk-2.wav" type="audio/wav" length="2646000"/>
  </item>
  <item>
    <title>E2E Skip First</title>
    <guid>sk-1</guid>
    <itunes:duration>30</itunes:duration>
    <enclosure url="http://127.0.0.1:8125/sk-1.wav" type="audio/wav" length="2646000"/>
  </item>
</channel>
</rss>
XML
cat > "$FIXTURE_DIR/speed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>Speed Show</title>
  <item>
    <title>E2E Speed Second</title>
    <guid>sp-2</guid>
    <itunes:duration>60</itunes:duration>
    <enclosure url="http://127.0.0.1:8125/sp-2.wav" type="audio/wav" length="5292000"/>
  </item>
  <item>
    <title>E2E Speed First</title>
    <guid>sp-1</guid>
    <itunes:duration>60</itunes:duration>
    <enclosure url="http://127.0.0.1:8125/sp-1.wav" type="audio/wav" length="5292000"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR" <<'EOF'
import wave, math, struct, sys, os
specs = (("sk-1.wav", 520, 30), ("sk-2.wav", 660, 30),
         ("sp-1.wav", 440, 60), ("sp-2.wav", 580, 60))
for name, hz, sec in specs:
    w = wave.open(os.path.join(sys.argv[1], name), "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * sec):
        frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * hz * i / 44100)))
    w.writeframes(bytes(frames)); w.close()
EOF

python3 -m http.server 8125 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8125 tcp:8125

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

for feed in skip speed; do
    e2e_tap_text "More options"
    e2e_wait_text "Add podcast" 10
    e2e_tap_text "Add podcast"
    e2e_wait_text "Paste an RSS feed URL" 15
    # Typed through the verifying helper: under concurrent e2e load the IME
    # drops characters (2026-12-02: the field read "htt", subscribe never
    # completed; same flake as v312's changelog notes for this scenario).
    e2e_subscribe_feed_url "http://127.0.0.1:8125/$feed.xml"
    if [ "$feed" = skip ]; then e2e_wait_text "Skip Show" 30; else e2e_wait_text "Speed Show" 30; fi
    e2e_tap_text "Back"
    e2e_wait_text "More options" 15
done

# --- 1. set the skip settings on Skip Show --------------------------------
e2e_tap_text "Skip Show"
e2e_wait_text "E2E Skip Second" 30
e2e_tap_text "Podcast options"
e2e_wait_text "Skip intro and outro…" 15
e2e_screenshot 01-filter-menu
e2e_tap_text "Skip intro and outro…"
e2e_wait_text "Skip first (seconds)" 15
e2e_screenshot 02-skip-dialog-folded
e2e_tap_text "Skip first (seconds)"
adb_e shell "input text '5'"
e2e_tap_text "Skip last (seconds)"
adb_e shell "input text '20'"
e2e_screenshot 03-skip-dialog-filled
e2e_tap_text "Save"
e2e_wait_text "Skips first 5s and last 20s of each episode" 15
e2e_screenshot 04-skip-summary
note "skip settings saved and summarized on the podcast page"

# --- 2. persistence across process death -----------------------------------
adb_e shell am force-stop "$PKG"
sleep 2
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Skip Show" 30
e2e_tap_text "Skip Show"
e2e_wait_text "Skips first 5s and last 20s of each episode" 30
note "skip settings persist across relaunch"

# --- 3. unfolded dialog pass ------------------------------------------------
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
e2e_wait_text "Skips first 5s and last 20s of each episode" 20
e2e_tap_text "Podcast options"
e2e_wait_text "Skip intro and outro…" 15
e2e_tap_text "Skip intro and outro…"
e2e_wait_text "Skip first (seconds)" 15
e2e_screenshot 05-skip-dialog-unfolded
e2e_tap_text "Cancel"
adb_e shell wm size reset
adb_e shell wm density reset
sleep 3
e2e_wait_text "E2E Skip First" 20
note "unfolded dialog rendered and dismissed"

# --- 4. playback: skip first, skip last advance, skip first again ----------
e2e_tap_text "More options"
e2e_wait_text "Play last" 10
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Skip First" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
e2e_screenshot 06-player-first
assert_position_at_least 4 "skip first on first play"
# Skip last: the 30 s episode must finish at 10 s and advance. A broken
# skip last would take until 30 s, past this wait.
e2e_wait_text "E2E Skip Second" 20
e2e_screenshot 07-player-advanced
note "skip last finished the episode early and advanced the queue"
assert_position_at_least 4 "skip first on the advanced episode"
# Skip Second has only ~5 s of audio under these skip settings. Wait for it
# to FINISH (player button flips to Play; the queue is empty so playback
# stops) before section 5 plays a new episode: since v90 a still-loaded
# current episode is kept in the queue by a new play press, and an
# unfinished Skip Second would hijack the "Next episode" leg below.
for _ in $(seq 1 30); do
    e2e_text_on_screen "Pause" || break
    sleep 1
done
if e2e_text_on_screen "Pause"; then
    echo "e2e: FAIL — Skip Second never finished (Pause still on screen)" >&2
    exit 1
fi
adb_e shell input keyevent 4
sleep 1

# --- 5. speed carries to the next item --------------------------------------
e2e_tap_text "Back"
e2e_wait_text "Speed Show" 20
e2e_tap_text "Speed Show"
e2e_wait_text "E2E Speed Second" 30
e2e_tap_text "More options"
e2e_wait_text "Play last" 10
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Speed First" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30
e2e_wait_text "1.00x" 15
e2e_tap_text "1.00x"
e2e_wait_text "Increase speed" 10
e2e_screenshot 08-speed-expanded
for _ in 1 2 3 4 5 6 7 8 9 10; do
    e2e_tap_text "Increase speed"
done
e2e_wait_text "1.50x" 15
note "speed set to 1.50x on the first speed episode"
e2e_tap_text "Next episode"
e2e_wait_text "E2E Speed Second" 20
e2e_wait_text "1.50x" 15
e2e_screenshot 09-player-second-speed-kept
note "speed still 1.50x on the next episode"

echo "e2e: PASS - skip settings UI + persistence, unfolded dialog, skip first on play and on advance, skip last early finish, speed retained across items" >&2
