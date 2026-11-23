#!/usr/bin/env bash
# podcasts: New-episodes page (inbox across all subscriptions).
#
# Verifies, on a fresh emulator:
#   1. Home shows the inbox icon (badge count comes from the same
#      unfinished-episode computation the page uses)
#   2. Tapping it opens the New screen: summary line (count + total
#      duration), filter chips, and one row per unfinished episode
#   3. The add-to-queue button on a row queues the episode (Undo snackbar)
#   4. The "In progress" filter with zero matches shows the empty state
#      while keeping the chips reachable, and "All" comes back
#   5. Back returns to Home
#
# Fixture: same static-RSS-over-loopback setup as home.sh (adb reverse +
# python http.server); hermetic via the podcasts_disable_sync flag.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1

# The New screen only lists episodes published within the last 7 days
# (450f6b563), so the fixture items must carry current pubDates — the
# window excludes dateless or old ones.
PUBDATE=$(LC_ALL=C date -u '+%a, %d %b %Y %H:%M:%S GMT')

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item>
    <title>E2E Episode One</title>
    <guid>e2e-1</guid>
    <pubDate>$PUBDATE</pubDate>
    <itunes:duration>3725</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/e2e-1.wav" type="audio/wav" length="264600"/>
  </item>
  <item>
    <title>E2E Episode Two</title>
    <guid>e2e-2</guid>
    <pubDate>$PUBDATE</pubDate>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8123/e2e-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
printf 'x' > "$FIXTURE_DIR/e2e-2.mp3"

python3 -m http.server 8123 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8123 tcp:8123

# Fresh app state every run (the per-app AVD persists data across runs).
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

# Subscribe to the fixture feed (two unfinished episodes -> inbox count 2).
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30
# Subscribe lands on the podcast screen; go Home explicitly (tap the top
# bar's Back affordance, not KEYCODE_BACK, in case the IME is still up).
e2e_tap_text "Back"
e2e_wait_text "More options" 15
e2e_assert_text "New episodes"          # inbox icon on Home
e2e_screenshot 01-home-inbox-badge

# Open the New page; both episodes listed, 3725s + 900s = 1h 17m.
e2e_tap_text "New episodes"
e2e_wait_text "2 episodes" 30
e2e_assert_text "1h 17m"
e2e_assert_text "E2E Episode One"
e2e_assert_text "E2E Episode Two"
e2e_assert_text "All · 2"
e2e_assert_text "Unplayed · 2"
e2e_assert_text "In progress · 0"
e2e_screenshot 02-new-page

# Row queue button -> Undo snackbar appears.
e2e_tap_text "Add to Up Next"
e2e_wait_text "1 episode added to Up Next" 15
e2e_screenshot 03-queued-snackbar

# Zero-match filter keeps the chips on screen (no dead end), All restores.
e2e_tap_text "In progress · 0"
e2e_wait_text "No new episodes" 15
e2e_screenshot 04-filter-empty-state
e2e_tap_text "All · 2"
e2e_wait_text "E2E Episode One" 15

# Back lands on Home.
e2e_tap_text "Back"
e2e_wait_text "More options" 15
e2e_screenshot 05-back-home
