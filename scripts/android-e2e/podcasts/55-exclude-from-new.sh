#!/usr/bin/env bash
# podcasts: exclude a podcast from the New-episodes inbox, and undo it.
#
# Verifies, on a fresh emulator:
#   1. Two feeds subscribed -> the inbox lists all 4 episodes
#   2. The podcast filter menu has a "New episodes / Show in New" section;
#      toggling it hides the podcast: "Hidden from New" pill on the podcast
#      page, snackbar, episodes vanish from the inbox, chips recount, and
#      the "1 podcast hidden from New · Manage" row appears
#   3. The Manage dialog lists the hidden podcast; "Show" re-inserts its
#      episodes immediately
#   4. Exclusion persists across an app relaunch (force-stop + start)
#
# Fixture: same static-RSS-over-loopback setup as 15-new-page.sh (adb
# reverse + python http.server); hermetic via podcasts_disable_sync.
# Port 8124 (not the suite's usual 8123) so this scenario can't collide
# with a stray foreign server already bound to 8123 on the build host.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

# SUBSTRING that must NOT be on screen.
e2e_assert_no_text() {
    if e2e_text_on_screen "$1"; then
        echo "e2e: FAIL — text should be gone: $1" >&2
        return 1
    fi
}

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1

# The New screen only lists episodes published within the last 7 days,
# so the fixture items carry current pubDates.
PUBDATE=$(LC_ALL=C date -u '+%a, %d %b %Y %H:%M:%S GMT')

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/alpha.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>Alpha Show</title>
  <item>
    <title>Alpha Episode One</title>
    <guid>alpha-1</guid>
    <pubDate>$PUBDATE</pubDate>
    <itunes:duration>1800</itunes:duration>
    <enclosure url="http://127.0.0.1:8124/alpha-1.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>Alpha Episode Two</title>
    <guid>alpha-2</guid>
    <pubDate>$PUBDATE</pubDate>
    <itunes:duration>1200</itunes:duration>
    <enclosure url="http://127.0.0.1:8124/alpha-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
cat > "$FIXTURE_DIR/beta.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>Beta Show</title>
  <item>
    <title>Beta Episode One</title>
    <guid>beta-1</guid>
    <pubDate>$PUBDATE</pubDate>
    <itunes:duration>2400</itunes:duration>
    <enclosure url="http://127.0.0.1:8124/beta-1.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>Beta Episode Two</title>
    <guid>beta-2</guid>
    <pubDate>$PUBDATE</pubDate>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8124/beta-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
printf 'x' > "$FIXTURE_DIR/alpha-1.mp3"
printf 'x' > "$FIXTURE_DIR/alpha-2.mp3"
printf 'x' > "$FIXTURE_DIR/beta-1.mp3"
printf 'x' > "$FIXTURE_DIR/beta-2.mp3"

python3 -m http.server 8124 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
# Keep crash evidence: logcat survives into the artifact dir even when a
# wait times out while the app has died to the launcher.
save_logcat() { adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true; }
trap 'save_logcat; kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8124 tcp:8124

# Fresh app state every run (the per-app AVD persists data across runs).
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
# Cold boots on a loaded build host (several emulators running in parallel
# from other sessions) sometimes trip "System UI / app isn't responding"
# dialogs before the app ever draws. Dismiss with "Wait" and keep giving
# the app windows — the launch itself is fine once the host settles.
for i in 1 2 3 4 5 6; do
    if e2e_text_on_screen "isn't responding"; then
        note "ANR dialog up (cold-boot hiccup) — tapping Wait"
        e2e_tap_text "Wait" || true
    fi
    e2e_text_on_screen "No subscriptions yet" && break
    sleep 5
done
e2e_assert_text "No subscriptions yet"

# Subscribe to both feeds (fixture titles are capitalized).
for feed in alpha beta; do
    e2e_tap_text "More options"
    e2e_wait_text "Add podcast" 10
    e2e_tap_text "Add podcast"
    e2e_wait_text "Paste an RSS feed URL" 15
    adb_e shell "input text 'http://127.0.0.1:8124/$feed.xml'"
    e2e_tap_text "Subscribe"
    e2e_wait_text "${feed^} Show" 30
    e2e_tap_text "Back"
    e2e_wait_text "More options" 15
done

# Inbox lists everything: 4 episodes across both shows.
e2e_tap_text "New episodes"
e2e_wait_text "4 episodes" 30
e2e_assert_text "All · 4"
e2e_assert_text "Beta Episode One"
e2e_screenshot 01-inbox-all

# Exclude Beta Show from its podcast page's filter menu.
e2e_tap_text "Back"
e2e_wait_text "More options" 15
e2e_tap_text "Beta Show"
e2e_wait_text "Beta Episode One" 30
e2e_tap_text "Podcast options"
e2e_wait_text "Show in New" 15
e2e_assert_text "Sort order"
e2e_screenshot 02-menu-show-in-new
e2e_tap_text "Show in New"
e2e_wait_text "Hidden from New episodes" 15   # snackbar
e2e_screenshot 03-hidden-pill

# Inbox drops Beta: recount, manage row, no Beta rows.
e2e_tap_text "Back"
e2e_wait_text "More options" 15
e2e_tap_text "New episodes"
e2e_wait_text "2 episodes" 30
e2e_assert_text "All · 2"
e2e_assert_text "1 podcast hidden from New · Manage"
e2e_assert_no_text "Beta Episode One"
e2e_screenshot 04-inbox-excluded

# Manage dialog: Beta listed, Show restores it immediately.
e2e_tap_text "1 podcast hidden from New · Manage"
e2e_wait_text "Hidden podcasts stay subscribed" 15
e2e_assert_text "Beta Show"
e2e_screenshot 05-manage-dialog
e2e_tap_text "Show"
e2e_wait_text "No podcasts are hidden." 15
e2e_tap_text "Done"
e2e_wait_text "4 episodes" 30
e2e_assert_text "Beta Episode One"
e2e_screenshot 06-restored

# Persistence: re-exclude, force-stop, relaunch, still hidden.
e2e_tap_text "Back"
e2e_wait_text "More options" 15
e2e_tap_text "Beta Show"
e2e_wait_text "Beta Episode One" 30
e2e_tap_text "Podcast options"
e2e_wait_text "Show in New" 15
e2e_tap_text "Show in New"
e2e_wait_text "Hidden from New episodes" 15
e2e_tap_text "Back"
e2e_wait_text "More options" 15
adb_e shell am force-stop "$PKG"
sleep 2
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "More options" 30
e2e_tap_text "New episodes"
e2e_wait_text "2 episodes" 30
e2e_assert_text "1 podcast hidden from New · Manage"
e2e_assert_no_text "Beta Episode One"
e2e_screenshot 07-persisted

note "PASS"
