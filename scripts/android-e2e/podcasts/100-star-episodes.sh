#!/usr/bin/env bash
# podcasts: starred episodes — long-press star menu, synced starred flag,
# Starred filter chips.
#
# The approved design (mockups 2026-12-09): long-pressing an episode row
# opens Movie Player's touch menu AT the press point (top-left at the
# finger, clamped only enough to stay on screen) with "Star episode"
# ("Unstar episode" when already starred); a starred row shows a filled
# orange star on the right side of its bar, left of the trailing buttons;
# and the "Starred" chip filters both episode lists — the all-podcasts New
# inbox and one podcast's page.
#
# Verifies, on a fresh emulator (sync ON against the fake CouchDB — one of
# the few scenarios that runs with sync, like 17-new-page-cold):
#   1. the menu opens at the touch point on an episode row: the "Star
#      episode" item's top-left sits at the pressed coordinates (clamped
#      only when the menu would leave the screen — the press point below
#      is chosen so it fits), folded AND unfolded on the fold AVD
#   2. Star episode toggles: row star appears (content-desc "Starred"),
#      then Unstar episode removes it
#   3. the starred flag reaches the DATABASE: the fake CouchDB's ep: doc
#      for the episode reads starred=true after the star push and false
#      after the unstar (a real read-back of the synced record, not UI
#      state)
#   4. Starred chip on the podcast page: only the starred episodes, chip
#      tap again shows all
#   5. New inbox: the same menu opens at the touch point there, and the
#      Starred chip filters across all podcasts
#   6. everything survives a force-stop + relaunch
#
# Fixture: one feed, three episodes with fresh RFC-1123 pubDates (inside
# the New window), port 8134; couch-fixture.py on 8135 (adb reverse
# tcp:5984). 8133-8135 belong to no other scenario; 8123/8124/8127-8132 do.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "e2e: $*" >&2; }

PKG="${E2E_PKG:?}"
HTTP_PORT=8134
COUCH_PORT=8135

# Sync must be ON for the DB leg; clear the kill-switch a prior run could
# have left (pm clear does not touch global settings).
adb_e shell settings put global podcasts_disable_sync 0
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
trap 'adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true' EXIT

shot() { # NAME — screenshot + status-bar legibility in one step
    e2e_screenshot "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1"
}

shot_active() { # NAME — posture-aware screenshot + status-bar legibility
    e2e_shot_active_display "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1"
}

# ---------------------------------------------------------------- fixture

FIXTURE_DIR="$(mktemp -d)"
PUBDATE="$(LC_ALL=C date -u '+%a, %d %b %Y %H:%M:%S GMT')"
cat > "$FIXTURE_DIR/feed.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel>
  <title>Starred Cast</title>
  <item>
    <title>Star Target One</title>
    <guid>star-1</guid>
    <itunes:duration>1800</itunes:duration>
    <pubDate>$PUBDATE</pubDate>
    <enclosure url="http://127.0.0.1:$HTTP_PORT/star-1.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>Star Target Two</title>
    <guid>star-2</guid>
    <itunes:duration>1800</itunes:duration>
    <pubDate>$PUBDATE</pubDate>
    <enclosure url="http://127.0.0.1:$HTTP_PORT/star-2.mp3" type="audio/mpeg" length="1000"/>
  </item>
  <item>
    <title>Star Target Three</title>
    <guid>star-3</guid>
    <itunes:duration>1800</itunes:duration>
    <pubDate>$PUBDATE</pubDate>
    <enclosure url="http://127.0.0.1:$HTTP_PORT/star-3.mp3" type="audio/mpeg" length="1000"/>
  </item>
</channel>
</rss>
XML
# The fake CouchDB seeds empty; the subscribe's sub: push and every ep:
# push land in it over the run.
echo '[]' > "$FIXTURE_DIR/couch_all_docs.json"

python3 -m http.server $HTTP_PORT --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
python3 "$(dirname "${BASH_SOURCE[0]}")/couch-fixture.py" \
    "$FIXTURE_DIR/couch_all_docs.json" $COUCH_PORT "$E2E_OUT/telemetry_events.jsonl" >/dev/null 2>&1 &
COUCH_PID=$!
trap 'kill $HTTPD_PID $COUCH_PID 2>/dev/null || true' EXIT
adb_e reverse tcp:$HTTP_PORT tcp:$HTTP_PORT
adb_e reverse tcp:5984 tcp:$COUCH_PORT

adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30

