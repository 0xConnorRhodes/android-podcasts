#!/usr/bin/env bash
# podcasts: home + add-feed smoke.
#
# Verifies, on a fresh emulator:
#   1. the empty state renders ("No subscriptions yet")
#   2. the Add dialog opens and accepts a URL; a subscription row for the
#      feed appears (RSS fetched from a local httpd fixture)
#   3. the episode list renders from the parsed feed
#
# Fixture: a static RSS file served over the emulator's loopback via
# `adb reverse` (python3 http.server on the host). Hermetic: sync is
# disabled via a global settings flag the app checks at launch, so the
# fixture can never read or write the real CouchDB.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Episode One</title>
    <guid>e2e-1</guid>
    <itunes:duration>3725</itunes:duration>
    <!-- Sideload-style plain-text notes: feeds HTML-strip itunes:summary
         (and ship no content:encoded), so the newlines between timecodes
         are the only structure. fromHtml used to flatten them to spaces. -->
    <itunes:summary><![CDATA[Episode one notes.



Timecodes



00:00:00 - Intro



00:03:40 - The state of the market]]></itunes:summary>
    <enclosure url="http://127.0.0.1:8123/e2e-1.wav" type="audio/wav" length="264600"/>
  </item>
  <item>
    <title>E2E Episode Two</title>
    <guid>e2e-2</guid>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/e2e-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
# Episode one gets a REAL 3 s wav: the swipe scenario plays it, and ExoPlayer
# must parse it for nowPlaying (mini bar) to settle — a 1-byte bogus mp3
# errors playback out from under the bar mid-scenario.
python3 - "$FIXTURE_DIR/e2e-1.wav" <<'EOF'
import wave, math, struct, sys
w = wave.open(sys.argv[1], "w")
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
frames = bytearray()
for i in range(44100 * 3):
    frames += struct.pack("<h", int(8000 * math.sin(2 * math.pi * 440 * i / 44100)))
w.writeframes(bytes(frames)); w.close()
EOF
printf 'x' > "$FIXTURE_DIR/e2e-2.mp3"

python3 -m http.server 8123 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8123 tcp:8123

# Fresh app state every run (the per-app AVD persists data across runs).
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
# Pre-grant POST_NOTIFICATIONS: the runtime dialog otherwise covers the UI
# and fails every dump assertion (launched first, asked in onCreate).
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30
e2e_screenshot 01-empty

e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link." 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30
e2e_screenshot 02-subscribed

# episode list from the parsed feed
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 30
e2e_wait_text "E2E Episode Two" 15
e2e_screenshot 03-episodes

# 3b. episode sheet, Show notes pane: the plain-text notes must render their
#     newlines (one blank line between timecodes, not one flattened
#     paragraph) and the timecodes must be styled as tappable links.
#     The dump can't verify tappable LinkAnnotations inside text, and a
#     tap-by-coordinates inside a text run is fragile — tappability is
#     covered at logic level by ShowNotesTest; this asserts the layout.
e2e_tap_text "E2E Episode One"
e2e_wait_text "Timecodes" 15
# positive: each timecode line survives
# negative: the flattened form (newline collapsed to space) must be gone
if e2e_text_on_screen "Intro 00:03:40"; then
    echo "e2e: show notes newlines were flattened to spaces" >&2; exit 1
fi
e2e_assert_text "00:00:00 - Intro"
e2e_assert_text "00:03:40 - The state of the market"
e2e_screenshot 03b-sheet-notes
adb_e shell input keyevent 4          # back dismisses the sheet
e2e_wait_text "E2E Episode Two" 15   # podcast list is back

# 4. playing an episode opens the player; swiping down on it collapses back
#    to the podcast screen with the episode in the mini player bar
#    (the chevron's gesture twin — regression guard for the swipe dismiss)
#    Row tap opens the episode sheet since d6eb1146f, so playback goes
#    through the row's Play icon.
e2e_tap_text "Play"
e2e_wait_text "Collapse" 30            # full player is up
sleep 2                                # let playback settle
e2e_screenshot 04-player

# 4b. player screen Shownotes pane: same newline fix from the player side.
#      Toggled back off before the swipe-down below — the notes pane is
#      scrollable and would swallow the dismiss gesture.
e2e_tap_text "Shownotes"
e2e_wait_text "Timecodes" 15
if e2e_text_on_screen "Intro 00:03:40"; then
    echo "e2e: player show notes newlines were flattened" >&2; exit 1
fi
e2e_assert_text "00:03:40 - The state of the market"
e2e_screenshot 04b-player-notes
e2e_tap_text "Shownotes"
sleep 1                                # pane swap back to cover art

# Swipe down mid-screen (cover-art area), well past the 150dp dismiss
# threshold. Coordinates from the emulator's real display size.
SIZE=$(adb_e shell wm size | tr -dc '0-9x')
W=${SIZE%x*}; H=${SIZE#*x}
X=$((W / 2)); Y1=$((H * 35 / 100)); Y2=$((H * 90 / 100))
adb_e shell input swipe $X $Y1 $X $Y2 250
e2e_wait_text "E2E Show" 15            # podcast screen header is back
# The player must be gone, not mid pop-transition: poll for the chevron's
# disappearance ("E2E Show" can peek through during the exit animation).
GONE=0
for i in 1 2 3 4 5 6 7 8 9 10; do
    if ! e2e_text_on_screen "Collapse"; then GONE=1; break; fi
    sleep 1
done
[ "$GONE" = 1 ] || { echo "e2e: player still up after swipe-down" >&2; exit 1; }
e2e_assert_text "E2E Episode One"      # mini bar keeps the playing episode
e2e_screenshot 05-swipe-collapsed
