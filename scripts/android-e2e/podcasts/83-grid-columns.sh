#!/usr/bin/env bash
# podcasts: tile grid columns follow posture: 3 folded, 6 unfolded.
# Covers home grid and the grid inside an open folder, in both postures:
# first-row tile counts (3 folded / 6 unfolded on 7 home tiles and on 6
# folder members), hold-drag reorder in both postures, order surviving
# fold/unfold, an open folder surviving fold/unfold, the folder-open
# expand landing on the unfolded grid, persistence across relaunch, and
# folded + unfolded screenshots with status-bar legibility.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
note() { echo "scenario: $*" >&2; }
PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
FIXTURE_DIR="$(mktemp -d)"
for spec in "a ColAlpha" "b ColBeta" "c ColGamma" "d ColDelta" "e ColEcho" "f ColFoxtrot" "g ColGolf"; do
  set -- $spec
  cat > "$FIXTURE_DIR/$1.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>$2</title><item><title>$2 Episode</title><guid>$1-1</guid><enclosure url="http://127.0.0.1:8123/$1.wav" type="audio/wav" length="1000"/></item></channel></rss>
XML
  printf 'x' > "$FIXTURE_DIR/$1.wav"
done
python3 -m http.server 8123 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true; adb_e shell wm size reset >/dev/null 2>&1 || true; adb_e shell wm density reset >/dev/null 2>&1 || true' EXIT
adb_e reverse tcp:8123 tcp:8123
ALL="ColAlpha ColBeta ColGamma ColDelta ColEcho ColFoxtrot ColGolf"
SIX="ColGamma ColDelta ColEcho ColFoxtrot ColGolf ColBeta"
# First-row check: exactly EXPECTED of NAMES share the topmost tile row.
assert_first_row() { # EXPECTED NAME...
  local expected="$1"; shift
  local waited=0
  while true; do
    if e2e_dump | EXPECTED="$expected" NAMES="$*" python3 -c '
import os,re,sys
xml=sys.stdin.read(); pos={}
for node in re.finditer(r"<node [^>]*>",xml):
  tag=node.group(0); tm=re.search(r"text=\"([^\"]*)\"",tag); dm=re.search(r"content-desc=\"([^\"]*)\"",tag)
  name=tm.group(1) if tm and tm.group(1) else (dm.group(1) if dm else "")
  if name in os.environ["NAMES"].split() and name not in pos:
    bm=re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"",tag)
    if bm: pos[name]=((int(bm.group(1))+int(bm.group(3)))//2,(int(bm.group(2))+int(bm.group(4)))//2)
names=os.environ["NAMES"].split()
if len(pos)<len(names): sys.exit(1)
miny=min(y for _,y in pos.values())
count=sum(1 for _,y in pos.values() if abs(y-miny)<=40)
sys.exit(0 if count==int(os.environ["EXPECTED"]) else 1)
'; then return 0; fi
    [ "$waited" -ge 15 ] && { echo "e2e: first row != $expected for: $*" >&2; return 1; }
    sleep 1; waited=$((waited+1))
  done
}
wait_before() { # FIRST SECOND [TIMEOUT]
  local first="$1" second="$2" timeout="${3:-10}" waited=0
  while true; do
    if e2e_dump | FIRST="$first" SECOND="$second" python3 -c '
import os,re,sys
xml=sys.stdin.read(); pos={}
for node in re.finditer(r"<node [^>]*>",xml):
  tag=node.group(0); tm=re.search(r"text=\"([^\"]*)\"",tag); dm=re.search(r"content-desc=\"([^\"]*)\"",tag)
  name=tm.group(1) if tm and tm.group(1) else (dm.group(1) if dm else "")
  for n in (os.environ["FIRST"],os.environ["SECOND"]):
    if name==n and n not in pos:
      bm=re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"",tag)
      if bm: pos[n]=((int(bm.group(1))+int(bm.group(3)))//2,(int(bm.group(2))+int(bm.group(4)))//2)
need=(os.environ["FIRST"],os.environ["SECOND"])
if all(n in pos for n in need):
  (x1,y1),(x2,y2)=pos[need[0]],pos[need[1]]
  sys.exit(0 if (y1<y2-20 or (abs(y1-y2)<=20 and x1<x2)) else 1)
sys.exit(1)
'; then return 0; fi
    [ "$waited" -ge "$timeout" ] && { echo "e2e: '$first' not before '$second'" >&2; return 1; }
    sleep 1; waited=$((waited+1))
  done
}
center() { e2e_node_center "$1"; }
drag() {
  local x1 y1 x2 y2; read -r x1 y1 <<< "$(center "$1")"; read -r x2 y2 <<< "$(center "$2")"
  adb_e shell input draganddrop "$x1" "$y1" "$x2" "$y2" 2000; sleep 1
}
hold_release() {
  local x y; read -r x y <<< "$(center "$1")"
  adb_e shell input draganddrop "$x" "$y" "$x" "$y" 2000; sleep 1
}
add_feed() {
  e2e_tap_text "More options"; e2e_wait_text "Add podcast" 10; e2e_tap_text "Add podcast"
  e2e_wait_text "Paste an RSS feed URL" 15
  e2e_subscribe_feed_url "http://127.0.0.1:8123/$1"
  e2e_wait_text "$2" 30; adb_e shell input keyevent 4; e2e_wait_text "$2" 10
}
unfold() { adb_e shell wm size 2076x2152; adb_e shell wm density 480; sleep 3; }
fold() { adb_e shell wm size reset >/dev/null 2>&1 || true; adb_e shell wm density reset >/dev/null 2>&1 || true; sleep 3; }
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30
add_feed a.xml "ColAlpha"
add_feed b.xml "ColBeta"
add_feed c.xml "ColGamma"
add_feed d.xml "ColDelta"
add_feed e.xml "ColEcho"
add_feed f.xml "ColFoxtrot"
add_feed g.xml "ColGolf"
e2e_tap_text "Change view"; e2e_wait_text "Grid view" 10; e2e_tap_text "Grid view"; sleep 1
# --- folded home: 3 columns, drag reorder -----------------------------------
assert_first_row 3 $ALL || exit 1
e2e_screenshot 01-home-folded-3col
e2e_assert_status_bar_legible "$E2E_OUT/01-home-folded-3col.png" folded || exit 1
note "folded home grid: 3 in first row of 7"
drag "ColAlpha" "ColBeta"
wait_before "ColBeta" "ColAlpha" 10 || { echo "e2e: folded hold drag did not reorder" >&2; exit 1; }
note "folded hold drag reordered home"
# --- unfolded home: 6 columns, order survives, drag reorder -----------------
unfold
e2e_wait_text "ColGolf" 20
assert_first_row 6 $ALL || exit 1
wait_before "ColBeta" "ColAlpha" 10 || { echo "e2e: order lost on unfold" >&2; exit 1; }
e2e_screenshot 02-home-unfolded-6col
e2e_assert_status_bar_legible "$E2E_OUT/02-home-unfolded-6col.png" unfolded || exit 1
note "unfolded home grid: 6 in first row of 7, order preserved"
drag "ColBeta" "ColAlpha"
wait_before "ColAlpha" "ColBeta" 10 || { echo "e2e: unfolded hold drag did not reorder" >&2; exit 1; }
note "unfolded hold drag reordered home"
fold
e2e_wait_text "ColGolf" 20
assert_first_row 3 $ALL || exit 1
note "refolded home grid back to 3 columns"
# --- folder with 6 members ---------------------------------------------------
e2e_tap_text "More options"; e2e_wait_text "New Folder" 10; e2e_tap_text "New Folder"
e2e_wait_text "Folder name" 10
adb_e shell "input text 'Box'"
e2e_tap_text "Create"
e2e_wait_text "Box" 10
for t in ColGamma ColDelta ColEcho ColFoxtrot ColGolf ColBeta; do
  hold_release "$t"
  e2e_wait_text "Move to folder: Box" 15
  e2e_tap_text "Move to folder: Box"
  e2e_wait_gone "$t" 10
