#!/usr/bin/env bash
# podcasts: Settings shows the running version.
#
# Opens Settings and asserts the version line matches the installed
# package's versionName/versionCode read from `dumpsys package` — the same
# numbers PackageManager reports, so the screen cannot drift from the APK.
# Screenshots every posture the AVD offers (real folded/unfolded on fold
# AVDs via emu fold/unfold, wm-override unfolded window on phone AVDs)
# with status-bar legibility checks after each shot.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

PKG="${E2E_PKG:?}"
adb_e shell settings put global podcasts_disable_sync 1
# A prior failed run may have left overrides stuck (they silently flip the
# next run's portrait leg into unfolded).
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true

# Expected values from the INSTALLED package (the ground truth the screen
# must show), not from the source tree. Guarded: lib.sh runs set -e and a
# no-match grep here must not kill the scenario silently.
PKG_VERNAME=$(adb_e shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -m1 'versionName=' | sed 's/.*versionName=//' | awk '{print $1}' || true)
PKG_VERCODE=$(adb_e shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -m1 'versionCode=' | sed 's/.*versionCode=//' | awk '{print $1}' || true)
if [ -z "$PKG_VERNAME" ] || [ -z "$PKG_VERCODE" ]; then
    echo "e2e: FAIL — could not read installed version from dumpsys (name='$PKG_VERNAME' code='$PKG_VERCODE')" >&2
    exit 1
fi
note "installed: versionName=$PKG_VERNAME versionCode=$PKG_VERCODE"
WANT="$PKG_VERNAME (code $PKG_VERCODE)"

adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
e2e_launch "$PKG/.MainActivity"
e2e_dismiss_cling
e2e_wait_text "No subscriptions yet" 30

open_settings() {
    e2e_tap_text "More options"
    e2e_wait_text "Settings" 10
    e2e_tap_text "Settings"
    e2e_wait_text "Swipe down to dismiss player" 15
    e2e_scroll_to_text "Version"
}

assert_version_on_screen() { # LABEL
    if ! e2e_text_on_screen "$WANT"; then
        echo "e2e: FAIL — version line '$WANT' not on screen ($1)" >&2
        e2e_screenshot "fail-version-$1"
        exit 1
    fi
}

shot_and_check() { # NAME LABEL
    e2e_screenshot "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1"
}

# --- posture pass 1: folded / portrait ---------------------------------------
open_settings
assert_version_on_screen folded
shot_and_check 01-settings-folded folded
e2e_tap_text "Back"
e2e_wait_text "No subscriptions yet" 15

# Fold-AVD detection: a fold-profile AVD exposes TWO physical displays
# (cover + inner). `cmd device_state print-state` alone is NOT enough —
# plain phone AVDs answer it too (state 0 = NORMAL), which once sent this
# scenario down the emu fold/unfold path where those are silent no-ops and
# the "unfolded" legs stay portrait (caught 2026-11-23: all four phone-AVD
# screenshots were 1080x2340).
NDISPLAYS=$(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null | grep -c 'Display ' || true)
note "physical displays: $NDISPLAYS"

# --- unfolded pass -------------------------------------------------------------
if [ "${NDISPLAYS:-0}" -gt 1 ]; then
    # Real fold AVD: unfold (activity recreates — re-navigate), and cycle
    # fold → unfold → fold so inset/stateful drift would show up.
    adb_e emu unfold >/dev/null 2>&1 || true
    sleep 4
    e2e_launch "$PKG/.MainActivity"
    e2e_wait_text "No subscriptions yet" 30
    open_settings
    assert_version_on_screen unfolded
    shot_and_check 02-settings-unfolded unfolded
    e2e_tap_text "Back"

    adb_e emu fold >/dev/null 2>&1 || true
    sleep 4
    e2e_launch "$PKG/.MainActivity"
    e2e_wait_text "No subscriptions yet" 30
    open_settings
    assert_version_on_screen refolded
    shot_and_check 03-settings-refolded refolded
    e2e_tap_text "Back"

    adb_e emu unfold >/dev/null 2>&1 || true
    sleep 4
    e2e_launch "$PKG/.MainActivity"
    e2e_wait_text "No subscriptions yet" 30
    open_settings
    assert_version_on_screen unfolded-again
    shot_and_check 04-settings-unfolded-again unfolded-again
else
    # Phone AVD, no posture support: near-square unfolded window via wm
    # override (activity recreates — re-navigate).
    adb_e shell wm size 2076x2152
    adb_e shell wm density 480
    sleep 3
    e2e_launch "$PKG/.MainActivity"
    e2e_wait_text "No subscriptions yet" 30
    open_settings
    assert_version_on_screen unfolded
    shot_and_check 02-settings-unfolded unfolded
    e2e_tap_text "Back"
fi

adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
note "settings version verified: $WANT"
