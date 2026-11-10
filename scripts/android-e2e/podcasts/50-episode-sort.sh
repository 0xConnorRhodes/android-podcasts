#!/usr/bin/env bash
# podcasts: per-podcast episode sort order (filter menu feature).
#
# The filter menu (funnel icon, top right of the podcast screen) gains a
# "Sort order" section: Newest first / Oldest first. Per podcast, stored in
# SharedPreferences; unset keeps the feed's own document order (the old
# behavior). Verifies against a fresh emulator:
#   1. the menu contains the new sort options (screenshot)
#   2. default = feed document order (fixture lists oldest-dated first)
#   3. picking "Newest first" re-sorts the list immediately
#   4. per-podcast: podcast B keeps feed order after changing podcast A
#   5. the choice survives leaving + returning and a force-stop relaunch
#   6. "Oldest first" sorts the other way
#
# Fixture: two loopback feeds (adb reverse) whose XML lists episodes
# oldest-dated first, so feed order == oldest first and "Newest first"
# visibly reverses it. No playback, so the wavs are tiny.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
# Clean portrait start: a failed earlier run may have left the unfolded
# wm override stuck to the AVD.
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

FIXTURE_DIR="$(mktemp -d)"
cat > "$FIXTURE_DIR/feed-a.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E Sort Alpha</title>
  <item>
    <title>Alpha January</title>
    <guid>a-1</guid>
    <pubDate>Mon, 01 Jan 2024 05:00:00 GMT</pubDate>
    <enclosure url="http://127.0.0.1:8123/a-1.wav" type="audio/wav" length="1764"/>
  </item>
  <item>
    <title>Alpha February</title>
    <guid>a-2</guid>
    <pubDate>Thu, 01 Feb 2024 05:00:00 GMT</pubDate>
    <enclosure url="http://127.0.0.1:8123/a-2.wav" type="audio/wav" length="1764"/>
  </item>
  <item>
    <title>Alpha March</title>
    <guid>a-3</guid>
    <pubDate>Fri, 01 Mar 2024 05:00:00 GMT</pubDate>
    <enclosure url="http://127.0.0.1:8123/a-3.wav" type="audio/wav" length="1764"/>
  </item>
</channel>
</rss>
XML
cat > "$FIXTURE_DIR/feed-b.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/podcasting-1.0.dtd">
<channel>
  <title>E2E Sort Beta</title>
  <item>
    <title>Beta April</title>
    <guid>b-1</guid>
    <pubDate>Mon, 01 Apr 2024 05:00:00 GMT</pubDate>
    <enclosure url="http://127.0.0.1:8123/b-1.wav" type="audio/wav" length="1764"/>
  </item>
  <item>
    <title>Beta May</title>
    <guid>b-2</guid>
    <pubDate>Wed, 01 May 2024 05:00:00 GMT</pubDate>
    <enclosure url="http://127.0.0.1:8123/b-2.wav" type="audio/wav" length="1764"/>
  </item>
</channel>
</rss>
XML
python3 - "$FIXTURE_DIR" <<'EOF'
import wave, struct, sys, os
for name in ("a-1", "a-2", "a-3", "b-1", "b-2"):
    w = wave.open(os.path.join(sys.argv[1], name + ".wav"), "w")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
    w.writeframes(struct.pack("<h", 0) * 882)  # 0.02 s of silence, never played
    w.close()
EOF

python3 -m http.server 8123 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:8123 tcp:8123

# FIRST's row must sit ABOVE SECOND's (top y bounds, read from ONE dump —
# find+tap from one dump, see $home_repo/apps/android/learnings/android-e2e-uiautomator-stale-dumps).
wait_order() { # FIRST SECOND [TIMEOUT_S]
    local first="$1" second="$2" timeout="${3:-10}" waited=0
    while true; do
        if e2e_dump | FIRST="$first" SECOND="$second" python3 -c '
import os, re, sys
xml = sys.stdin.read()
top = {}
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    if not tm:
        continue
    t = tm.group(1)
    for name in (os.environ["FIRST"], os.environ["SECOND"]):
        if name in t and name not in top:
            bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
            if bm:
                top[name] = int(bm.group(2))
need = (os.environ["FIRST"], os.environ["SECOND"])
if all(n in top for n in need) and top[need[0]] < top[need[1]]:
    sys.exit(0)
sys.exit(1)
'; then return 0; fi
        if [ "$waited" -ge "$timeout" ]; then
            echo "e2e: wrong order — '$first' not above '$second' after ${timeout}s" >&2
            return 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
}

