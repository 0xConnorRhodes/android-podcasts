#!/usr/bin/env bash
# podcasts2: Up Next queue end-to-end (player pager edition).
#
# Verifies the queue against a fresh emulator:
#   1. "Play last" from an episode row's ⋮ menu adds to the queue
#      (Undo snackbar appears)
#   2. the miniplayer queue button opens the FULL-SCREEN queue page —
#      the right page of the player's horizontal pager
#   3. swiping between the player and queue pages is DISABLED (the drag
#      moves neither page); navigation is the queue button + back gesture
#   4. when the playing episode ends, the queue head auto-advances
#      (queue-strict advance) and the queue then reads empty
#
# Fixture: two 20 s tone wavs served over the emulator's loopback via
# `adb reverse`; feed order puts "Queue Second" on top so the first
# "More options" button in the dump is that row's menu. 20 s is long
# enough that the first episode is still playing (queue non-empty)
# through the navigation tests below, and short enough that the 45 s
# auto-advance wait fires well within budget.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts2_disable_sync 1

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Queue Second</title>
    <guid>q-2</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/q-2.wav" type="audio/wav" length="1764044"/>
  </item>
  <item>
    <title>E2E Queue First</title>
    <guid>q-1</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/q-1.wav" type="audio/wav" length="1764044"/>
  </item>
</channel>
</rss>
XML
# Both episodes get REAL 12 s wavs: each must play through to STATE_ENDED
# for the auto-advance under test; a bogus file errors out instead.
python3 - "$FIXTURE_DIR/q-1.wav" "$FIXTURE_DIR/q-2.wav" <<'EOF'
import wave, math, struct, sys
for path, hz in (sys.argv[1], 520), (sys.argv[2], 660):
    w = wave.open(path, "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * 20):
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

e2e_tap_text "Add feed"
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30

e2e_tap_text "E2E Show"
e2e_wait_text "E2E Queue Second" 30
e2e_wait_text "E2E Queue First" 15
e2e_screenshot 01-episodes

# --- queue episode two (the TOP row → first "More options" in the dump) ------
e2e_tap_text "More options"
e2e_wait_text "Play last" 10
e2e_screenshot 02-row-menu
e2e_tap_text "Play last"
e2e_wait_text "1 episode added to Up Next" 10
e2e_screenshot 03-snackbar

# --- play episode one now (row play icon: plays immediately, keeps the
# queue behind it — a row TAP opens the episode sheet since d6eb1146f).
# Two rows each carry a Play icon, so combine the icon's X (same column
# on every row) with the target row's Y to hit the right one.
PLAY_X=$(e2e_node_center "Play" | cut -d" " -f1)
ROW_Y=$(e2e_node_center "E2E Queue First" | cut -d" " -f2)
adb_e shell input tap "$PLAY_X" "$ROW_Y"
e2e_wait_text "Collapse" 30           # full player is up, episode one playing

# --- the miniplayer queue button opens the full-screen queue page ------------
adb_e shell input keyevent 4          # collapse to the list; miniplayer bar shows
sleep 1
e2e_screenshot 03b-miniplayer-badge  # badge on the miniplayer queue button
e2e_tap_text "Up Next queue"
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "UP NEXT" 10
e2e_wait_text "E2E Queue Second" 10   # the queued row, on the queue page
e2e_screenshot 04-queue-page

# --- swiping between pages is DISABLED; nav is the queue button + back ------
# y=2250 is empty space on BOTH pages: on the player it sits below the skip
# silence toggle (the slider above consumes horizontal drags as seeks, and
# the cover art toggles play/pause), on the queue page it's blank list area.
# Page identity is asserted via stable markers: the player always shows the
# "Collapse" chevron, the queue page always shows "NOW PLAYING" (stable even
# once the queue drains mid-test — the 20 s episode may auto-advance under
# us; "UP NEXT" disappears when it does, so it can't gate here).
adb_e shell input keyevent 4          # queue page -> player page
e2e_wait_text "Collapse" 10
e2e_screenshot 05-player

# swipe LEFT on the player (old: jump to queue) must not move the pager
adb_e shell input swipe 850 2250 150 2250 250
sleep 1
e2e_assert_text "Collapse"
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — swipe left on the player navigated to the queue page" >&2
    exit 1
fi
e2e_screenshot 06-swipe-left-no-nav
note "swipe left on player does not open the queue"

# the player's queue button jumps straight to the queue page
e2e_tap_text "Up Next queue"
e2e_wait_text "NOW PLAYING" 10
e2e_screenshot 07-q-button-to-queue

# swipe RIGHT on the queue page (old: jump to player) must not move the pager
adb_e shell input swipe 150 2250 850 2250 250
sleep 1
e2e_assert_text "NOW PLAYING"
if e2e_text_on_screen "Collapse"; then
    echo "e2e: FAIL — swipe right on the queue navigated to the player page" >&2
    exit 1
fi
e2e_screenshot 08-swipe-right-no-nav
note "swipe right on queue does not open the player; queue button + back navigate"

# --- episode one ends: queue-strict advance consumes the head ----------------
adb_e shell input keyevent 4          # queue page -> player page
e2e_wait_text "Collapse" 10
adb_e shell input keyevent 4          # player -> collapse to the list
sleep 1
e2e_wait_text "E2E Queue Second" 45   # miniplayer bar now shows the queued episode
e2e_screenshot 09-advanced
note "auto-advance played the queued episode"

# --- queue drained: reopen the queue page and assert it reads empty ----------
e2e_tap_text "Up Next queue"
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "0 episodes" 10
e2e_wait_text "Nothing queued" 10
e2e_screenshot 10-empty
note "queue drained after advance"

echo "e2e: PASS — queue add, queue page, swipe disabled, q-button/back nav, auto-advance, drain verified" >&2
