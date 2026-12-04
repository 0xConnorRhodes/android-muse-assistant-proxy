#!/usr/bin/env bash
# muse_voice fold/insets regression: the full-screen recording flow
# must be laid out correctly — content below the status bar, no clipped
# or overlapping elements, legible status-bar icons (white icons over
# the recording red) — in BOTH postures, and stable across repeated
# fold/unfold cycles. Launches here are force-stopped between passes;
# a recording surviving a fold mid-recording is rotation-recording's
# job, not this scenario's.
#
# MUST run on a fold AVD (a plain AVD has no posture sensor):
#   scripts/bin/android-e2e muse_voice fold-posture --device-class fold
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.CAMERA >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
# Later-launch semantics for the 2026-11 attachment update: seed the
# one-time-asked flag (while the app is dead) so no consent dialog
# blocks the recording screen on a fresh AVD.
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null 2>&1 || true
# v7 screenshot fallback: these launches are direct activity
# launches, so no session-start screenshot exists and Screenshot taps
# exercise the accessibility fallback in both postures. The service
# is (re)enabled inside screenshot_and_check, AFTER the last
# force-stop: launch_and_check force-stops the app before every
# launch, and a force-stopped package's accessibility service does
# not rebind on its own (platform behavior) — enabling earlier in
# the scenario would leave the service dead at tap time.

posture() { # 0 = folded (CLOSED), 2 = unfolded (OPENED)
    adb_e shell cmd device_state print-state 2>/dev/null | head -1 | tr -dc '0-9'
}

set_posture() { # fold|unfold — no-op when already there
    local want="$1" cur
    cur="$(posture)"
    if [ "$want" = fold ] && [ "$cur" != "0" ]; then adb_e emu fold >/dev/null; fi
    if [ "$want" = unfold ] && [ "$cur" != "2" ]; then adb_e emu unfold >/dev/null; fi
    local waited=0 target=0
    [ "$want" = unfold ] && target=2
    while [ "$(posture)" != "$target" ]; do
        if [ "$waited" -ge 25 ]; then
            echo "e2e: posture never became $want (still $(posture))" >&2
            return 1
        fi
        sleep 1; waited=$((waited + 1))
    done
    sleep 2 # let the activity recreate and insets settle
}

capture() { # NAME — per-display screencap: while folded, plain screencap
    # grabs the stale inner-display buffer, so pick the ACTIVE display
    # (dumpsys lists inner first, cover second).
    local ids idx=0
    ids=$(adb_e shell dumpsys SurfaceFlinger --display-id | grep -oE '[0-9]{10,}')
    if [ "$(posture)" = "0" ]; then idx=1; fi
    local id
    id=$(printf '%s\n' "$ids" | sed -n "$((idx + 1))p")
    if [ -z "$id" ]; then id=$(printf '%s\n' "$ids" | head -1); fi
    adb_e shell screencap -d "$id" -p /data/local/tmp/e2e_fold_cap.png >/dev/null
    adb_e pull /data/local/tmp/e2e_fold_cap.png "$E2E_OUT/$1.png" >/dev/null
}

launch_and_check() { # TAG — (re)launch to the recording screen, then
    # assert layout + legibility in the current posture.
    local tag="$1"
    adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
    e2e_launch "$PKG/.MainActivity"
    for i in $(seq 1 20); do
        if e2e_text_on_screen "Recording"; then break; fi
        if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
        sleep 1
    done
    e2e_assert_text "Recording"
    e2e_assert_text "Tap to stop and send"
    # The attachment buttons render the same stack (Photo upper,
    # Screenshot lower) in every posture.
    e2e_assert_text "Attach photo"
    e2e_assert_text "Attach screenshot"
    # Headline sits below the status bar in this posture.
    e2e_assert_below_status_bar "Recording"
    capture "$tag-recording"
    e2e_assert_status_bar_legible "$E2E_OUT/$tag-recording.png" "$tag"
    echo "e2e: $tag posture OK ($(adb_e shell wm size | tail -1))"
}

# Attach a photo and check the bar + still-legible bars in this posture.
attach_and_check() { # TAG
    local tag="$1"
    e2e_tap_text "Attach photo"
    sleep 6 # camera stream up (the fold's bigger surface warms up slower)
    read W H <<<"$(e2e_disp_size)"
    adb_e shell input tap $((W / 2)) $((H / 2)) # tap anywhere = capture
    e2e_wait_text "Attached photo" 15
    # The Photo button STAYS offered while a photo is attached (any
    # number of photos can ride one note); the Screenshot button stays
    # too (one screenshot can ride alongside). Exact desc matches, not
    # text_on_screen: the reel button's label contains "Attach photo"
    # as a substring.
    if [ "$(e2e_desc_count "Attach photo")" != 1 ] || [ "$(e2e_desc_count "Attach screenshot")" != 1 ]; then
        echo "e2e: FAIL — wrong buttons visible with a photo attached ($tag)" >&2
        exit 1
    fi
    capture "$tag-attached"
    e2e_assert_status_bar_legible "$E2E_OUT/$tag-attached.png" "$tag-attached"
    e2e_tap_text "Delete attachment"
    e2e_wait_text "Attach photo" 5
    echo "e2e: $tag attachment bar OK"
}