# Sync ON through the real Settings UI (the settings-first path — no baked
# URL any more): the fake CouchDB answers any database name over the
# reverse tunnel, so the app is pointed at it like at any server.
e2e_configure_sync "http://127.0.0.1:5984" "starred-cast" "e2e" "e2e-password"
e2e_tap_text "Back"
e2e_wait_text "No subscriptions yet" 15

e2e_tap_text "More options"
e2e_wait_text "Add podcast" 10
e2e_tap_text "Add podcast"
e2e_wait_text "Paste an RSS feed URL" 15
e2e_subscribe_feed_url "http://127.0.0.1:$HTTP_PORT/feed.xml"
e2e_wait_text "Starred Cast" 30
e2e_tap_text "Starred Cast"
e2e_wait_text "Star Target One" 30
e2e_wait_text "Star Target Three" 15
shot 01-podcast-list

# ---------------------------------------------------------------- helpers

# The row star is content-desc "Starred" (exact — the chip's text
# "Starred · N" must NOT read as a row star), and it must sit inside the
# TARGET row: with several starred rows on screen, another row's star
# would satisfy a screen-wide check. Poll: the write lands in the store
# flow synchronously but the recomposition lags a frame or two.
star_in_row() { # TITLE -> 0 when that row carries the star
    e2e_dump | E2E_T="$1" python3 -c '
import os, re, sys
import xml.etree.ElementTree as ET
root = ET.fromstring(sys.stdin.read())
title = os.environ["E2E_T"]
row = None
stars = []
for n in root.iter():
    bm = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
    if not bm:
        continue
    y1, y2 = int(bm.group(2)), int(bm.group(4))
    if n.get("text") == title:
        row = (y1, y2)
    if n.get("content-desc") == "Starred":
        stars.append((y1, y2))
if row and any(s[0] < row[1] and s[1] > row[0] for s in stars):
    sys.exit(0)
sys.exit(1)
'
}

wait_row_star() { # TITLE WANT(true/false) [TIMEOUT_S]
    local title="$1" want="$2" timeout="${3:-10}" waited=0 have
    while true; do
        if star_in_row "$title"; then have=true; else have=false; fi
        [ "$have" = "$want" ] && return 0
        if [ "$waited" -ge "$timeout" ]; then
            echo "e2e: FAIL — '$title' row star never became $want" >&2
            return 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
}

# Long-press a row at a point on its LEFT quarter (the menu is 220dp wide;
# from there it fits without clamping, so its top-left is exactly the
# press point), then wait for the menu. Leaves LAST_PRESS_X/Y set. A held
# press can be eaten by a list rebuild between the bounds read and the
# down, so retry up to three times; the menu item text is the success
# signal (a generic "episode" substring also matches row meta text).
long_press_row() { # TITLE
    local x1 y1 x2 y2 px py try
    read -r x1 y1 x2 y2 <<< "$(e2e_node_bounds "$1")"
    px=$((x1 + (x2 - x1) / 5))
    py=$((y1 + (y2 - y1) / 2))
    for try in 1 2 3; do
        # Held press: the deterministic long press (11-queue's motionevent
        # hold). The menu opens at the timeout while the finger is down;
        # the release leaves it open.
        adb_e shell input motionevent DOWN "$px" "$py"
        sleep 1.2
        adb_e shell input motionevent UP "$px" "$py"
        local waited=0
        while [ "$waited" -lt 6 ]; do
            if e2e_text_on_screen "Star episode" || e2e_text_on_screen "Unstar episode"; then
                LAST_PRESS_X=$px; LAST_PRESS_Y=$py
                return 0
            fi
            sleep 1; waited=$((waited + 1))
        done
        note "long-press try $try on '$1' opened no menu; retrying"
    done
    e2e_dump > "$E2E_OUT/fail-longpress-$1.xml" 2>/dev/null || true
    echo "e2e: FAIL — long-press on '$1' never opened the star menu" >&2
    return 1
}

# Left+top of the menu's first item row ("Star episode" / "Unstar
# episode"). The text node is inset by the item's leading icon and
# content padding; its clickable ANCESTOR is the item row, which fills
# the menu surface's width (x1 = surface left) and starts below the
# surface's 8dp vertical padding (y1). That row is the position reference
# for "the menu opened at the touch point".
menu_item_origin() { # STAR_ITEM_TEXT -> "x1 y1"
    e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
import xml.etree.ElementTree as ET
root = ET.fromstring(sys.stdin.read())
target = os.environ["E2E_TARGET"]
nodes = list(root.iter())
parent = {c: p for p in root.iter() for c in p}
text = next((n for n in nodes if n.get("text") == target), None)
if text is None:
    sys.exit(f"menu item not found: {target}")
node = text
while node in parent and node.get("clickable") != "true":
    node = parent[node]
m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
if not m:
    sys.exit("menu item row has no bounds")
print(m.group(1), m.group(2))
'
}

