#!/usr/bin/env bash
# podcasts: Up Next queue end-to-end (bottom-sheet edition).
#
# Verifies the queue against a fresh emulator:
#   1. "Play last" from an episode row's ⋮ menu adds to the queue
#      (Undo snackbar appears)
#   2. swiping UP on the player slides the queue sheet up over it
#      (bottom sheet; replaces the old two-page horizontal pager whose
#      swiping was disabled — horizontal swipes must still do nothing on
#      both surfaces)
#   3. swiping DOWN on the sheet dismisses it back to the player — both
#      from the header chrome (Scaffold drag) and from a queue row while
#      the list is at its top (nested-scroll leftover)
#   4. swiping DOWN on the player (sheet closed) collapses to the list
#   5. the miniplayer queue button opens the player with the sheet
#      already up; back dismisses the sheet first, then the player
#   6. when the playing episode ends, the queue head auto-advances
#      (queue-strict advance) and the queue then reads empty
#
# Fixture: two 90 s tone wavs served over the emulator's loopback via
# `adb reverse`; feed order puts "Queue Second" on top so the first
# "More options" button in the dump is that row's menu. 90 s keeps the
# first episode playing through every gesture section — an auto-advance
# mid-scenario drains the queue and breaks the row assertions — while
# the final 45 s wait still catches the end.
#
# Identity markers (see $home_repo/apps/android/learnings/e2e-assert-stable-page-markers-not-
# draining-headers.md): player → "Collapse" chevron; queue sheet →
# "NOW PLAYING" (present whether the queue is full or drained). The
# parked sheet's nodes are invisibleToUser, so text presence cleanly
# distinguishes the two surfaces.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
# Clean portrait start: a failed earlier run may have left the unfolded
# wm override stuck to the AVD (silently flipping this run's portrait leg).
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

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
    <enclosure url="http://127.0.0.1:8123/q-2.wav" type="audio/wav" length="7938044"/>
  </item>
  <item>
    <title>E2E Queue First</title>
    <guid>q-1</guid>
    <itunes:duration>2</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/q-1.wav" type="audio/wav" length="7938044"/>
  </item>
