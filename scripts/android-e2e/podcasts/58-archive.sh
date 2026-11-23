#!/usr/bin/env bash
# podcasts: the archive option (park a podcast; it leaves the normal flow
# but keeps everything).
#
# Verifies, on a fresh emulator (port 8126 fixture, hermetic via
# podcasts_disable_sync):
#   1. Archive from the podcast page menu with the confirmation dialog;
#      Cancel first, then confirm -> back on the subscriptions list and
#      the podcast is gone from it AND from the New page
#   2. The archive list via the subscriptions page's new three-dot menu:
#      "N PODCASTS · A–Z", alphabetical rows with "Archived · Last episode"
#   3. Opening the archived podcast: Archived pill, episodes listed, menu
#      offers Unarchive + Unsubscribe and NO Archive item
#   4. Playing an episode from the archive works normally
#   5. Pull-to-refresh on the archived page fetches a new episode, the
#      podcast stays archived, and the new episode stays out of New
#   6. Unarchive with confirmation and STAYING on the page: pill gone,
#      episodes intact, New lists the old episodes again but not the
#      ones published while archived
#   7. Archived state persists across an app relaunch (force-stop + start)
#   8. Re-adding the archived feed unarchives in place (no duplicate)
#   9. Both postures (wm override, cycled twice) with screenshots and
#      status-bar legibility checks
#
# Fixture: same static-RSS-over-loopback setup as 55-exclude-from-new.sh.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

# SUBSTRING that must NOT be on screen.
e2e_assert_no_text() {
    if e2e_text_on_screen "$1"; then
        echo "e2e: FAIL — text should be gone: $1" >&2
        return 1
    fi
}

# EXACT node text that must NOT be on screen ("Archive" would substring-
# match the Archived pill and the Archived podcasts rows; only the live
# menu carries a node whose text is exactly "Archive").
e2e_assert_no_exact_text() {
    if e2e_dump | grep -qE "(text|content-desc)=\"$1\""; then
        echo "e2e: FAIL — exact text should be gone: $1" >&2
        return 1
    fi
}

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1

# The New screen only lists episodes published within the last 7 days,
# so the fixture items carry current pubDates.
PUBDATE=$(LC_ALL=C date -u '+%a, %d %b %Y %H:%M:%S GMT')

FIXTURE_DIR="$(mktemp -d)"
alpha_items() {
    cat <<XML
  <item>
    <title>Alpha Episode One</title>
    <guid>alpha-1</guid>
    <pubDate>$PUBDATE</pubDate>
    <itunes:duration>1800</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/alpha-1.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>Alpha Episode Two</title>
    <guid>alpha-2</guid>
    <pubDate>$PUBDATE</pubDate>
    <itunes:duration>1200</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/alpha-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
XML
}
cat > "$FIXTURE_DIR/alpha.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>Alpha Show</title>
$(alpha_items)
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
    <enclosure url="http://127.0.0.1:8126/beta-1.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>Beta Episode Two</title>
    <guid>beta-2</guid>
    <pubDate>$PUBDATE</pubDate>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/beta-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
printf 'x' > "$FIXTURE_DIR/alpha-1.mp3"
printf 'x' > "$FIXTURE_DIR/alpha-2.mp3"
printf 'x' > "$FIXTURE_DIR/beta-1.mp3"
printf 'x' > "$FIXTURE_DIR/beta-2.mp3"

python3 -m http.server 8126 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
# Keep crash evidence: logcat survives into the artifact dir even when a
# wait times out while the app has died to the launcher.
save_logcat() { adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true; }
trap 'save_logcat; kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8126 tcp:8126

# Every screenshot also gets the status-bar legibility pixel check (the
# only check that sees SystemUI's icons).
shot() {
    e2e_screenshot "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1"
}

# Reset wm size/density overrides: a previously-stuck fold-profile
# override silently flips this run's portrait leg.
adb_e shell wm size reset >/dev/null
adb_e shell wm density reset >/dev/null

# Fresh app state every run (the per-app AVD persists data across runs).
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
# Cold-boot ANR dialogs on a loaded build host: dismiss and keep waiting.
for i in 1 2 3 4 5 6; do
    if e2e_text_on_screen "isn't responding"; then
        note "ANR dialog up (cold-boot hiccup) — tapping Wait"
        e2e_tap_text "Wait" || true
    fi
    e2e_text_on_screen "No subscriptions yet" && break
    sleep 5
done
e2e_assert_text "No subscriptions yet"

# Subscribe to both feeds.
for feed in alpha beta; do
    e2e_tap_text "More options"
    e2e_wait_text "Add podcast" 10
    e2e_tap_text "Add podcast"
    e2e_wait_text "Paste an RSS feed URL" 15
    e2e_subscribe_feed_url "http://127.0.0.1:8126/$feed.xml"
    e2e_wait_text "${feed^} Show" 30
    e2e_tap_text "Back"
    e2e_wait_text "More options" 15
done
e2e_assert_text "Alpha Show"
e2e_assert_text "Beta Show"
shot 01-subscriptions-both