assert_menu_at_press_point() { # LABEL STAR_ITEM_TEXT — item top-left at the finger
    local label="$1" item="$2" origin ox oy dx dy
    origin=$(menu_item_origin "$item") || {
        e2e_dump > "$E2E_OUT/fail-menu-$label.xml" 2>/dev/null || true
        e2e_screenshot "fail-menu-$label" || true
        echo "e2e: FAIL — $label: $item menu item not found (dump saved)" >&2
        exit 1
    }
    read -r ox oy <<< "$origin"
    # The menu surface's top-left sits at the press point; its first item
    # row starts below the surface's 8dp vertical padding (~22px @440dpi)
    # and shares its left edge.
    dx=$((ox - LAST_PRESS_X)); dy=$((oy - LAST_PRESS_Y - 22))
    if [ "${dx#-}" -gt 30 ] || [ "${dy#-}" -gt 30 ]; then
        echo "e2e: FAIL — $label: menu opened at ($ox,$oy), press was ($LAST_PRESS_X,$LAST_PRESS_Y)" >&2
        exit 1
    fi
    note "$label: menu top-left ($ox,$oy) at press point ($LAST_PRESS_X,$LAST_PRESS_Y) ✓"
}

# Starred state of an ep doc in the fake CouchDB (the record the app
# synced). Prints true / false / absent.
db_starred() { # GUID
    curl -s "http://127.0.0.1:$COUCH_PORT/_fixture_dump" | GUID="$1" python3 -c '
import json, os, sys
guid = os.environ["GUID"]
try:
    docs = json.load(sys.stdin)["docs"]
except Exception:
    print("absent"); sys.exit(0)
for d in docs:
    if d.get("_id", "").startswith("ep:") and d.get("guid") == guid:
        print("true" if d.get("starred") else "false"); sys.exit(0)
print("absent")
' | tr -d '\r\n '
}

assert_db_starred() { # GUID WANT LABEL — poll past the push
    local guid="$1" want="$2" label="$3" got i
    for i in $(seq 1 20); do
        got=$(db_starred "$guid")
        [ "$got" = "$want" ] && { note "$label: db starred=$got"; return 0; }
        sleep 1
    done
    echo "e2e: FAIL — $label: ep doc starred never became $want (last=$got)" >&2
    return 1
}

star_via_menu() { # TITLE — long-press, Star episode, that row's star appears
    long_press_row "$1"
    e2e_tap_text "Star episode"
    wait_row_star "$1" true
}

# The New inbox's chip row scrolls horizontally (four chips overflow a
# phone-width row now that the Starred chip joined it): swipe the Starred
# chip into view before tapping it. The chip row sits under the summary
# line near the top; swipe along its own y when known, else a default.
reveal_starred_chip() {
    local tries=0 x1 y1 x2 y2 sw
    read -r sw _ <<< "$(e2e_disp_size)"
    while true; do
        if read -r x1 y1 x2 y2 <<< "$(e2e_node_bounds_substring 'Starred ·' 2>/dev/null)" \
            && [ -n "$x2" ] && [ "$x2" -le $((sw - 10)) ]; then
            return 0
        fi
        if [ "$tries" -ge 6 ]; then
            echo "e2e: FAIL — Starred chip never scrolled into view" >&2
            return 1
        fi
        y1=${y1:-$((sw * 20 / 100))}; y2=${y2:-$((y1 + 30))}
        adb_e shell input swipe $((sw * 80 / 100)) $(((y1 + y2) / 2)) $((sw * 15 / 100)) $(((y1 + y2) / 2)) 300
        sleep 1
        tries=$((tries + 1))
    done
}

tap_starred_chip() { # COUNT_LABEL e.g. 'Starred · 2'
    reveal_starred_chip
    e2e_tap_text_substring "$1"
}

# ------------------------------------------------------------ leg B: menu

# Frame 1: the menu opens at the touch point, unfolded.
long_press_row "Star Target One"
assert_menu_at_press_point "unfolded podcast row" "Star episode"
shot 02-menu-at-press-point
adb_e shell input keyevent 4                      # back dismisses the popup
e2e_wait_text "Star Target One" 10                # still on the podcast page

