#!/usr/bin/env bash
# podcasts: add a REAL live feed over the real network — the regression that
# couldn't be added from the phone (2026-11).
#
# Unlike the other scenarios this fetches over the real network (no
# loopback fixture): it exercises Android's actual TLS/DNS stack, the same
# path the phone uses. The feed is hnrss.org's front-page RSS (a stable,
# plain public feed). Sync stays disabled (killswitch) so nothing touches
# any database. Dumps FeedFetcher's logcat lines so any failure shows its
# exact cause instead of the dialog's generic "Couldn't fetch that feed".
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1

adb_e shell pm clear "$PKG" >/dev/null
adb_e logcat -c
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'https://hnrss.org/frontpage'"
e2e_tap_text "Subscribe"

# Success = the podcast screen for the feed (title from the RSS channel).
# Failure = the dialog error text. Grab FeedFetcher logcat either way.
RC=0
if e2e_wait_text "Hacker News: Front page" 45; then
    note "feed added: podcast screen shows Hacker News: Front page"
    e2e_screenshot 01-added
    e2e_assert_text "Play"
else
    RC=1
    note "ADD FAILED — dialog error text:"
    if e2e_text_on_screen "Couldn't fetch that feed"; then
        note "  'Couldn't fetch that feed' shown"
    fi
    e2e_screenshot 02-failed
fi

note "FeedFetcher logcat:"
adb_e logcat -d -s FeedFetcher:* 2>/dev/null | tail -40 | sed 's/^/  /' >&2 || true

exit $RC
