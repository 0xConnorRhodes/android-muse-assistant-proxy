#!/usr/bin/env bash
# muse_voice screenshot AND photo on the same note (2026-12): attach a
# screenshot (accessibility fallback — no start screenshot on a direct
# launch) and the Photo button must STAY; attach a photo as well and
# both thumbnails sit in the bottom bar, both kind files are on disk
# (<clipId>.shot.jpg + <clipId>.photo.jpg) and the attach-order sidecar
# lists them in attach order; both buttons are then gone; deleting the
# screenshot's X leaves the photo attached and brings only the
# Screenshot button back; Back discards everything, sidecar included.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
A11Y_SVC="$PKG/.MuseScreenshotAccessibilityService"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.CAMERA >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

seed_asked() {
    cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
    adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
    adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null
}
seed_asked
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*'" >/dev/null 2>&1 || true
adb_e logcat -c >/dev/null 2>&1 || true

enable_a11y() {
    adb_e shell settings put secure enabled_accessibility_services "$A11Y_SVC" >/dev/null
    adb_e shell settings put secure accessibility_enabled 1 >/dev/null
    for i in $(seq 1 15); do
        if adb_e logcat -d 2>/dev/null | grep -q "a11yScreenshotServiceConnected"; then return 0; fi
        sleep 1
    done
    echo "e2e: FAIL — accessibility service never connected" >&2
    exit 1
}

disable_a11y() {
    adb_e shell settings put secure enabled_accessibility_services "" >/dev/null 2>&1 || true
    adb_e shell settings put secure accessibility_enabled 0 >/dev/null 2>&1 || true
    sleep 2
}

wait_absent() { # TEXT — poll until a text/desc leaves the screen
    local i
    for i in $(seq 1 20); do
        if ! e2e_text_on_screen "$1"; then return 0; fi
        sleep 0.5
    done
    echo "e2e: FAIL — still on screen after wait: $1" >&2
    exit 1
}

pending_ls() {
    adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | tr -d '\r'
}

sidecar() {
    adb_e shell "run-as $PKG sh -c 'cat files/pending/*.attach_order'" 2>/dev/null | tr -d '\r\n '
}

# A recognizable page underneath for the fallback capture.
enable_a11y
adb_e shell am start -a android.settings.SETTINGS >/dev/null 2>&1 || true
sleep 2

e2e_launch "$PKG/.MainActivity"
for i in $(seq 1 20); do
    if e2e_text_on_screen "Recording" && e2e_text_on_screen "Attach screenshot"; then break; fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    sleep 1
done
e2e_assert_text "Recording"
e2e_assert_text "Attach photo"
e2e_assert_text "Attach screenshot"
e2e_screenshot 01-recording

# --- attach the screenshot (fallback path) --------------------------------
e2e_tap_text "Attach screenshot"
attached=0
for i in $(seq 1 30); do
    if e2e_text_on_screen "Annotate attachment"; then attached=1; break; fi
    sleep 0.5
done
if [ "$attached" != 1 ]; then
    echo "e2e: FAIL — screenshot tap never attached" >&2
    e2e_screenshot 99-screenshot-timeout
    exit 1
fi
# The attach auto-opens the annotation editor; Back closes only it.
adb_e shell input keyevent KEYCODE_BACK >/dev/null
e2e_wait_text "Attached screenshot" 10
# THE change: the Photo button is still offered; only the Screenshot
# button hid. Exact desc matches (the reel label contains "Attach
# photo" as a substring).
if [ "$(e2e_desc_count "Attach screenshot")" != 0 ] || [ "$(e2e_desc_count "Attach photo")" != 1 ]; then
    echo "e2e: FAIL — wrong buttons after screenshot attach" >&2
    exit 1
fi
e2e_screenshot 02-screenshot-attached-photo-offered
e2e_assert_status_bar_legible "$E2E_OUT/02-screenshot-attached-photo-offered.png" "screenshot-attached"

