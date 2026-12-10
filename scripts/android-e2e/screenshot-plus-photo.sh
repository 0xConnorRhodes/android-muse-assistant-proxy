#!/usr/bin/env bash
# muse_voice screenshot AND photo on the same note (2026-12): attach a
# screenshot (accessibility fallback — no start screenshot on a direct
# launch) and the Photo button must STAY; attach a photo as well and
# both thumbnails sit in the bottom bar, both kind files are on disk
# (<clipId>.shot.jpg + <clipId>.photo.jpg) and the attach-order sidecar
# lists them in attach order; the Screenshot button is then gone
# (the Photo button stays: more photos can always be added). Each kind's
# own X is exercised in the combined state: deleting the screenshot
# leaves the photo attached and brings the Screenshot button
# back; after re-attaching the screenshot (sidecar PHOTO,SCREENSHOT),
# deleting the photo via its own X leaves the screenshot attached —
# thumbnail, file, and sidecar all agree — and the Photo
# button stays offered throughout. The photo is re-attached and the scenario finishes with
# a real stop-and-send: the pending dir clears only on server accept
# against the real /wear/voice endpoint, and both images land on the
# receiving side under the clip id.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
A11Y_SVC="$PKG/.MuseScreenshotAccessibilityService"
IMG_DIR="/tmp/assistant-voice"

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
# This run's upload is an e2e test: the marker makes /wear/voice route
# it to the syslog chat, never Connor's main chat. Off in the EXIT trap.
e2e_test_sends_on "$PKG"
trap 'e2e_test_sends_off "$PKG"' EXIT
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

clip_id_now() {
    pending_ls | grep '\.ogg$' | head -1 | sed 's/\.ogg$//'
}

# Exact-desc button counts: SHOT PHOTO CONTEXT. (Exact matches — the
# reel label contains "Attach photo" only as a substring.)
expect_buttons() {
    if [ "$(e2e_desc_count "Attach screenshot")" != "$1" ] || [ "$(e2e_desc_count "Attach photo")" != "$2" ]; then
        echo "e2e: FAIL — wrong buttons $3 (want screenshot=$1 photo=$2)" >&2
        exit 1
    fi
}

expect_sidecar() { # WANT CONTEXT
    if [ "$(sidecar)" != "$1" ]; then
        echo "e2e: FAIL — attach-order sidecar is '$(sidecar)' $2, want $1" >&2
        exit 1
    fi
}

attach_screenshot() {
    e2e_tap_text "Attach screenshot"
    local attached=0 i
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
}

