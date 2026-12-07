#!/usr/bin/env bash
# podcasts: the Up Next queue must survive an app update.
#
# Connor's report (2026-12-07, after installing v320): "When I install
# an updated version of the podcast's Android app, my queue is wiped
# and is empty on the newly installed version. The currently playing
# podcast is carried over between the updates, but the queue is not."
#
# What the reproduction on the Pixel 8a showed (see
# $home_repo/apps/android/learnings/queue-page-purge-silently-empties-queue.md): the stored
# queue itself survives an over-install — QueueStore and
# LastPlayedStore are both SharedPreferences blobs and both come
# through. What emptied the queue was the queue page's automatic
# purge: it DELETED every stored entry that did not resolve against
# the feed's current cached snapshot, permanently (the deletion
# persists and republishes). A feed refresh whose snapshot no longer
# carries the queued episodes — older episodes roll off a feed's
# window; the first launch after an update refreshes — left every
# entry unresolvable, and the first open of the queue sheet after the
# update wiped the list while the now-playing pointer, which nothing
# purges, carried over. The purge is gone; this scenario is the
# regression guard, in two legs:
#
#   A. seed a queue in order + a now-playing episode, over-install a
#      REAL bumped build (versionCode + 1, same applicationId and
#      signing key — built in the podcasts build clone on the build host),
#      relaunch, and assert the queue is intact in order and the
#      now-playing episode still matches.
#   B. shrink the cached feed snapshot so the queued episodes no
#      longer resolve (the post-refresh state that triggered the
#      wipe), relaunch, OPEN THE QUEUE SHEET, and assert the stored
#      queue is still intact in order. Pre-fix this leg empties the
#      queue (state reads [] and queue.xml is rewritten to "[]").
#
# Device mode (Pixel 8a, e2etest build type) is the target; sync is
# disabled so the local store is the whole story. Production data is
# never touched: the e2etest applicationId has its own data dir.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }
fail() { echo "e2e: FAIL — $*" >&2; exit 1; }

PKG="${E2E_PKG:?}"
NS="${E2E_NS:-$PKG}"
ACTION="com.connor.podcasts.e2e.COMMAND"
PORT=8140
FORGE_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)

adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

cmd() { adb_e shell am broadcast -W -n "$PKG/$NS.e2e.E2eReceiver" -a "$ACTION" "$@" >/dev/null 2>&1 || true; }
state_json() { cmd --es cmd state; sleep 0.5; adb_e shell run-as "$PKG" cat files/e2e/state.json 2>/dev/null | tr -d '\r'; }
wait_queue() { # EXPECTED_JSON_ARRAY TIMEOUT_S LABEL — poll state until the queue matches
    local want="$1" timeout="$2" label="$3" t=0 got=""
    while [ "$t" -lt "$timeout" ]; do
        got=$(state_json | python3 -c 'import json,sys; d=json.load(sys.stdin); print(json.dumps(d.get("queue") or []))' 2>/dev/null || echo "?")
        if [ "$got" = "$want" ]; then note "$label (queue=$got)"; return 0; fi
        sleep 2; t=$((t + 2))
    done
    fail "$label: queue never became $want (last: $got)"
}
now_playing_guid() { state_json | python3 -c 'import json,sys; d=json.load(sys.stdin); print((d.get("nowPlaying") or {}).get("guid") or "")' 2>/dev/null; }

# --- fixture: three 90 s tone episodes --------------------------------------
FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E Show</title>
  <item><title>Ep One</title><guid>u-1</guid><itunes:duration>90</itunes:duration>
    <enclosure url="http://127.0.0.1:$PORT/u-1.wav" type="audio/wav" length="7938044"/></item>
  <item><title>Ep Two</title><guid>u-2</guid><itunes:duration>90</itunes:duration>
    <enclosure url="http://127.0.0.1:$PORT/u-2.wav" type="audio/wav" length="7938044"/></item>
  <item><title>Ep Three</title><guid>u-3</guid><itunes:duration>90</itunes:duration>
    <enclosure url="http://127.0.0.1:$PORT/u-3.wav" type="audio/wav" length="7938044"/></item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR" "$PORT" <<'EOF'
