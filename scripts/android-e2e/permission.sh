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
# screen-capture consent — on API 35 it is "Start recording or casting
# ..." with an "A single app"/"Entire screen" dropdown and Cancel/Start
# buttons; pick Entire screen (the screenshot feature captures the page
# underneath), then Start. The loop never taps the app itself, so
# landing there proves recording started with no extra tap. Taps are
# fail-safe: a dialog that re-renders between dump and tap just gets
# retried on the next loop pass.
entered=0
consent_shot=0
consent_state=0 # 0=open the dropdown, 1=pick Entire screen, 2=confirm Start
for i in $(seq 1 40); do
    if e2e_text_on_screen "Recording" && ! e2e_text_on_screen "Allow" && \
       ! e2e_text_on_screen "Entire screen"; then
        entered=1; break
    fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    if e2e_text_on_screen "While using the app"; then
        e2e_tap_text "While using the app" || true
    elif e2e_text_on_screen "Don’t allow" && ! e2e_text_on_screen "Cancel"; then
        # Notifications dialog (Allow / Don’t allow — CURLY apostrophe in
        # the dump; no title text node to key on). Not the consent
        # dialog: that carries Cancel instead.
        e2e_tap_text "Allow" || true
    elif e2e_text_on_screen "Entire screen" || e2e_text_on_screen "A single app"; then
        # The consent dialog (API 35): "A single app"/"Entire screen"
        # dropdown, then Cancel/Start. The screenshot feature needs
        # Entire screen (it captures the page underneath). The collapsed
        # dropdown and the open list show overlapping text, so drive it
        # as a state machine and keep one screenshot for the record.
        if [ "$consent_shot" = 0 ]; then
            e2e_screenshot 01-consent-dialog
            consent_shot=1
        fi
        case $consent_state in
            0) e2e_tap_text_substring "A single app" || true; consent_state=1 ;;
            1) e2e_tap_text_substring "Entire screen" || true; consent_state=2 ;;
            2) e2e_tap_text "Start" || true ;; # exact: the title contains "Start recording..."
        esac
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
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg'" >/dev/null 2>&1 || true

echo "permission OK: first open -> dialogs -> consent -> recording, no extra tap"
