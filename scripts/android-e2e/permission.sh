#!/usr/bin/env bash
# muse_voice first-open permission flow (the 2026-11 attachment update
# shape): fresh state (pm clear), the app launched from the launcher
# asks for EVERYTHING before recording starts — mic, camera, and
# notifications in one batch of system dialogs, then the system
# screen-capture consent — and recording starts automatically with no
# extra tap after the last answer. The Photo/Screenshot buttons must
# be there when the recording screen lands.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

# Fresh state: no permissions, no prefs (so this really is the first
# launch after the update).
adb_e shell pm clear "$PKG" >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

e2e_launch "$PKG/.MainActivity"

# The asks land as sequential system dialogs: mic ("While using the
# app"), camera (same button text), notifications ("Allow"), then the
# screen-capture consent ("Start now"). Answer whatever is up until
# the recording screen shows; the loop never taps the app itself, so
# landing there proves recording started with no extra tap.
entered=0
for i in $(seq 1 40); do
    if e2e_text_on_screen "Recording" && ! e2e_text_on_screen "Allow" && \
       ! e2e_text_on_screen "Start now"; then
        entered=1; break
    fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    if e2e_text_on_screen "While using the app"; then
        e2e_tap_text "While using the app"
    elif e2e_text_on_screen "Allow" && e2e_text_on_screen "notifications"; then
        e2e_tap_text "Allow"
    elif e2e_text_on_screen "Start now"; then
        e2e_tap_text "Start now"
    elif e2e_text_on_screen "Start recording"; then
        e2e_tap_text "Start recording"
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
# The attachment buttons: Photo UPPER, Screenshot LOWER, both present.
e2e_assert_text "Attach photo"
e2e_assert_text "Attach screenshot"
e2e_screenshot 02-recording-after-grant
e2e_assert_status_bar_legible "$E2E_OUT/02-recording-after-grant.png" "after-grant"

# And the permissions must now be held.
adb_e shell dumpsys package "$PKG" | grep -q "RECORD_AUDIO.*granted=true" || {
    echo "e2e: FAIL — RECORD_AUDIO not granted after the dialog" >&2
    exit 1
}
adb_e shell dumpsys package "$PKG" | grep -q "CAMERA.*granted=true" || {
    echo "e2e: FAIL — CAMERA not granted after the dialog" >&2
    exit 1
}
# The consent was turned into a live projection (this session's
# Screenshot taps need no dialog): the mediaProjection foreground
# service is up.
sleep 1
adb_e shell "dumpsys activity services com.connor.musevoice/.CaptureService" \
    | grep -q "CaptureService" || {
    echo "e2e: FAIL — CaptureService not running after up-front consent" >&2
    adb_e shell "dumpsys activity services com.connor.musevoice" | grep -m5 "ServiceRecord" >&2 || true
    exit 1
}
echo "e2e: first launch granted mic+camera+notifications+consent, projection live"

# Leave nothing running: back gesture discards this recording.
adb_e shell input keyevent KEYCODE_BACK >/dev/null
sleep 1
adb_e shell run-as "$PKG" sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg' >/dev/null 2>&1 || true

echo "permission OK: first open -> dialogs -> consent -> recording, no extra tap"