import wave, math, struct, sys
d, port = sys.argv[1], sys.argv[2]
for name, hz in (("u-1", 520), ("u-2", 660), ("u-3", 440)):
    w = wave.open(f"{d}/{name}.wav", "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    frames = bytearray()
    for i in range(44100 * 90):
        frames += struct.pack("<h", int(9000 * math.sin(2 * math.pi * hz * i / 44100)))
    w.writeframes(bytes(frames)); w.close()
EOF
python3 -m http.server "$PORT" --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
cleanup() {
    kill "$HTTPD_PID" 2>/dev/null || true
    adb_e reverse --remove "tcp:$PORT" >/dev/null 2>&1 || true
}
trap cleanup EXIT
for _ in 1 2 3 4 5; do curl -sf "http://127.0.0.1:$PORT/feed.xml" | grep -q "u-1" && break; sleep 0.5; done
adb_e reverse "tcp:$PORT" "tcp:$PORT"

# --- seed: queue [u-1,u-2,u-3], play u-1 -> queue [u-2,u-3], now-playing u-1
V1_CODE=$(adb_e shell dumpsys package "$PKG" | grep -oE 'versionCode=[0-9]+' | head -1 | cut -d= -f2)
[ -n "$V1_CODE" ] || fail "could not read the installed versionCode"
note "installed build: versionCode $V1_CODE"
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
sleep 3
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
# The title extra must be one shell word on the device side (a space
# splits it and mangles the whole intent — see scenario 89).
cmd --es cmd seed --es feedUrl "http://127.0.0.1:$PORT/feed.xml" --es title "E2EShow" --ei count 3
wait_queue '["u-1", "u-2", "u-3"]' 60 "seeded queue in order"
cmd --es cmd play --ei index 0
sleep 4
cmd --es cmd pause_app
sleep 1
wait_queue '["u-2", "u-3"]' 30 "queue after playing the head"
[ "$(now_playing_guid)" = "u-1" ] || fail "now-playing is not u-1 before the update"
note "seeded: queue [u-2, u-3], now-playing u-1"

# --- build the bumped update (versionCode + 1) in the build clone -----------
BRANCH=$(git -C "$FORGE_ROOT" branch --show-current 2>/dev/null || true)
[ -n "$BRANCH" ] || fail "could not read the current branch from $FORGE_ROOT"
V2_CODE=$((V1_CODE + 1))
BUILD_SCRIPT=$(cat <<EOF
set -e
exec 9>~/builds/podcasts.lock
flock -x 9
cd ~/builds/podcasts
git fetch origin "$BRANCH"
git checkout --force --detach "origin/$BRANCH"
VP=apps/android/podcasts/version.properties
sed -i 's/^versionCode=.*/versionCode=$V2_CODE/; s/^versionName=.*/versionName=$V2_CODE/' "\$VP"
cd apps/android/podcasts
./gradlew :app:assembleE2etest -Papp.e2e=true --no-daemon >/tmp/podcasts-v2-build.log 2>&1
cd ~/builds/podcasts
sed -i 's/^versionCode=.*/versionCode=$V1_CODE/; s/^versionName=.*/versionName=$V1_CODE/' "\$VP"
cp apps/android/podcasts/app/build/outputs/apk/e2etest/app-e2etest.apk "/tmp/podcasts-e2etest-v$V2_CODE.apk"
echo "built /tmp/podcasts-e2etest-v$V2_CODE.apk"
EOF
)
if [ "$(hostname -s)" = "build-host" ]; then
    # The runner holds the clone lock for the whole run on this host:
    # build in place, no flock, no checkout (this tree IS the clone).
    ( cd ~/builds/podcasts/apps/android/podcasts \
      && sed -i "s/^versionCode=.*/versionCode=$V2_CODE/; s/^versionName=.*/versionName=$V2_CODE/" version.properties \
      && ./gradlew :app:assembleE2etest -Papp.e2e=true --no-daemon >/tmp/podcasts-v2-build.log 2>&1 \
      && sed -i "s/^versionCode=.*/versionCode=$V1_CODE/; s/^versionName=.*/versionName=$V1_CODE/" version.properties \
      && cp app/build/outputs/apk/e2etest/app-e2etest.apk "/tmp/podcasts-e2etest-v$V2_CODE.apk" ) \
        || fail "bumped build failed on the build host (log: /tmp/podcasts-v2-build.log)"
    V2_APK="/tmp/podcasts-e2etest-v$V2_CODE.apk"
else
    ssh tp "$BUILD_SCRIPT" || fail "bumped build failed on the build host (log there: /tmp/podcasts-v2-build.log)"
    scp -q "tp:/tmp/podcasts-e2etest-v$V2_CODE.apk" "$FIXTURE_DIR/v2.apk" || fail "could not pull the bumped APK back"
    V2_APK="$FIXTURE_DIR/v2.apk"
fi
note "update build ready: versionCode $V2_CODE"

# --- leg A: real over-install update -----------------------------------------
adb_e install -r "$V2_APK" >/dev/null || fail "over-install of the bumped build failed"
GOT_CODE=$(adb_e shell dumpsys package "$PKG" | grep -oE 'versionCode=[0-9]+' | head -1 | cut -d= -f2)
[ "$GOT_CODE" = "$V2_CODE" ] || fail "after the over-install versionCode is $GOT_CODE, expected $V2_CODE"
note "over-installed: versionCode $V1_CODE -> $GOT_CODE"
e2e_launch "$PKG/.MainActivity"
sleep 4
wait_queue '["u-2", "u-3"]' 30 "leg A: queue intact in order after the update"
[ "$(now_playing_guid)" = "u-1" ] || fail "leg A: now-playing is not u-1 after the update"
note "leg A passed: queue and now-playing survived the update"

# --- leg B: shrunken snapshot + open the queue sheet (the actual wipe) -------
SLUG=$(state_json | python3 -c 'import json,sys; d=json.load(sys.stdin); print((d.get("nowPlaying") or {}).get("slug") or "")')
[ -n "$SLUG" ] || fail "could not read the fixture slug"
cat > "$FIXTURE_DIR/shrunk.json" <<JSON
{"title":"E2E Show","fetchedAtMs":1796678516701,"episodes":[{"guid":"u-1","title":"Ep One","durationSec":90,"enclosureUrl":"http://127.0.0.1:$PORT/u-1.wav","enclosureType":"audio/wav","sizeBytes":7938044}]}
JSON
adb_e shell am force-stop "$PKG"
adb_e push "$FIXTURE_DIR/shrunk.json" /data/local/tmp/shrunk.json >/dev/null
adb_e shell run-as "$PKG" cp /data/local/tmp/shrunk.json "files/feeds/$SLUG.json"
e2e_launch "$PKG/.MainActivity"
sleep 4
wait_queue '["u-2", "u-3"]' 30 "leg B: stored queue intact before opening the sheet"
e2e_tap_text "Up Next queue" || fail "could not open the queue sheet"
sleep 3
e2e_screenshot 01-queue-sheet-after-shrink
wait_queue '["u-2", "u-3"]' 15 "leg B: stored queue intact after opening the sheet"
QUEUE_XML=$(adb_e shell run-as "$PKG" cat shared_prefs/queue.xml 2>/dev/null | tr -d '\r')
echo "$QUEUE_XML" | grep -q "u-2" || fail "leg B: queue.xml no longer holds u-2: $QUEUE_XML"
[ "$(now_playing_guid)" = "u-1" ] || fail "leg B: now-playing is not u-1"
note "leg B passed: opening the queue sheet with a shrunken snapshot left the stored queue intact"
note "PASS: the queue survives an app update"
