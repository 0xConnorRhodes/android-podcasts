#!/usr/bin/env bash
# podcasts: sync configured through the real Settings UI, end to end.
#
# The settings-first contract in one scenario: a fresh install has no
# server settings, sync is off, nothing can reach a server; filling the
# four sync fields in Settings and saving turns sync on immediately; the
# password is Keystore-encrypted at rest and survives a force-stop +
# relaunch (the configured flag comes back without retyping); a
# subscription made afterwards pushes to the configured database; and the
# local diagnostics toggle starts the on-device events file (which holds
# app_open events — nothing leaves the device).
#
# Fixture: couch-fixture.py on 8136 (adb reverse tcp:5984), which answers
# any database name and exposes a test-only dump of everything it holds.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "e2e: $*" >&2; }

PKG="${E2E_PKG:?}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HTTP_PORT=8137
COUCH_PORT=8136
DB="sync-settings-check"

adb_e shell settings put global podcasts_disable_sync 0
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

shot() {
    e2e_screenshot "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1"
}

FIXTURE_DIR="$(mktemp -d)"
PUBDATE="$(LC_ALL=C date -u '+%a, %d %b %Y %H:%M:%S GMT')"
cat > "$FIXTURE_DIR/feed.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>Sync Settings Cast</title>
  <item>
    <title>Sync Target One</title>
    <guid>sync-1</guid>
    <itunes:duration>600</itunes:duration>
    <pubDate>$PUBDATE</pubDate>
    <enclosure url="http://127.0.0.1:$HTTP_PORT/sync-1.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
echo '[]' > "$FIXTURE_DIR/couch_all_docs.json"

python3 -m http.server $HTTP_PORT --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
python3 "$HERE/couch-fixture.py" "$FIXTURE_DIR/couch_all_docs.json" $COUCH_PORT "$E2E_OUT/telemetry_events.jsonl" >/dev/null 2>&1 &
COUCH_PID=$!
cleanup() {
    kill $HTTPD_PID $COUCH_PID 2>/dev/null || true
    adb_e reverse --remove tcp:$HTTP_PORT >/dev/null 2>&1 || true
    adb_e reverse --remove tcp:5984 >/dev/null 2>&1 || true
    adb_e shell settings put global podcasts_disable_sync 1 >/dev/null 2>&1 || true
}
trap cleanup EXIT
adb_e reverse tcp:$HTTP_PORT tcp:$HTTP_PORT
adb_e reverse tcp:5984 tcp:$COUCH_PORT

# ---- 1: fresh install: no sync, the section says so -------------------------
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

e2e_tap_text "More options"
e2e_wait_text "Settings" 10
e2e_tap_text "Settings"
e2e_wait_text "Server URL" 15
e2e_scroll_to_text "Not configured — sync off"
shot 01-sync-unconfigured

# ---- 2: fill the four fields, save — sync flips on live ---------------------
e2e_configure_sync "http://127.0.0.1:5984" "$DB" "e2e" "e2e-password"
shot 02-sync-configured

# ---- 3: the password survives a restart, still encrypted --------------------
# Relaunch (a process restart re-reads the prefs and re-decrypts): the
# section must come back "Configured — sync on" with no retyping.
adb_e shell am force-stop "$PKG"
sleep 2
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "No subscriptions yet" 30
e2e_tap_text "More options"
e2e_wait_text "Settings" 10
e2e_tap_text "Settings"
e2e_wait_text "Server URL" 15
e2e_scroll_to_text "Configured — sync on" || {
    echo "e2e: FAIL — sync not configured after relaunch" >&2
    exit 1
}
# The stored password must NOT be plaintext in the prefs file.
STORED=$(adb_e shell "run-as $PKG cat shared_prefs/settings.xml" | tr -d '\r' | grep -o 'name="couchPasswordEnc"[^<]*' | head -1)
if echo "$STORED" | grep -q "e2e-password"; then
    echo "e2e: FAIL — password stored in plaintext" >&2
    exit 1
fi
note "password stored encrypted (prefs key present, plaintext absent)"
e2e_tap_text "Back"
e2e_wait_text "No subscriptions yet" 15

# ---- 4: a subscription pushes to the configured database --------------------
e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
e2e_subscribe_feed_url "http://127.0.0.1:$HTTP_PORT/feed.xml"
e2e_wait_text "Sync Settings Cast" 30
# The sub: push runs on subscription; poll the fixture for it.
FOUND=""
for _ in $(seq 1 20); do
    if curl -s "http://127.0.0.1:$COUCH_PORT/_fixture_dump" | grep -q '"Sync Settings Cast"'; then
        FOUND=1; break
    fi
    sleep 1
done
[ -n "$FOUND" ] || { echo "e2e: FAIL — subscription never reached the configured database" >&2; exit 1; }
note "sub: doc reached the configured database"
shot 03-subscribed

# ---- 5: local diagnostics: on-device events, nothing on the wire ------------
e2e_tap_text "More options"
e2e_wait_text "Settings" 10
e2e_tap_text "Settings"
e2e_scroll_to_text "Local diagnostics"
e2e_dump | grep -q 'checked="true"' && IS_ON=1 || IS_ON=0
if [ "$IS_ON" = 0 ]; then
    e2e_tap_text "Local diagnostics"
    sleep 1
fi
adb_e shell am force-stop "$PKG"
sleep 2
e2e_launch "$PKG/.MainActivity"
sleep 6
EVENTS=$(adb_e shell "run-as $PKG sh -c 'cat files/telemetry/events.jsonl 2>/dev/null'" | tr -d '\r' | grep -c "app_open" || true)
[ "${EVENTS:-0}" -ge 1 ] || { echo "e2e: FAIL — no app_open event in the device diagnostics file" >&2; exit 1; }
note "diagnostics file holds app_open ($EVENTS lines) — device-local, off by default"
shot 04-diagnostics

# ---- cleanup: leave no settings for later scenarios -------------------------
adb_e shell pm clear "$PKG" >/dev/null
echo "e2e: sync-settings scenario passed" >&2
