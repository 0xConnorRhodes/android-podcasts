#!/usr/bin/env bash
# podcasts2: add a live feed when the phone's network path to the host is
# BLOCKED — the example-extras regression (2026-11): the feed adds fine on
# a clean AVD but the user's phone could never fetch it, so the dialog just
# said "Couldn't fetch that feed".
#
# Replication: drop packets to the host's resolved IPs inside the AVD's
# kernel via iptables (adb root; google_apis images allow it — /system
# remount doesn't). Direct fetch must fail, the app must fall back to
# GET /feeds/fetch on the api server, and the podcast must still land.
# Rules are removed on exit.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts2_disable_sync 1

adb_e root >/dev/null
sleep 1

IPS=$(getent ahostsv4 feeds.example.com | awk '{print $1}' | sort -u)
[ -n "$IPS" ] || { echo "e2e: could not resolve feeds.example.com" >&2; exit 1; }
note "blocking ips: $(echo $IPS | tr '\n' ' ')"

restore_iptables() {
    for ip in $IPS; do
        adb_e shell "iptables -D OUTPUT -d $ip -j REJECT" >/dev/null 2>&1 || true
    done
    adb_e unroot >/dev/null 2>&1 || true
}
trap restore_iptables EXIT

for ip in $IPS; do
    adb_e shell "iptables -I OUTPUT -d $ip -j REJECT" >/dev/null || {
        echo "e2e: iptables unavailable on this image — cannot replicate a blocked host" >&2
        exit 1
    }
done
adb_e shell iptables -S OUTPUT | grep -i example >/dev/null 2>&1 || \
    adb_e shell iptables -S OUTPUT | grep REJECT | head -5 >&2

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
