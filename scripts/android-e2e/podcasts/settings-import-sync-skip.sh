#!/usr/bin/env bash
# podcasts settings-import × poisoned podcasts_disable_sync: the device-global
# e2e hermeticity flag (set by most scenarios, persists across reboots, and
# scenarios that die before restore leave it behind) used to silence sync in
# EVERY build — v347 read it unconditionally — so an import on such a device
# showed "Sync pull: OK" while adopting nothing, with working Test-connection
# probes and no error anywhere (the 2026-12-22 zero-subscriptions bug).
#
# This scenario pins the honest half of the fix on the e2etest build (the only
# build that still honors the flag): with the flag poisoned, the import pull
# must report "Sync pull: Skipped: …", NEVER "Sync pull: OK", and the subs
# store must stay empty (e2e hermeticity intact: the fixture server is never
# asked for _all_docs). Production builds ignore the flag completely — that
# half is asserted in SyncEngineTest (a skipped pull names its gate) plus the
# App wiring review; the harness cannot run a production build.
#
# Fails on pre-fix code, which printed "Sync pull: OK" for the skipped pull.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
note() { echo "scenario: $*" >&2; }
fail() { echo "e2e: $1" >&2; e2e_dump > "$E2E_OUT/fail-dump.xml" 2>/dev/null || true; e2e_screenshot "fail-screen" || true; exit 1; }

# --- poisoned-flag state, saved so other suites are untouched ---------------
SYNC_KILL_WAS="$(adb_e shell settings get global podcasts_disable_sync 2>/dev/null | tr -d '\r')"
restore_flag() {
    case "$SYNC_KILL_WAS" in
        null|"") adb_e shell settings delete global podcasts_disable_sync >/dev/null 2>&1 || true ;;
        *) adb_e shell settings put global podcasts_disable_sync "$SYNC_KILL_WAS" >/dev/null 2>&1 || true ;;
    esac
}
trap restore_flag EXIT
adb_e shell settings put global podcasts_disable_sync 1 || fail "could not poison the sync flag"

# --- fixture couch with one live sub + one tombstone ------------------------
COUCH_PORT=15988
FIXTURE_DOCS="$E2E_OUT/couch-all-docs.json"
FIXTURE_LOG="$E2E_OUT/couch-fixture-requests.txt"
: > "$FIXTURE_LOG"
cat > "$FIXTURE_DOCS" <<'JSON'
[
  {"_id": "sub:fixture-one", "_rev": "1-a", "type": "sub", "slug": "fixture-one",
   "title": "Fixture One", "feedUrl": "https://example.com/fixture-one.xml",
   "source": "rss", "autoDownload": false,
   "addedAt": "2026-01-01T00:00:00Z", "updatedAt": "2026-11-18T09:00:00Z",
   "device": "fixture"},
  {"_id": "sub:fixture-gone", "_rev": "1-a", "type": "sub", "slug": "fixture-gone",
   "title": "Fixture Gone", "feedUrl": "https://example.com/fixture-gone.xml",
   "source": "rss", "autoDownload": false, "deleted": true,
   "addedAt": "2026-01-01T00:00:00Z", "updatedAt": "2026-10-02T09:00:00Z",
   "device": "fixture"}
]
JSON
python3 "$(dirname "${BASH_SOURCE[0]}")/couch-fixture.py" "$FIXTURE_DOCS" "$COUCH_PORT" "$FIXTURE_LOG" &
COUCH_PID=$!
kill_couch() { kill "$COUCH_PID" 2>/dev/null || true; }
trap 'kill_couch; restore_flag' EXIT
sleep 1
adb_e reverse "tcp:5984" "tcp:$COUCH_PORT" >/dev/null || fail "adb reverse failed"

# --- fresh app, bundle import ----------------------------------------------
BLOB_NAME="podcasts-e2e-skipflag.json"
BLOB_DEVICE="/sdcard/Download/$BLOB_NAME"
BLOB_LOCAL="$E2E_OUT/$BLOB_NAME"
printf '%s' "{\"appId\": \"com.connor.podcasts2\", \"formatVersion\": 1, \"fields\": {\"Server URL\": \"http://127.0.0.1:5984\", \"Database\": \"podcasts-sync\", \"CouchDB username\": \"e2e-user\", \"CouchDB password\": \"e2e-pass\"}}" > "$BLOB_LOCAL"
adb_e push "$BLOB_LOCAL" "$BLOB_DEVICE" >/dev/null || fail "bundle push failed"

media_id() {
    local name="$1" i got
    for i in 1 2 3 4 5; do
        adb_e shell "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/$name" >/dev/null 2>&1
        sleep 1
        got=$(adb_e shell "content query --uri content://media/external/file --projection _id --where \"_display_name='$name'\"" 2>/dev/null |
            grep -oE "_id=[0-9]+" | head -1 | cut -d= -f2)
        [ -n "$got" ] && { echo "$got"; return 0; }
        sleep 1
    done
    return 1
}

adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
adb_e shell pm clear "$PKG" >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell "am start -n $PKG/com.connor.podcasts.MainActivity" >/dev/null
sleep 3
if e2e_text_on_screen "isn't responding"; then
    c=$(e2e_node_center "Wait" 2>/dev/null) && adb_e shell input tap $c
    sleep 3
fi

ID=$(media_id "$BLOB_NAME") || fail "bundle never indexed by MediaStore"
adb_e shell "am start -a android.intent.action.VIEW -p $PKG -t application/json --grant-read-uri-permission -d 'content://media/external/file/$ID'" >/dev/null

e2e_wait_text "Import settings" 30 || fail "open did not land on the import section"
tap_center() { local c; c=$(e2e_node_center "$1") && adb_e shell input tap $c; }
tap_center "Import" || fail "Import button not tappable"

# --- the assertion: skipped, never OK ---------------------------------------
e2e_wait_text "Sync pull:" 30 || fail "sync pull result never shown"
if e2e_text_on_screen "Sync pull: OK"; then
    fail "skipped pull reported as OK (the v347 lie is back)"
fi
e2e_assert_text "Sync pull: Skipped: sync disabled by the podcasts_disable_sync test flag" || \
    fail "skip reason not named verbatim"
e2e_screenshot "skipflag-import-result"

# --- hermeticity: the pull never reached the fixture, store stays empty ------
sleep 2
if grep -q "_all_docs" "$FIXTURE_LOG"; then
    fail "a pull ran despite the poisoned flag (e2e hermeticity broken)"
fi
STORE="$(adb_e shell "run-as $PKG cat shared_prefs/subs.xml" 2>/dev/null)"
if echo "$STORE" | grep -q "fixture-one"; then
    fail "the fixture sub was adopted despite the poisoned flag"
fi
note "settings-import-sync-skip: GREEN"
