#!/usr/bin/env bash
# podcasts2: home + add-feed smoke.
#
# Verifies, on a fresh emulator:
#   1. the empty state renders ("No subscriptions yet")
#   2. the Add dialog opens and accepts a URL; a subscription row for the
#      feed appears (RSS fetched from a local httpd fixture)
#   3. the episode list renders from the parsed feed
#
# Fixture: a static RSS file served over the emulator's loopback via
# `adb reverse` (python3 http.server on the host). Hermetic: the sync/api
# hosts are blocked (adb root + /etc/hosts) so the fixture can never read
# or write the real CouchDB — adb root restarts adbd, which clears reverse
# rules, so root comes FIRST, before the reverse setup.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"

# Hermetic: block sync/api hosts (google_apis images allow adb root).
adb_e root >/dev/null 2>&1 || true
adb_e wait-for-device
sleep 2
adb_e remount >/dev/null 2>&1 || true
adb_e shell "grep -q 'db.example.com' /etc/hosts" 2>/dev/null ||
    adb_e shell "echo '127.0.0.1 db.example.com api.example.com' >> /etc/hosts"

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
    <enclosure url="http://127.0.0.1:8123/e2e-1.mp3" type="audio/mpeg" length="1000"/>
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
printf 'x' > "$FIXTURE_DIR/e2e-1.mp3"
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

e2e_tap_text "Add feed"
e2e_wait_text "Paste an RSS feed URL or a video channel URL." 15
adb_e shell "input text 'http://127.0.0.1:8123/feed.xml'"
e2e_tap_text "Subscribe"
e2e_wait_text "E2E Show" 30
e2e_screenshot 02-subscribed

# episode list from the parsed feed
e2e_tap_text "E2E Show"
e2e_wait_text "E2E Episode One" 30
e2e_wait_text "E2E Episode Two" 15
e2e_screenshot 03-episodes