# ------------------------------------------------- leg C: star + sync out

# Frame 2: Star episode → the row's filled star appears, and the ep doc in
# the fake CouchDB reads starred=true.
long_press_row "Star Target One"
shot 03-menu-star-item
e2e_tap_text "Star episode"
wait_row_star "Star Target One" true
shot 04-starred-row
assert_db_starred star-1 true "star push"

# Unstar episode: the star goes away again, db reads false.
long_press_row "Star Target One"
e2e_assert_text "Unstar episode"
e2e_tap_text "Unstar episode"
wait_row_star "Star Target One" false
assert_db_starred star-1 false "unstar push"

# Star One and Two for the filter legs.
star_via_menu "Star Target One"
assert_db_starred star-1 true "re-star push"
star_via_menu "Star Target Two"
assert_db_starred star-2 true "star-2 push"
shot 05-two-starred-rows

# ------------------------------------------- leg F: podcast Starred filter

# Frame 4: Starred chip on → only the starred episodes.
e2e_tap_text_substring "Starred · 2"
e2e_wait_gone "Star Target Three" 10
e2e_assert_text "Star Target One"
e2e_assert_text "Star Target Two"
shot 06-podcast-starred-filter
# ...and off again: everything back.
e2e_tap_text_substring "Starred · 2"
e2e_wait_text "Star Target Three" 10
e2e_assert_text "Star Target One"

# ---------------------------------------------------- leg G: New inbox

# Frames 1-3 on the all-podcasts list: menu at the touch point there, and
# the Starred chip filtering across podcasts.
e2e_tap_text "Back"
e2e_wait_text "Starred Cast" 15                   # home grid
e2e_tap_text "New episodes"
e2e_wait_text "Star Target One" 30
long_press_row "Star Target One"
# One is starred by now, so the menu reads Unstar episode — same touch
# point, starred branch of the menu (mockup frame 1's placement).
assert_menu_at_press_point "unfolded New row" "Unstar episode"
shot 07-new-menu-at-press-point
adb_e shell input keyevent 4
e2e_wait_text "Star Target One" 10

tap_starred_chip "Starred · 2"
e2e_wait_gone "Star Target Three" 10
e2e_assert_text "Star Target One"
e2e_assert_text "Star Target Two"
shot 08-new-starred-filter
tap_starred_chip "Starred · 2"
e2e_wait_text "Star Target Three" 10

# -------------------------------------------------------- leg I: fold

# The menu must open at the press point folded too (cover display, own
# density). Two displays = fold-profile AVD; the phone pool AVD answers
# `device_state print-state` too, so the display count is the guard (see
# e2e_is_fold_avd), not posture support.
if e2e_is_fold_avd; then
    e2e_set_posture CLOSED
    sleep 2
    # Activity recreated on the cover display, still on the New inbox.
    e2e_wait_text "Star Target Three" 30
    long_press_row "Star Target Three"
    assert_menu_at_press_point "folded New row" "Star episode"
    shot_active 09-folded-menu
    e2e_tap_text "Star episode"
    wait_row_star "Star Target Three" true
    shot_active 10-folded-starred-row
    assert_db_starred star-3 true "folded star push"
    # and the unstar direction folded: the menu flips its label
    long_press_row "Star Target Three"
    e2e_assert_text "Unstar episode"
    e2e_tap_text "Unstar episode"
    wait_row_star "Star Target Three" false
    assert_db_starred star-3 false "folded unstar push"
    # home grid, then unfold; the activity recreates wherever it was.
    adb_e shell input keyevent 4
    sleep 1
    e2e_set_posture OPENED
    sleep 2
    e2e_wait_text "Starred Cast" 30
else
    note "no foldable posture on this AVD — fold legs skipped"
fi

# --------------------------------------------------- leg H: persistence

adb_e shell am force-stop "$PKG"
sleep 1
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Starred Cast" 30
e2e_tap_text "Starred Cast"
e2e_wait_text "Star Target One" 30
e2e_assert_text "Starred · 2"
wait_row_star "Star Target One" true || { echo "e2e: FAIL — star gone after relaunch" >&2; exit 1; }
shot 11-after-relaunch

echo "e2e: PASS — menu at press point (folded+unfolded), star toggle, db read-back (true/false), podcast + New starred filters, relaunch persistence" >&2