# --- 1. archive from the podcast page menu, with confirmation ------------
e2e_tap_text "Alpha Show"
e2e_wait_text "Alpha Episode One" 30
e2e_tap_text "Podcast options"
e2e_wait_text "Archive" 15
e2e_assert_text "Unsubscribe"          # Unsubscribe lives in the menu now
e2e_assert_no_exact_text "Unarchive"
shot 02-live-menu-archive
e2e_tap_text "Archive"                 # exact node = the menu item
e2e_wait_text "Archive Alpha Show?" 15
e2e_assert_text "will stop updating and move to Archived podcasts"
e2e_assert_text "Episodes, played state, positions, and downloads are kept."
shot 03-archive-confirm-dialog
e2e_tap_text "Cancel"
e2e_wait_text "Alpha Episode One" 15   # still on the live podcast page
e2e_assert_no_text "will stop updating"  # dialog gone

# Reopen and confirm for real.
e2e_tap_text "Podcast options"
e2e_wait_text "Archive" 15
e2e_tap_text "Archive"
e2e_wait_text "Archive Alpha Show?" 15
e2e_tap_text "Archive"
# Confirming returns to the subscriptions list; Alpha is out of it.
e2e_wait_text "More options" 15
e2e_wait_text "Beta Show" 15
e2e_wait_gone "Alpha Show" 10
e2e_assert_no_text "Alpha Show"
shot 04-subscriptions-after-archive

# New page drops Alpha entirely.
e2e_tap_text "New episodes"
e2e_wait_text "All · 2" 30
e2e_assert_no_text "Alpha Episode One"
e2e_assert_text "Beta Episode One"
shot 05-new-page-after-archive
e2e_tap_text "Back"
e2e_wait_text "More options" 15

# --- 2. the archive list via the subscriptions menu ----------------------
e2e_tap_text "More options"
e2e_wait_text "Archived podcasts" 10
e2e_tap_text "Archived podcasts"
e2e_wait_text "Alpha Show" 15
e2e_assert_text "PODCAST"
e2e_assert_text "A–Z"
e2e_assert_text "Archived · Last episode"
e2e_assert_text "don't update automatically"
e2e_assert_no_text "Beta Show"
shot 06-archive-list

# --- 3. open the archived podcast: pill, episodes, archived menu ---------
e2e_tap_text "Alpha Show"
e2e_wait_text "Alpha Episode One" 30
e2e_assert_text "Archived"             # the pill (labelSmall, under title)
e2e_tap_text "Podcast options"
e2e_wait_text "Unarchive" 15
e2e_assert_text "Unsubscribe"
e2e_assert_no_exact_text "Archive"     # no Archive item while archived
e2e_assert_no_text "Show in New"       # out of New wholesale: no toggle
shot 07-archived-page-menu
adb_e shell input keyevent 4           # dismiss the menu
sleep 1

# --- 4. playing from the archive works -----------------------------------
e2e_tap_text "Play"
e2e_wait_text "Collapse" 30
shot 08-playing-from-archive
e2e_swipe_player_down                  # collapse back to the podcast page
e2e_wait_text "Alpha Episode One" 15
e2e_assert_text "Archived"

# --- 5. pull-to-refresh on the archived page -----------------------------
# The feed gains a third episode while parked; the manual refresh on this
# page fetches it, the podcast stays archived, and the episode must not
# surface in New.
# The feed gains a third episode while parked. Its pubDate is generated
# NOW — strictly after the archive moment from leg 1, so it is genuinely
# "published while archived" for the archive window (pubDate vs
# archivedAt): the manual refresh on this page fetches it, the podcast
# stays archived, and the episode must not surface in New.
PUBDATE3=$(LC_ALL=C date -u '+%a, %d %b %Y %H:%M:%S GMT')
cat > "$FIXTURE_DIR/alpha.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>Alpha Show</title>
$(alpha_items)
  <item>
    <title>Alpha Episode Three</title>
    <guid>alpha-3</guid>
    <pubDate>$PUBDATE3</pubDate>
    <itunes:duration>900</itunes:duration>
    <enclosure url="http://127.0.0.1:8126/alpha-3.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
