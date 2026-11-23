#!/usr/bin/env bash
# podcasts: add a show by its Apple Podcasts URL — resolves via the public
# iTunes lookup API to feeds.simplecast.com, then fetches the RSS.
#
# Regression for 2026-11-09: on the phone, pasting this exact URL failed
# with "Couldn't fetch that feed (offline)" while Wi-Fi worked — the
# add-dialog lookup succeeded but FeedFetcher's offline gate (a connectivity
# snapshot frozen at process start) refused the real fetch. Real network,
# no fixtures, sync disabled like 20-add-live-feed.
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
adb_e shell "input text 'https://podcasts.apple.com/us/podcast/the-headlines/id1758855019'"
e2e_tap_text "Subscribe"

# Success = the podcast screen for the show (RSS channel title, resolved
# through itunes.apple.com/lookup?id=1758855019). Failure = the dialog
# error text; dump FeedFetcher's logcat either way so any failure names
# its exact cause (offline / HTTP nnn / UnknownHostException / ...).
RC=0
if e2e_wait_text "The Headlines" 60; then
    note "apple url added: podcast screen shows The Headlines"
    e2e_screenshot 01-added
    e2e_assert_text "episodes"
else
    RC=1
    note "ADD FAILED — dialog error text:"
    if e2e_text_on_screen "Couldn't fetch that feed"; then
        note "  'Couldn't fetch that feed' shown"
    fi
    if e2e_text_on_screen "Couldn't resolve that Apple Podcasts link"; then
        note "  'Couldn't resolve that Apple Podcasts link' shown"
    fi
    e2e_screenshot 02-failed
fi

note "FeedFetcher logcat:"
adb_e logcat -d -s FeedFetcher:* 2>/dev/null | tail -40 | sed 's/^/  /' >&2 || true

exit $RC