add_feed() { # FILE PODCAST_TITLE — add via the FAB, then back to home
    e2e_tap_text "Add feed"
    e2e_wait_text "Paste an RSS feed URL" 15
    adb_e shell "input text 'http://127.0.0.1:8123/$1'"
    e2e_tap_text "Subscribe"
    e2e_wait_text "$2" 30
    adb_e shell input keyevent 4
    e2e_wait_text "$2" 10   # row visible on home = back navigation landed
}

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30
add_feed feed-a.xml "E2E Sort Alpha"
add_feed feed-b.xml "E2E Sort Beta"

# --- podcast A: default (never chosen) = feed document order -----------------
e2e_tap_text "E2E Sort Alpha"
e2e_wait_text "Alpha January" 30
wait_order "Alpha January" "Alpha February" 15
wait_order "Alpha February" "Alpha March" 15
e2e_screenshot 01-alpha-default-feed-order
note "default order matches the feed document order"

# --- the menu contains the new sort options ----------------------------------
e2e_tap_text "Filter episodes"
e2e_wait_text "Sort order" 10
e2e_wait_text "Newest first" 10
e2e_wait_text "Oldest first" 5
e2e_screenshot 02-menu-with-sort-options

# --- pick Newest first: immediate re-sort ------------------------------------
e2e_tap_text "Newest first"
wait_order "Alpha March" "Alpha February" 10
wait_order "Alpha February" "Alpha January" 10
e2e_screenshot 03-alpha-newest-first
note "Newest first re-sorted the list immediately"

# --- per-podcast: podcast B is untouched -------------------------------------
# Dismiss the popup by tapping the scrim (top-bar title), not by counting
# back presses; then back to home.
e2e_tap_text "E2E Sort Alpha"
sleep 1
adb_e shell input keyevent 4
e2e_wait_text "E2E Sort Beta" 15
e2e_tap_text "E2E Sort Beta"
e2e_wait_text "Beta April" 30
wait_order "Beta April" "Beta May" 15
e2e_screenshot 04-beta-still-feed-order
note "podcast B kept feed order after A was switched"
e2e_tap_text "Filter episodes"
e2e_wait_text "Newest first" 10
e2e_screenshot 05-beta-menu-no-sort-chosen
# Dismiss the popup. Its scrim marks the activity's nodes invisibleToUser
# (same trap as 10-queue's parked sheet), so the title text is not in the
# dump — tap the popup's non-clickable "Sort order" header instead; the
# click falls through to the scrim and closes the menu. Then back to home.
e2e_tap_text "Sort order"
sleep 1
adb_e shell input keyevent 4
e2e_wait_text "E2E Sort Alpha" 15

# --- the choice survives leaving + returning ---------------------------------
e2e_tap_text "E2E Sort Alpha"
e2e_wait_text "Alpha March" 30
wait_order "Alpha March" "Alpha February" 10
e2e_screenshot 06-alpha-after-return
note "sort choice survived leaving and returning"

# --- and a force-stop relaunch (process death) --------------------------------
adb_e shell am force-stop "$PKG"
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "E2E Sort Alpha" 30
e2e_tap_text "E2E Sort Alpha"
e2e_wait_text "Alpha March" 30
wait_order "Alpha March" "Alpha February" 10
e2e_screenshot 07-alpha-after-relaunch
note "sort choice survived a relaunch"

# --- the other direction -------------------------------------------------------
e2e_tap_text "Filter episodes"
e2e_wait_text "Oldest first" 10
e2e_tap_text "Oldest first"
wait_order "Alpha January" "Alpha February" 10
wait_order "Alpha February" "Alpha March" 10
e2e_screenshot 08-alpha-oldest-first
note "Oldest first re-sorted back to feed order"
