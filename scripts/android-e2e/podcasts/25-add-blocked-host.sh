#!/usr/bin/env bash
# podcasts2: add a live feed when the phone's network path to the host is
# BLOCKED — the example-extras regression (2026-11): the feed adds fine on
# a clean AVD but the user's phone couldn't reach feeds.example.com, so the
# dialog just said "Couldn't fetch that feed".
#
# Replication: block resolution of the host on the AVD via /etc/hosts
# (needs adb root, fine on google_apis images), then add the real feed.
# The app must fall back to GET /feeds/fetch on the api server and the
# podcast must still land. Hosts file is restored on exit.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts2_disable_sync 1

# --- block the host on the AVD -------------------------------------------
restore_hosts() {
    adb_e root >/dev/null 2>&1 || true
    adb_e remount >/dev/null 2>&1 || true
    adb_e shell "grep -v 'feeds.example.com' /system/etc/hosts > /data/local/tmp/hosts.restored 2>/dev/null; cp /data/local/tmp/hosts.restored /system/etc/hosts" >/dev/null 2>&1 || true
    adb_e unroot >/dev/null 2>&1 || true
}
trap restore_hosts EXIT

adb_e root >/dev/null
adb_e remount >/dev/null
HOSTS_BEFORE=$(adb_e shell cat /system/etc/hosts)
printf '%s\n127.0.0.1 feeds.example.com\n' "$HOSTS_BEFORE" > /tmp/e2e-hosts
adb_e push /tmp/e2e-hosts /system/etc/hosts >/dev/null
note "hosts entry: $(adb_e shell grep example /system/etc/hosts)"

# --- add the feed while the host is unreachable ---------------------------
adb_e shell pm clear "$PKG" >/dev/null
adb_e logcat -c
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

e2e_tap_text "Add feed"
e2e_wait_text "Paste an RSS feed URL" 15
adb_e shell "input text 'https://feeds.example.com/extras/rss'"
e2e_tap_text "Subscribe"

RC=0
if e2e_wait_text "Jupiter Extras" 60; then
    note "feed added despite blocked host (server fallback worked)"
    e2e_screenshot 01-added-via-fallback
else
    RC=1
    note "ADD FAILED with blocked host"
    if e2e_text_on_screen "Couldn't fetch that feed"; then
        note "  dialog error shown:"
        e2e_dump | grep -oE '[^"]*Couldn'"'"'t fetch[^"]*' | tail -1 | sed 's/^/    /' >&2
    fi
    e2e_screenshot 02-failed
fi

note "FeedFetcher logcat:"
adb_e logcat -d -s FeedFetcher:* 2>/dev/null | tail -30 | sed 's/^/  /' >&2 || true

exit $RC