attach_photo() {
    e2e_tap_text "Attach photo"
    sleep 3 # camera stream up
    if e2e_text_on_screen "Tap to stop and send"; then
        echo "e2e: FAIL — viewfinder did not open" >&2
        e2e_screenshot 99-viewfinder-not-open
        exit 1
    fi
    local W H
    read W H <<<"$(e2e_disp_size)"
    adb_e shell input tap $((W / 2)) $((H / 2)) # tap anywhere = capture
    e2e_wait_text "Attached photo" 15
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
attach_screenshot
# THE change: the Photo button is still offered; only the Screenshot
# button hid.
expect_buttons 0 1 "after screenshot attach"
e2e_screenshot 02-screenshot-attached-photo-offered
e2e_assert_status_bar_legible "$E2E_OUT/02-screenshot-attached-photo-offered.png" "screenshot-attached"

# --- attach the photo too ---------------------------------------------------
attach_photo
e2e_assert_text "Attached screenshot" # the screenshot survived the photo attach
# Both kinds attached: the Screenshot button is gone; the Photo
# button stays offered (more photos can always be added).
expect_buttons 0 1 "with both kinds attached"
# Both kind files on disk, sidecar in attach order (screenshot first).
names="$(pending_ls)"
echo "$names" | grep -q "\.shot\.jpg$" || { echo "e2e: FAIL — no .shot.jpg in pending: $names" >&2; exit 1; }
echo "$names" | grep -q "\.photo\.jpg$" || { echo "e2e: FAIL — no .photo.jpg in pending: $names" >&2; exit 1; }
expect_sidecar "SCREENSHOT,PHOTO" "with both attached"
e2e_screenshot 03-both-attached
e2e_assert_status_bar_legible "$E2E_OUT/03-both-attached.png" "both-attached"

# --- delete the screenshot via its X; the photo stays -----------------------
# Bars render in attach order, so the first "Delete attachment" X is
# the screenshot's.
e2e_tap_text "Delete attachment"
wait_absent "Attached screenshot"
e2e_assert_text "Attached photo"
# The Screenshot button comes back; the Photo button never left.
expect_buttons 1 1 "after deleting the screenshot"
names="$(pending_ls)"
if echo "$names" | grep -q "\.shot\.jpg$"; then
    echo "e2e: FAIL — shot file still on disk after its X: $names" >&2
    exit 1
fi
echo "$names" | grep -q "\.photo\.jpg$" || { echo "e2e: FAIL — photo file lost with the screenshot: $names" >&2; exit 1; }
expect_sidecar "PHOTO" "after deleting the screenshot"
e2e_screenshot 04-screenshot-deleted-photo-stays

# --- re-attach the screenshot ------------------------------------------------
attach_screenshot
e2e_assert_text "Attached photo" # the photo survived the screenshot re-attach
expect_buttons 0 1 "after screenshot re-attach"
names="$(pending_ls)"
echo "$names" | grep -q "\.shot\.jpg$" || { echo "e2e: FAIL — no .shot.jpg in pending after re-attach: $names" >&2; exit 1; }
echo "$names" | grep -q "\.photo\.jpg$" || { echo "e2e: FAIL — no .photo.jpg in pending after re-attach: $names" >&2; exit 1; }
# The re-attached screenshot appends: the photo now leads the order.
expect_sidecar "PHOTO,SCREENSHOT" "after screenshot re-attach"
e2e_screenshot 05-screenshot-reattached

# --- delete the PHOTO via its own X; the screenshot stays --------------------
# Bars render in attach order and the photo's bar now leads, so the
# first "Delete attachment" X is the photo's own.
e2e_tap_text "Delete attachment"
wait_absent "Attached photo"
e2e_assert_text "Attached screenshot"
# The screenshot stays attached (its button stays hidden) and the
# Photo button is offered, as it always is now.
expect_buttons 0 1 "after deleting the photo"
names="$(pending_ls)"
if echo "$names" | grep -q "\.photo\.jpg$"; then
    echo "e2e: FAIL — photo file still on disk after its X: $names" >&2
    exit 1
fi
echo "$names" | grep -q "\.shot\.jpg$" || { echo "e2e: FAIL — screenshot file lost with the photo: $names" >&2; exit 1; }
expect_sidecar "SCREENSHOT" "after deleting the photo"
e2e_screenshot 06-photo-deleted-screenshot-stays

# --- re-attach the photo so the send carries both kinds ----------------------
attach_photo
e2e_assert_text "Attached screenshot" # the screenshot survived the photo re-attach
expect_buttons 0 1 "after photo re-attach"
names="$(pending_ls)"
echo "$names" | grep -q "\.shot\.jpg$" || { echo "e2e: FAIL — no .shot.jpg in pending before send: $names" >&2; exit 1; }
echo "$names" | grep -q "\.photo\.jpg$" || { echo "e2e: FAIL — no .photo.jpg in pending before send: $names" >&2; exit 1; }
expect_sidecar "SCREENSHOT,PHOTO" "after photo re-attach"
e2e_screenshot 07-both-attached-again

# --- stop-and-send with both attachments -------------------------------------
# Proven against the REAL /wear/voice endpoint exactly as
# tap-stops-sends proves it: the worker deletes the clip and its
# attachments only after the server accepts the upload (2xx), so an
# empty pending dir for this clip proves delivery; the receiving-side
# listing then proves both images rode the upload.
cid="$(clip_id_now)"
[ -n "$cid" ] || { echo "e2e: FAIL — no pending clip id before send" >&2; exit 1; }
e2e_tap_text "Recording"
app_gone=0
for i in $(seq 1 25); do
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in
        *"$PKG"*) sleep 0.2 ;;
        *) app_gone=1; break ;;
    esac
done
[ "$app_gone" = 1 ] || { echo "e2e: FAIL — app still in foreground after the send tap" >&2; exit 1; }
cleared=0
for i in $(seq 1 90); do
    remaining="$(pending_ls | grep -c '\.ogg$' || true)"
    if [ "$remaining" = "0" ]; then cleared=1; break; fi
    sleep 1
done
if [ "$cleared" != 1 ]; then
    echo "e2e: FAIL — pending clip still on the phone 90s after send (ogg count=$remaining)" >&2
    exit 1
fi
leftover="$(pending_ls | grep -F "$cid" || true)"
if [ -n "$leftover" ]; then
    echo "e2e: FAIL — clip files left in pending after the accepted send: $leftover" >&2
    exit 1
fi
sleep 3
got="$(ssh -o BatchMode=yes -o ConnectTimeout=10 m "ls $IMG_DIR" 2>/dev/null | grep "^$cid" || true)"
echo "e2e: receiving side for clip $cid: $got"
arrived="$(printf '%s\n' "$got" | grep -c '\.jpg$' || true)"
if [ "$arrived" != "2" ]; then
    echo "e2e: FAIL — expected both attachments (2 images) on the receiving side for clip $cid, got $arrived" >&2
    exit 1
fi
e2e_screenshot 08-after-send

disable_a11y
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

echo "screenshot-plus-photo OK: both kinds attach, per-kind X in the combined state, send delivers both attachments"
