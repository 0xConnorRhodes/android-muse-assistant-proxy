#!/usr/bin/env bash
# muse_voice first-open permission flow: the launcher entry exists so
# Connor can grant RECORD_AUDIO (bundled with POST_NOTIFICATIONS in one
# dialog). Fresh state: permissions revoked, app launched from the
# launcher, the system permission dialog appears, granting lands in the
# recording flow immediately.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

# Fresh permission state: revoke both (clearly not granted on a pristine AVD,
# but idempotent for re-runs).
adb_e shell pm revoke "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm revoke "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

e2e_launch "$PKG/.MainActivity"

# The requests land as sequential system dialogs: first the mic one
# ("While using the app" / "Only this time" / "Don't allow"), then the
# notifications one ("Allow" / "Don't allow"). Answer whatever is up
# until the recording screen shows.
entered=0
for i in $(seq 1 30); do
    if e2e_text_on_screen "Recording" && ! e2e_text_on_screen "Allow"; then
        entered=1; break
    fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    if e2e_text_on_screen "While using the app"; then
        e2e_tap_text "While using the app"
    elif e2e_text_on_screen "Allow" && e2e_text_on_screen "notifications"; then
        e2e_tap_text "Allow"
    fi
    sleep 1
done
if [ "$entered" -ne 1 ]; then
    echo "e2e: FAIL — recording flow never appeared after granting" >&2
    e2e_screenshot 99-after-grant
    exit 1
fi
sleep 1
e2e_assert_text "Recording"
e2e_assert_text "Tap to stop and send"
e2e_screenshot 02-recording-after-grant
e2e_assert_status_bar_legible "$E2E_OUT/02-recording-after-grant.png" "after-grant"

# And the permissions must now be held.
adb_e shell dumpsys package "$PKG" | grep -q "RECORD_AUDIO.*granted=true" || {
    echo "e2e: FAIL — RECORD_AUDIO not granted after the dialog" >&2
    exit 1
}

# Leave nothing running: back gesture discards this recording.
adb_e shell input keyevent KEYCODE_BACK >/dev/null
sleep 1
adb_e shell run-as "$PKG" sh -c 'rm -f files/pending/*.ogg' >/dev/null 2>&1 || true

echo "permission OK: first open -> dialog -> grant -> recording"