</channel>
</rss>
XML
# Both episodes get REAL 90 s wavs: the auto-advance at the end needs each
# to play through to STATE_ENDED; a bogus file errors out instead.
python3 - "$FIXTURE_DIR/q-1.wav" "$FIXTURE_DIR/q-2.wav" <<'EOF'
import wave, math, struct, sys
for path, hz in (sys.argv[1], 520), (sys.argv[2], 660):
    w = wave.open(path, "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * 90):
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
e2e_screenshot 04-player

# --- swipe UP on the player slides the queue sheet up over it ---------------
# (540, 2250) is the empty strip below the skip-silence toggle: the swipe
# reaches the Scaffold's vertical detector with no child claiming it.
adb_e shell input swipe 540 2250 540 700 300
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "UP NEXT" 10
e2e_wait_text "E2E Queue Second" 10   # the queued row, on the sheet
e2e_screenshot 05-queue-sheet
note "swipe up on the player slid the queue sheet up"

# --- swipe DOWN on the sheet chrome dismisses it back to the player ---------
# Start on the header area (left side, clear of the Clear button): drags
# that START on the queue list scroll the list instead.
HDR_Y=$(e2e_node_center "NOW PLAYING" | cut -d" " -f2)
adb_e shell input swipe 200 "$HDR_Y" 200 $((HDR_Y + 1300)) 300
# "Collapse" is also in the dump while the sheet covers the player, so the
# REAL dismissal check is the sheet marker going absent (the parked sheet's
# nodes are invisibleToUser).
e2e_assert_text "Collapse"
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — swipe down on the sheet chrome did not dismiss it" >&2
    exit 1
fi
e2e_screenshot 06-sheet-dismissed
note "swipe down on the sheet chrome dismissed it to the player"

# --- swipe DOWN from a queue ROW (list at its top) dismisses it too ---------
adb_e shell input swipe 540 2250 540 700 300
e2e_wait_text "NOW PLAYING" 10
ROW_Y=$(e2e_node_center "E2E Queue Second" | cut -d" " -f2)
adb_e shell input swipe 540 "$ROW_Y" 540 $((ROW_Y + 1300)) 300
e2e_assert_text "Collapse"
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — swipe down from a queue row did not dismiss the sheet" >&2
    exit 1
fi
note "swipe down from a queue row dismissed the sheet (nested scroll)"

# --- SHORT swipes commit too (56dp threshold, M3-sheet default) -------------
# ~110dp of travel each: well past the commit line, far short of a full-
# screen drag. Guards the sensitivity Connor asked for (v73): the sheet
# must not need a long deliberate drag.
adb_e shell input swipe 540 2250 540 1950 250
e2e_wait_text "NOW PLAYING" 10
note "short swipe up (~110dp) opens the sheet"
HDR_Y=$(e2e_node_center "NOW PLAYING" | cut -d" " -f2)
adb_e shell input swipe 200 "$HDR_Y" 200 $((HDR_Y + 300)) 250
sleep 1
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — short swipe down (~110dp) did not dismiss the sheet" >&2
    exit 1
fi
note "short swipe down (~110dp) dismisses the sheet"

# --- swipe DOWN on the player (sheet closed) collapses to the list ----------
# Screen y grows downward, so a swipe DOWN runs from a small y to a large
# one: start mid-screen on the cover art (taps only, drags bubble), end in
# the empty strip below the controls.
adb_e shell input swipe 540 900 540 2250 300
sleep 1
if e2e_text_on_screen "Collapse"; then
    echo "e2e: FAIL — swipe down on the player did not collapse to the list" >&2
    exit 1
fi
e2e_screenshot 07-swipe-down-to-list   # list + miniplayer bar
note "swipe down on the player collapsed to the list"

# --- the miniplayer queue button opens the player with the sheet up ---------
e2e_tap_text "Up Next queue"
e2e_wait_text "NOW PLAYING" 10
e2e_screenshot 08-mini-bar-to-sheet
adb_e shell input keyevent 4          # back: dismisses the sheet first
e2e_assert_text "Collapse"
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — back did not dismiss the queue sheet" >&2
    exit 1
fi
note "mini bar queue button opens the sheet; back dismisses sheet-first"

# --- horizontal swipes still do nothing on both surfaces --------------------
# y=2250 is the empty strip on the player; the sheet check starts on the
# header row (left side, clear of the Clear button). Identity markers:
# player → "Collapse", sheet → "NOW PLAYING"; the swipe left must open
# neither surface.
adb_e shell input swipe 850 2250 150 2250 250
sleep 1
e2e_assert_text "Collapse"
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — swipe left on the player opened the queue sheet" >&2
    exit 1
fi
e2e_screenshot 09-swipe-left-no-op

adb_e shell input swipe 540 2250 540 700 300
e2e_wait_text "NOW PLAYING" 10
HDR_Y=$(e2e_node_center "NOW PLAYING" | cut -d" " -f2)
adb_e shell input swipe 200 "$HDR_Y" 900 "$HDR_Y" 250
sleep 1
e2e_assert_text "NOW PLAYING"         # sheet must still be up, unmoved
e2e_screenshot 10-swipe-right-on-sheet-no-op
note "horizontal swipes open nothing and dismiss nothing"

# --- episode one ends: queue-strict advance consumes the head ----------------
adb_e shell input keyevent 4          # sheet -> player
e2e_wait_text "Collapse" 10
adb_e shell input keyevent 4          # player -> collapse to the list
sleep 1
# Static podcast rows carry the same title, so this is pacing, not proof —
# the drain check below is what actually proves the advance.
e2e_wait_text "E2E Queue Second" 45
e2e_screenshot 11-advanced
note "auto-advance played the queued episode"

# --- queue drained: reopen the sheet and assert it reads empty --------------
e2e_tap_text "Up Next queue"
e2e_wait_text "NOW PLAYING" 10
e2e_wait_text "0 episodes" 10
e2e_wait_text "Nothing queued" 10
e2e_screenshot 12-empty
note "queue drained after advance"

# --- unfolded (near-square) form factor: sheet must still work --------------
# The wm override recreates the activity; playback survives (service) and
# the nav state restores to the podcast screen, player still closed.
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
e2e_wait_text "E2E Show" 15           # recreated under us, list is back
e2e_tap_text "Up Next queue"          # mini bar (player closed → single match)
e2e_wait_text "NOW PLAYING" 15
e2e_screenshot 13-unfolded-sheet
adb_e shell input keyevent 4
e2e_assert_text "Collapse"
if e2e_text_on_screen "NOW PLAYING"; then
    echo "e2e: FAIL — back did not dismiss the queue sheet (unfolded)" >&2
    exit 1
fi
# The cover pane (left 45% in the side-by-side layout) is unscrollable, so
# a swipe there reaches the Scaffold's detector; the right column's
# controls pane is a verticalScroll and would eat the drag.
adb_e shell input swipe 500 1500 500 600 300
e2e_wait_text "NOW PLAYING" 15
e2e_screenshot 14-unfolded-sheet-swipe
adb_e shell wm size reset
adb_e shell wm density reset
note "unfolded form factor: sheet via mini bar and swipe-up"

echo "e2e: PASS — queue add, swipe-up sheet, swipe-down dismiss (chrome + row), swipe-down collapse, mini-bar/back nav, horizontal no-ops, auto-advance, drain verified" >&2
