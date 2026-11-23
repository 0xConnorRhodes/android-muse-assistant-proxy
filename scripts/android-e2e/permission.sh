#!/usr/bin/env bash
# muse_voice first-open permission flow (v7 shape): fresh state
# (pm clear), the app launched from the launcher asks for its runtime
# permissions before recording starts — mic, camera, and notifications
# in one batch of system dialogs — and recording starts automatically
# with no extra tap after the last answer. There is NO screen-capture
# ask at any point: v7 removed MediaProjection, so the "Start
# recording or casting" consent (dropdown + Start) must never appear,
# and no CaptureService may exist in the package. The Photo/Screenshot
# buttons must be there when the recording screen lands.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

# Fresh state: no permissions, no prefs (so this really is the first
# launch after the update).
adb_e shell pm clear "$PKG" >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

e2e_launch "$PKG/.MainActivity"

# The asks land as sequential system dialogs: mic ("While using the
# app"), camera (same button text), notifications ("Allow"). The loop
# never taps the app itself, so landing on the recording screen proves
# recording started with no extra tap. Any MediaProjection consent
# text is an immediate failure: that flow is deleted.
entered=0
for i in $(seq 1 40); do
    if e2e_text_on_screen "Recording" && ! e2e_text_on_screen "Allow" && \
       ! e2e_text_on_screen "While using the app"; then
        entered=1; break
    fi
    if e2e_text_on_screen "A single app" || e2e_text_on_screen "Entire screen" || \
       e2e_text_on_screen "Start recording or casting"; then
        echo "e2e: FAIL — MediaProjection consent appeared on first launch (v7 regression)" >&2
        e2e_screenshot 99-consent-regression
        exit 1
    fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    if e2e_text_on_screen "While using the app"; then
        e2e_tap_text "While using the app" || true
    elif e2e_text_on_screen "Don’t allow"; then
        # Notifications dialog (Allow / Don’t allow — CURLY apostrophe
        # in the dump; no title text node to key on).
        e2e_tap_text "Allow" || true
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
# MediaProjection is gone from the package: no CaptureService, and the
# media-projection foreground-service permission is not declared. The
# accessibility fallback service IS declared (inert until enabled).
pkg_dump="$(adb_e shell dumpsys package "$PKG")"
if echo "$pkg_dump" | grep -q "CaptureService"; then
    echo "e2e: FAIL — CaptureService still in the package (MediaProjection not removed)" >&2
    exit 1
fi
if echo "$pkg_dump" | grep -q "FOREGROUND_SERVICE_MEDIA_PROJECTION"; then
    echo "e2e: FAIL — FOREGROUND_SERVICE_MEDIA_PROJECTION still declared" >&2
    exit 1
fi
echo "$pkg_dump" | grep -q "MuseScreenshotAccessibilityService" || {
    echo "e2e: FAIL — accessibility screenshot service not in the package" >&2
    exit 1
}
echo "e2e: first launch granted mic+camera+notifications, no screen-capture ask"

# Leave nothing running: back gesture discards this recording.
adb_e shell input keyevent KEYCODE_BACK >/dev/null
sleep 1
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg'" >/dev/null 2>&1 || true

echo "permission OK: first open -> permission dialogs only -> recording, no extra tap"