# Attach a screenshot (accessibility fallback — no start screenshot on
# a direct launch) and check the bar + legible bars in this posture.
screenshot_and_check() { # TAG
    local tag="$1"
    # Toggle the accessibility service on (off first, so the settings
    # change registers even if it was already listed): this is the
    # one-time ADB enablement, done after launch_and_check's
    # force-stop so the service is actually bound at tap time.
    adb_e shell settings put secure enabled_accessibility_services "" >/dev/null 2>&1 || true
    sleep 1
    adb_e shell settings put secure enabled_accessibility_services "$PKG/.MuseScreenshotAccessibilityService" >/dev/null
    adb_e shell settings put secure accessibility_enabled 1 >/dev/null
    sleep 3
    e2e_tap_text "Attach screenshot"
    # A successful attach auto-opens the annotation editor (v21), so
    # the wait is for the editor, not the bar: Back then closes only
    # the editor and the bar shows with the screenshot attached. (This
    # leg timed out on the bar text with the editor open — the same
    # wait screenshot-attach leg 2 already uses.)
    local attached=0
    for i in $(seq 1 50); do
        if e2e_text_on_screen "Annotate attachment"; then attached=1; break; fi
        if e2e_text_on_screen "Screenshot blocked"; then
            adb_e logcat -d > "$E2E_OUT/logcat-fold-$tag.txt" 2>/dev/null || true
            echo "e2e: FAIL — screenshot tap came back blocked ($tag); app log tail:" >&2
            grep -E "MuseVoice" "$E2E_OUT/logcat-fold-$tag.txt" | tail -20 >&2 || true
            e2e_screenshot "99-fold-screenshot-blocked-$tag"
            exit 1
        fi
        sleep 0.5
    done
    if [ "$attached" != 1 ]; then
        # Evidence before failing: which branch did the tap take?
        adb_e logcat -d > "$E2E_OUT/logcat-fold-$tag.txt" 2>/dev/null || true
        echo "e2e: FAIL — screenshot tap never attached ($tag); app log tail:" >&2
        grep -E "MuseVoice" "$E2E_OUT/logcat-fold-$tag.txt" | tail -20 >&2 || true
        e2e_screenshot "99-fold-screenshot-timeout-$tag"
        exit 1
    fi
    # Back closes only the auto-opened editor; the screenshot stays.
    adb_e shell input keyevent KEYCODE_BACK >/dev/null
    e2e_wait_text "Attached screenshot" 10
    # The Screenshot button hides while a screenshot is attached;
    # the Photo button stays (one of each kind). Exact desc matches:
    # the reel button's label contains "Attach photo" as a substring.
    if [ "$(e2e_desc_count "Attach screenshot")" != 0 ] || [ "$(e2e_desc_count "Attach photo")" != 1 ]; then
        echo "e2e: FAIL — wrong buttons visible with a screenshot attached ($tag)" >&2
        exit 1
    fi
    capture "$tag-screenshot-attached"
    e2e_assert_status_bar_legible "$E2E_OUT/$tag-screenshot-attached.png" "$tag-screenshot-attached"
    e2e_tap_text "Delete attachment"
    e2e_wait_text "Attach screenshot" 5
    echo "e2e: $tag screenshot bar OK"
}

# Reset any stale posture override from a failed earlier run, then start
# unfolded (the near-square inner display — the layout that breaks first).
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
set_posture unfold
launch_and_check 01-unfolded
attach_and_check 01-unfolded
screenshot_and_check 01-unfolded

# Cycle fold -> unfold -> fold -> unfold -> fold, relaunching (each fold
# transition recreates the activity); inset bugs are stateful and can
# appear on the third cycle.
set_posture fold
launch_and_check 02-folded
attach_and_check 02-folded
screenshot_and_check 02-folded
set_posture unfold
launch_and_check 03-unfolded-again
set_posture fold
launch_and_check 04-folded-again

adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
adb_e shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
sleep 1
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg'" >/dev/null 2>&1 || true

echo "fold-posture OK: 4 posture passes, buttons + photo/screenshot bars in both, all legible"