# --- attach the photo too ---------------------------------------------------
e2e_tap_text "Attach photo"
sleep 3 # camera stream up
if e2e_text_on_screen "Tap to stop and send"; then
    echo "e2e: FAIL — viewfinder did not open over the attached screenshot" >&2
    e2e_screenshot 99-viewfinder-not-open
    exit 1
fi
read W H <<<"$(e2e_disp_size)"
adb_e shell input tap $((W / 2)) $((H / 2)) # tap anywhere = capture
e2e_wait_text "Attached photo" 15
e2e_assert_text "Attached screenshot" # the screenshot survived the photo attach
# Both kinds attached: neither button is offered anymore.
if [ "$(e2e_desc_count "Attach photo")" != 0 ] || [ "$(e2e_desc_count "Attach screenshot")" != 0 ]; then
    echo "e2e: FAIL — buttons still offered with both kinds attached" >&2
    exit 1
fi
# Both kind files on disk, sidecar in attach order (screenshot first).
names="$(pending_ls)"
echo "$names" | grep -q "\.shot\.jpg$" || { echo "e2e: FAIL — no .shot.jpg in pending: $names" >&2; exit 1; }
echo "$names" | grep -q "\.photo\.jpg$" || { echo "e2e: FAIL — no .photo.jpg in pending: $names" >&2; exit 1; }
if [ "$(sidecar)" != "SCREENSHOT,PHOTO" ]; then
    echo "e2e: FAIL — attach-order sidecar is '$(sidecar)', want SCREENSHOT,PHOTO" >&2
    exit 1
fi
e2e_screenshot 03-both-attached
e2e_assert_status_bar_legible "$E2E_OUT/03-both-attached.png" "both-attached"

# --- delete the screenshot; the photo stays ---------------------------------
# Bars render in attach order, so the first "Delete attachment" X is
# the screenshot's.
e2e_tap_text "Delete attachment"
wait_absent "Attached screenshot"
e2e_assert_text "Attached photo"
# Only the Screenshot button comes back.
if [ "$(e2e_desc_count "Attach screenshot")" != 1 ] || [ "$(e2e_desc_count "Attach photo")" != 0 ]; then
    echo "e2e: FAIL — wrong buttons after deleting the screenshot" >&2
    exit 1
fi
names="$(pending_ls)"
if echo "$names" | grep -q "\.shot\.jpg$"; then
    echo "e2e: FAIL — shot file still on disk after its X: $names" >&2
    exit 1
fi
echo "$names" | grep -q "\.photo\.jpg$" || { echo "e2e: FAIL — photo file lost with the screenshot: $names" >&2; exit 1; }
if [ "$(sidecar)" != "PHOTO" ]; then
    echo "e2e: FAIL — attach-order sidecar is '$(sidecar)' after delete, want PHOTO" >&2
    exit 1
fi
e2e_screenshot 04-screenshot-deleted-photo-stays

# --- Back discards clip AND both attachments --------------------------------
adb_e shell input keyevent KEYCODE_BACK >/dev/null
app_gone=0
for i in $(seq 1 25); do
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in
        *"$PKG"*) sleep 0.2 ;;
        *) app_gone=1; break ;;
    esac
done
[ "$app_gone" = 1 ] || { echo "e2e: FAIL — app still in foreground after back" >&2; exit 1; }
adb_e logcat -d 2>/dev/null | grep -q "recordingDiscarded" || {
    echo "e2e: FAIL — no recordingDiscarded log on back" >&2
    exit 1
}
sleep 10
leftover="$(pending_ls | grep -E '\.(ogg|jpg)$|attach_order' || true)"
if [ -n "$leftover" ]; then
    echo "e2e: FAIL — pending dir not empty after discard: $leftover" >&2
    exit 1
fi
disable_a11y
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

echo "screenshot-plus-photo OK: both kinds attach, both thumbnails, per-kind X, attach order on disk"