done
note "6 podcasts filed into Box via hold-release menu"
# --- folder grid folded: 3 columns -------------------------------------------
e2e_tap_text "Box"; e2e_wait_text "ColGamma" 15
assert_first_row 3 $SIX || exit 1
e2e_screenshot 03-folder-folded-3col
e2e_assert_status_bar_legible "$E2E_OUT/03-folder-folded-3col.png" folded || exit 1
note "folded folder grid: 3 in first row of 6"
adb_e shell input keyevent 4; e2e_wait_text "ColAlpha" 10
# --- open folder unfolded: expand lands on 6-column grid ----------------------
unfold
e2e_wait_text "Box" 20
e2e_tap_text "Box"; e2e_wait_text "ColGamma" 15
assert_first_row 6 $SIX || exit 1
e2e_screenshot 04-folder-unfolded-6col
e2e_assert_status_bar_legible "$E2E_OUT/04-folder-unfolded-6col.png" unfolded || exit 1
note "unfolded folder grid: 6 in first row of 6 (expand landed on 6 columns)"
drag "ColGamma" "ColDelta"
wait_before "ColDelta" "ColGamma" 10 || { echo "e2e: unfolded folder drag did not reorder" >&2; exit 1; }
note "unfolded hold drag reordered inside folder"
# --- fold while folder is open: stays open, back to 3 columns ------------------
fold
e2e_wait_text "ColDelta" 20
assert_first_row 3 $SIX || exit 1
if e2e_text_on_screen "ColAlpha"; then echo "e2e: folding left the open folder" >&2; exit 1; fi
e2e_screenshot 05-folder-refolded-3col
e2e_assert_status_bar_legible "$E2E_OUT/05-folder-refolded-3col.png" folded || exit 1
note "open folder survived fold, back to 3 columns"
# --- persistence ----------------------------------------------------------------
adb_e shell am force-stop "$PKG"
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Box" 30; e2e_wait_text "ColAlpha" 10
if e2e_text_on_screen "ColBeta"; then echo "e2e: Beta leaked to home after restart" >&2; exit 1; fi
e2e_tap_text "Box"; e2e_wait_text "ColDelta" 15
wait_before "ColDelta" "ColGamma" 10 || { echo "e2e: folder order not persisted" >&2; exit 1; }
assert_first_row 3 $SIX || exit 1
note "membership and folder order persisted across restart"
echo "e2e: PASS - grid columns 3 folded / 6 unfolded on home and folder grids, drag reorder both postures, order/open-folder survive fold+unfold, expand lands unfolded, persistence" >&2