printf 'x' > "$FIXTURE_DIR/alpha-3.mp3"
SIZE=$(adb_e shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)
W=${SIZE%x*}; H=${SIZE#*x}
adb_e shell "input swipe $((W / 2)) $((H * 40 / 100)) $((W / 2)) $((H * 88 / 100)) 900"
# The refresh itself is fast: don't race the transient "Refreshing…"
# label (25-pull-to-refresh covers the indicator) — the fetched episode
# is the behavioral proof, and the pill proves the podcast stayed parked.
e2e_wait_text "Alpha Episode Three" 30
e2e_assert_text "Archived"
shot 09-archived-after-pull-refresh
e2e_tap_text "Back"                    # to the archive list
e2e_wait_text "Archived podcasts" 15
e2e_tap_text "Back"                    # to subscriptions
e2e_wait_text "More options" 15
e2e_tap_text "New episodes"
e2e_wait_text "All · 2" 30             # still no Alpha episodes in New
e2e_assert_no_text "Alpha Episode Three"
e2e_tap_text "Back"
e2e_wait_text "More options" 15

# --- 6. unarchive: confirmation, stay on the page ------------------------
e2e_tap_text "More options"
e2e_wait_text "Archived podcasts" 10
e2e_tap_text "Archived podcasts"
e2e_wait_text "Alpha Show" 15
e2e_tap_text "Alpha Show"
e2e_wait_text "Alpha Episode One" 30
e2e_tap_text "Podcast options"
e2e_wait_text "Unarchive" 15
e2e_tap_text "Unarchive"
e2e_wait_text "Unarchive Alpha Show?" 15
e2e_assert_text "will return to your subscriptions, exactly as it was"
e2e_assert_text "won't refresh yet"
shot 10-unarchive-confirm-dialog
e2e_tap_text "Unarchive"
# Stays on the podcast page: episodes visible, pill gone.
e2e_wait_text "Alpha Episode One" 15
e2e_assert_no_text "Unarchive Alpha Show?"
sleep 1
e2e_assert_no_text "Archived"          # pill cleared (no other Archived text here)
shot 11-unarchived-still-on-page
e2e_tap_text "Back"
e2e_wait_text "No archived podcasts" 15   # pod -> archive list (now empty)
e2e_tap_text "Back"
e2e_wait_text "More options" 15            # archive list -> subscriptions
e2e_assert_text "Alpha Show"           # back in subscriptions

# New page: the pre-archive episodes are back, the parked-period one is not.
e2e_tap_text "New episodes"
e2e_wait_text "All · 4" 30
e2e_assert_text "Alpha Episode One"
e2e_assert_text "Alpha Episode Two"
e2e_assert_no_text "Alpha Episode Three"
shot 12-new-after-unarchive
e2e_tap_text "Back"
e2e_wait_text "More options" 15

# --- 7. archived state persists across relaunch --------------------------
e2e_tap_text "Alpha Show"
e2e_wait_text "Alpha Episode One" 30
e2e_tap_text "Podcast options"
e2e_wait_text "Archive" 15
e2e_tap_text "Archive"
e2e_wait_text "Archive Alpha Show?" 15
e2e_tap_text "Archive"
e2e_wait_text "More options" 15
# Alpha's ROW is gone; the literal text may legitimately remain on the
# mini player bar (archiving never touches playback — alpha-1 is loaded).
e2e_wait_gone "3 episodes · 3 unplayed" 10
e2e_assert_no_text "3 episodes · 3 unplayed"
adb_e shell am force-stop "$PKG"
sleep 2
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "More options" 30
e2e_assert_no_text "3 episodes · 3 unplayed"   # still parked after relaunch
e2e_tap_text "More options"
e2e_wait_text "Archived podcasts" 10
e2e_tap_text "Archived podcasts"
e2e_wait_text "Alpha Show" 15
shot 13-archived-after-relaunch
e2e_tap_text "Back"
e2e_wait_text "More options" 15

# --- 8. re-adding the feed unarchives in place ---------------------------
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
e2e_subscribe_feed_url "http://127.0.0.1:8126/alpha.xml"
# Lands on the (now unarchived) podcast page: episodes intact, no pill,
# and the subscriptions list has exactly one Alpha Show.
e2e_wait_text "Alpha Episode One" 30
sleep 1
e2e_assert_no_text "Archived"
e2e_tap_text "Back"
e2e_wait_text "More options" 15
e2e_assert_text "Alpha Show"
e2e_assert_text "Beta Show"
shot 14-readd-unarchived

# --- 9. both postures, cycled twice --------------------------------------
# Unfolded: the archive confirm dialog, the archive list, and the archived
# page must all lay out on the near-square inner screen. Alpha is live
# here (leg 8 unarchived it), so archive it again inside this leg.
unfold() {
    adb_e shell wm size 2076x2152
    adb_e shell wm density 480
    sleep 2
}
e2e_tap_text "Alpha Show"
e2e_wait_text "Alpha Episode One" 30
unfold
e2e_wait_text "Alpha Episode One" 30    # recreated, still the podcast page
e2e_tap_text "Podcast options"
e2e_wait_text "Archive" 15
e2e_tap_text "Archive"
e2e_wait_text "Archive Alpha Show?" 15
shot 15-unfolded-archive-dialog
e2e_tap_text "Archive"
e2e_wait_text "More options" 15         # back on subscriptions (unfolded)
e2e_tap_text "More options"
e2e_wait_text "Archived podcasts" 10
e2e_tap_text "Archived podcasts"
e2e_wait_text "Alpha Show" 15
e2e_assert_text "A–Z"
shot 16-unfolded-archive-list
# cycle: reset -> unfold again; nothing may drift.
adb_e shell wm size reset
adb_e shell wm density reset
sleep 2
unfold
e2e_wait_text "Alpha Show" 15
e2e_assert_text "A–Z"
shot 17-unfolded-after-cycle
adb_e shell wm size reset
adb_e shell wm density reset
sleep 2
e2e_wait_text "Alpha Show" 15
shot 18-folded-after-cycle

note "PASS"
