#!/usr/bin/env bash
# muse_voice screenshot attachment: tap Screenshot -> (first tap of the
# session) the system screen-capture consent -> grant -> the app hides
# for a beat, captures, and returns with the attachment bar at the
# bottom, buttons hidden, attach haptic logged, CaptureService up.
# Second tap needs NO dialog (the projection is held for the session).
# A denied consent shows the "Screenshot blocked" pill, attaches
# nothing, and the recording keeps running with the buttons available.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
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
    adb_e shell run-as "$PKG" sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml' >/dev/null
}
seed_asked
adb_e shell run-as "$PKG" sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg' >/dev/null 2>&1 || true
adb_e logcat -c >/dev/null 2>&1 || true

launch_recording() {
    e2e_launch "$PKG/.MainActivity"
    for i in $(seq 1 20); do
        if e2e_text_on_screen "Recording" && e2e_text_on_screen "Attach screenshot"; then break; fi
        if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
        sleep 1
    done
    e2e_assert_text "Recording"
    e2e_assert_text "Attach screenshot"
}

grant_consent_if_up() { # no-op when no consent dialog is showing
    if e2e_text_on_screen "Start now"; then
        e2e_tap_text "Start now"
    elif e2e_text_on_screen "Start recording"; then
        e2e_tap_text "Start recording"
    fi
}

# --- first screenshot of the session: consent, capture, attach ----------
launch_recording
e2e_screenshot 01-recording-buttons
e2e_assert_status_bar_legible "$E2E_OUT/01-recording-buttons.png" "recording"

e2e_tap_text "Attach screenshot"
consent_seen=0
for i in $(seq 1 15); do
    if e2e_text_on_screen "Start now" || e2e_text_on_screen "Start recording"; then
        consent_seen=1
        e2e_screenshot 02-consent-dialog
        grant_consent_if_up
        break
    fi
    sleep 1
done
[ "$consent_seen" = 1 ] || {
    echo "e2e: FAIL — screen-capture consent dialog never appeared" >&2
    e2e_screenshot 99-no-consent
    exit 1
}
e2e_wait_text "Attached screenshot" 20
e2e_screenshot 03-screenshot-attached
e2e_assert_status_bar_legible "$E2E_OUT/03-screenshot-attached.png" "screenshot-attached"
# Buttons hidden while attached (one attachment per note).
if e2e_text_on_screen "Attach photo" || e2e_text_on_screen "Attach screenshot"; then
    echo "e2e: FAIL — buttons still visible with an attachment" >&2
    exit 1
fi
adb_e logcat -d 2>/dev/null | grep -q "attachTick" || {
    echo "e2e: FAIL — no attachTick haptic after the capture" >&2
    exit 1
}
adb_e logcat -d 2>/dev/null | grep -q "projectionAcquired" || {
    echo "e2e: FAIL — projection not acquired" >&2
    exit 1
}
adb_e shell "dumpsys activity services com.connor.musevoice/.CaptureService" \
    | grep -q "CaptureService" || {
    echo "e2e: FAIL — CaptureService not running" >&2
    exit 1
}
# The attachment file is on disk.
adb_e shell run-as "$PKG" ls files/pending | grep -q "\.jpg" || {
    echo "e2e: FAIL — no attachment file in files/pending" >&2
    exit 1
}

# --- delete, then a second capture with NO dialog ------------------------
e2e_tap_text "Delete attachment"
e2e_wait_text "Attach screenshot" 5
e2e_screenshot 04-deleted-buttons-back
if e2e_text_on_screen "Attached screenshot"; then
    echo "e2e: FAIL — X did not delete the attachment" >&2
    exit 1
fi

e2e_tap_text "Attach screenshot"
# No consent this time: the projection is already held. The bar must
# appear fast (hide + capture + return ≈ 2-3s); a consent dialog would
# mean the projection was dropped and the dialog re-fired.
fast=0
for i in $(seq 1 8); do
    if e2e_text_on_screen "Attached screenshot"; then fast=1; break; fi
    if e2e_text_on_screen "Start now" || e2e_text_on_screen "Start recording"; then
        echo "e2e: FAIL — consent dialog re-fired on the second capture" >&2
        e2e_screenshot 99-second-consent
        exit 1
    fi
    sleep 1
done
[ "$fast" = 1 ] || {
    echo "e2e: FAIL — second capture never attached" >&2
    e2e_screenshot 99-second-capture-timeout
    exit 1
}
echo "e2e: second capture attached with no dialog"
e2e_screenshot 05-second-attached

# --- denied consent: blocked pill, recording continues -------------------
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
launch_recording
e2e_tap_text "Attach screenshot"
for i in $(seq 1 10); do
    if e2e_text_on_screen "Start now" || e2e_text_on_screen "Start recording"; then break; fi
    sleep 1
done
# Deny: the consent dialog's negative button is "Cancel" (API 35) or
# "Don't allow" (older); tap whichever is there.
denied=0
for i in $(seq 1 5); do
    if e2e_text_on_screen "Cancel"; then e2e_tap_text "Cancel"; denied=1; break; fi
    if e2e_text_on_screen "Don&#39;t allow"; then e2e_tap_text "Don&#39;t allow"; denied=1; break; fi
    sleep 1
done
[ "$denied" = 1 ] || {
    echo "e2e: FAIL — could not find the consent deny button" >&2
    e2e_screenshot 99-no-deny-button
    exit 1
}
# The pill is transient (~2.6s) and uiautomator dumps can miss it: poll
# fast for the text OR the screenshot, and assert the durable effects
# either way (no attachment, buttons still present, clock still moving).
blocked_seen=0
for i in $(seq 1 20); do
    if e2e_text_on_screen "Screenshot blocked"; then blocked_seen=1; break; fi
    sleep 0.2
done
e2e_screenshot 06-after-deny
if [ "$blocked_seen" = 1 ]; then
    echo "e2e: Screenshot blocked pill observed"
else
    echo "e2e: note — pill text missed by the dump; screenshot kept for the layout pass" >&2
fi
if e2e_text_on_screen "Attached screenshot"; then
    echo "e2e: FAIL — a denied consent still attached a screenshot" >&2
    exit 1
fi
e2e_assert_text "Attach screenshot" # buttons stay available
sleep 1.2
# Clock still ticking: the recording survived the denial.
c1="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
sleep 1.2
c2="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
if [ -z "$c1" ] || [ -z "$c2" ] || [ "$c1" = "$c2" ]; then
    echo "e2e: FAIL — recording stopped after the denial ($c1 -> $c2)" >&2
    exit 1
fi

# --- teardown: back gesture discards, nothing queued ----------------------
adb_e shell input keyevent KEYCODE_BACK >/dev/null
sleep 1
adb_e logcat -d 2>/dev/null | grep -q "recordingDiscarded" || {
    echo "e2e: FAIL — final back did not discard" >&2
    exit 1
}
sleep 10
leftover="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -E '\.(ogg|jpg)$' || true)"
if [ -n "$leftover" ]; then
    echo "e2e: FAIL — pending dir not empty: $leftover" >&2
    exit 1
fi

echo "screenshot-attach OK: consent, capture, hold, delete, re-capture, deny path"
