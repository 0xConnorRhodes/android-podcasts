#!/usr/bin/env bash
# podcasts: folders (approved Podcasts Folders Mockup v3 design).
# Covers: create folder + empty state, Move to folder via hold-release
# context menu, press-and-move does NOT reorder, hold-activated drag
# reorder on home grid and inside a folder (real `input draganddrop`,
# which holds in place for the long-press before moving), drag a podcast
# onto a folder tile to file it, list view folder pinning + counts,
# persistence across force-stop relaunch, folded + unfolded screenshots
# with status-bar legibility.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
note() { echo "scenario: $*" >&2; }
PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
FIXTURE_DIR="$(mktemp -d)"
for spec in "a FolderAlpha Alpha" "b FolderBeta Beta" "c FolderGamma Gamma"; do
  set -- $spec
  cat > "$FIXTURE_DIR/$1.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>$2</title><item><title>$3 Episode</title><guid>$1-1</guid><enclosure url="http://127.0.0.1:8123/$1.wav" type="audio/wav" length="1000"/></item></channel></rss>
XML
  printf 'x' > "$FIXTURE_DIR/$1.wav"
done
python3 -m http.server 8123 --directory "$FIXTURE_DIR" >/dev/null 2>&1 &
HTTPD_PID=$!
trap 'kill $HTTPD_PID 2>/dev/null || true; adb_e shell wm size reset >/dev/null 2>&1 || true; adb_e shell wm density reset >/dev/null 2>&1 || true' EXIT
adb_e reverse tcp:8123 tcp:8123
# Grid-order check: FIRST tile precedes SECOND in row-major order.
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
drag() { # TARGET_FROM TARGET_TO — real hold-activated drag
  local x1 y1 x2 y2; read -r x1 y1 <<< "$(center "$1")"; read -r x2 y2 <<< "$(center "$2")"
  adb_e shell input draganddrop "$x1" "$y1" "$x2" "$y2" 2000; sleep 1
}
hold_release() { # TARGET — hold in place, release: opens context menu
  local x y; read -r x y <<< "$(center "$1")"
  adb_e shell input draganddrop "$x" "$y" "$x" "$y" 2000; sleep 1
}
add_feed() {
  e2e_tap_text "More options"; e2e_wait_text "Add podcast" 10; e2e_tap_text "Add podcast"
  e2e_wait_text "Paste an RSS feed URL" 15
  e2e_subscribe_feed_url "http://127.0.0.1:8123/$1"
  e2e_wait_text "$2" 30; adb_e shell input keyevent 4; e2e_wait_text "$2" 10
}
adb_e shell pm clear "$PKG" >/dev/null
e2e_launch "$PKG/.MainActivity"
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_wait_text "No subscriptions yet" 30
add_feed a.xml "FolderAlpha"
add_feed b.xml "FolderBeta"
add_feed c.xml "FolderGamma"
# switch to grid view
e2e_tap_text "Change view"; e2e_wait_text "Grid view" 10; e2e_tap_text "Grid view"; sleep 1
e2e_screenshot 01-grid-home
e2e_assert_status_bar_legible "$E2E_OUT/01-grid-home.png" folded || exit 1
note "grid home with 3 podcasts"
# --- create folder + empty state -------------------------------------------
e2e_tap_text "More options"; e2e_wait_text "New Folder" 10; e2e_tap_text "New Folder"
e2e_wait_text "Folder name" 10
adb_e shell "input text 'News'"
e2e_tap_text "Create"
e2e_wait_text "News" 10
e2e_screenshot 02-folder-created
note "folder created"
e2e_tap_text "News"
e2e_wait_text "No podcasts yet" 15
e2e_screenshot 03-folder-empty
note "empty folder state"
adb_e shell input keyevent 4; e2e_wait_text "FolderAlpha" 10
# --- move via hold-release context menu ------------------------------------
hold_release "FolderAlpha"
e2e_wait_text "Move to folder: News" 15
e2e_tap_text "Move to folder: News"
e2e_wait_gone "FolderAlpha" 10
note "menu move filed Alpha into News"
e2e_tap_text "News"; e2e_wait_text "FolderAlpha" 15
e2e_screenshot 04-folder-with-alpha
adb_e shell input keyevent 4; e2e_wait_text "FolderBeta" 10
# --- press-and-move does NOT reorder ---------------------------------------
wait_before "FolderBeta" "FolderGamma" 10 || exit 1
BX=$(center "FolderBeta"); set -- $BX; BX1=$1; BY1=$2
GX=$(center "FolderGamma"); set -- $GX; GX1=$1; GY1=$2
adb_e shell input swipe "$BX1" "$BY1" "$GX1" "$GY1" 200; sleep 1
wait_before "FolderBeta" "FolderGamma" 5 || { echo "e2e: press-and-move reordered" >&2; exit 1; }
note "press-and-move did not reorder"
# --- hold drag reorders home grid ------------------------------------------
drag "FolderBeta" "FolderGamma"
wait_before "FolderGamma" "FolderBeta" 10 || { echo "e2e: hold drag did not reorder home" >&2; exit 1; }
e2e_screenshot 05-home-reordered
note "hold drag reordered home grid"
# --- drag onto folder files it ----------------------------------------------
drag "FolderBeta" "News"
e2e_wait_gone "FolderBeta" 10
note "drag onto folder filed Beta"
# --- inside-folder drag reorder ---------------------------------------------
e2e_tap_text "News"; e2e_wait_text "FolderAlpha" 15; e2e_wait_text "FolderBeta" 10
wait_before "FolderAlpha" "FolderBeta" 10 || exit 1
drag "FolderBeta" "FolderAlpha"
wait_before "FolderBeta" "FolderAlpha" 10 || { echo "e2e: hold drag did not reorder inside folder" >&2; exit 1; }
e2e_screenshot 06-folder-reordered
note "hold drag reordered inside folder"
# --- persistence -------------------------------------------------------------
adb_e shell am force-stop "$PKG"
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "News" 30; e2e_wait_text "FolderGamma" 10
if e2e_text_on_screen "FolderBeta"; then echo "e2e: Beta leaked to home after restart" >&2; exit 1; fi
e2e_tap_text "News"; e2e_wait_text "FolderBeta" 15
wait_before "FolderBeta" "FolderAlpha" 10 || { echo "e2e: folder order not persisted" >&2; exit 1; }
note "membership and folder order persisted across restart"
adb_e shell input keyevent 4; e2e_wait_text "FolderGamma" 10
# --- list view: folders pinned top + counts ---------------------------------
e2e_tap_text "Change view"; e2e_wait_text "List view" 10; e2e_tap_text "List view"; sleep 1
e2e_wait_text "2 podcasts" 10
wait_before "News" "FolderGamma" 10 || exit 1
e2e_screenshot 07-list-view
e2e_assert_status_bar_legible "$E2E_OUT/07-list-view.png" folded || exit 1
note "list view pins folder at top with 2 podcasts count"
# --- unfolded ----------------------------------------------------------------
e2e_tap_text "Change view"; e2e_wait_text "Grid view" 10; e2e_tap_text "Grid view"; sleep 1
adb_e shell wm size 2076x2152; adb_e shell wm density 480; sleep 3
e2e_wait_text "News" 20
e2e_screenshot 08-grid-unfolded
e2e_assert_status_bar_legible "$E2E_OUT/08-grid-unfolded.png" unfolded || exit 1
adb_e shell wm size reset >/dev/null 2>&1 || true; adb_e shell wm density reset >/dev/null 2>&1 || true
note "unfolded grid renders, status bar legible"
echo "e2e: PASS - folders create/empty, menu move, press-move no reorder, hold drag reorder home+folder, drag-onto-folder filing, list pinning+counts, persistence, folded+unfolded" >&2
