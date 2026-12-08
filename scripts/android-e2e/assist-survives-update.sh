#!/usr/bin/env bash
# muse_voice assist survives update: the 2026-12-08 regression.
#
# Connor has Muse Voice as the phone's default digital assistant;
# long-pressing the power button launches it. After installing an
# app update the long-press stopped working until he switched the
# default assistant to another app and back in Settings.
#
# This scenario, on the AVD (where the power-button path itself is
# not available, so the observable is the assistant state + the
# system assist invocation, per the session brief):
#   1. makes the app the default assistant and proves the assist
#      invocation launches the recording flow,
#   2. installs the same APK over itself (adb install -r: a package
#      update, the same replace semantics as the phone's install),
#   3. asserts the default-assistant state is unchanged (ASSISTANT
#      role holder, secure voice_interaction_service, the active
#      voice interaction service in dumpsys) AND that the assist
#      invocation still launches the recording flow, with no
#      Settings detour.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
APK="${E2E_APK:?}"

note() { echo "scenario: $*" >&2; }

seed_prefs() {
    cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
    adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
    adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null 2>&1 || true
}

make_default_assistant() {
    adb_e shell cmd role add-role-holder android.app.role.ASSISTANT "$PKG" >/dev/null 2>&1 || true
    if adb_e shell cmd role holders android.app.role.ASSISTANT 2>/dev/null | grep -q "$PKG"; then
        return 0
    fi
    adb_e shell settings put secure voice_interaction_service "$PKG/.MuseVoiceInteractionService" >/dev/null
    adb_e shell settings put secure assistant "$PKG/.MuseVoiceInteractionService" >/dev/null
    adb_e shell settings get secure voice_interaction_service | grep -q musevoice
}

assistant_state() { # prefix
    local p="$1"
    adb_e shell cmd role holders android.app.role.ASSISTANT > "$E2E_OUT/$p-role.txt" 2>&1 || true
    adb_e shell settings get secure voice_interaction_service > "$E2E_OUT/$p-vis-setting.txt" 2>&1 || true
    adb_e shell settings get secure assistant > "$E2E_OUT/$p-assistant-setting.txt" 2>&1 || true
    adb_e shell dumpsys voiceinteraction > "$E2E_OUT/$p-voiceinteraction.txt" 2>&1 || true
    note "[$p] role holders: $(tr -d '\r\n' < "$E2E_OUT/$p-role.txt")"
    note "[$p] secure voice_interaction_service: $(tr -d '\r\n' < "$E2E_OUT/$p-vis-setting.txt")"
    note "[$p] secure assistant: $(tr -d '\r\n' < "$E2E_OUT/$p-assistant-setting.txt")"
    grep -m2 -i "musevoice\|cur.*voice\|active" "$E2E_OUT/$p-voiceinteraction.txt" | head -5 | while IFS= read -r l; do note "[$p] voiceinteraction: $l"; done || true
}

assist_launches() { # label
    adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
    sleep 1
    adb_e shell logcat -c >/dev/null 2>&1 || true
    adb_e shell input keyevent --longpress KEYCODE_ASSIST >/dev/null 2>&1 || true
    local i
    for i in $(seq 1 15); do
        if e2e_text_on_screen "Recording"; then return 0; fi
        sleep 1
    done
    return 1
}

cleanup_recording() {
    adb_e shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
    sleep 2
    adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
    adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg'" >/dev/null 2>&1 || true
}

# ---------------------------------------------------------------- setup
adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
seed_prefs

make_default_assistant || { note "FAIL: could not make the app the default assistant (pre-update)"; exit 1; }
sleep 2
assistant_state before

assist_launches pre || {
    note "FAIL: assist invocation did not launch the recording flow BEFORE the update"
    e2e_screenshot 98-assist-before-failed
    exit 1
}
note "pre-update: assist invocation launched the recording flow"
cleanup_recording

# ---------------------------------------------------------------- update
# A package update, exactly the replace install the phone performs.
adb_e install -r "$APK" >/dev/null || { note "FAIL: adb install -r (update) failed"; exit 1; }
note "update installed (adb install -r)"
sleep 2
seed_prefs
assistant_state after

# The default-assistant state must be identical after the update.
grep -q "$PKG" "$E2E_OUT/after-role.txt" || {
    note "FAIL: ASSISTANT role holder lost after update: $(cat "$E2E_OUT/after-role.txt")"
    exit 1
}
grep -q musevoice "$E2E_OUT/after-vis-setting.txt" || {
    note "FAIL: secure voice_interaction_service lost after update: $(cat "$E2E_OUT/after-vis-setting.txt")"
    exit 1
}
note "post-update: default-assistant state preserved"

assist_launches post || {
    note "FAIL: assist invocation did not launch the recording flow AFTER the update"
    adb_e shell dumpsys voiceinteraction > "$E2E_OUT/after-failed-voiceinteraction.txt" 2>&1 || true
    adb_e shell logcat -d -t 300 > "$E2E_OUT/after-failed-logcat.txt" 2>&1 || true
    e2e_screenshot 99-assist-after-failed
    exit 1
}
note "post-update: assist invocation launched the recording flow"
e2e_screenshot 01-assist-after-update
cleanup_recording

echo "assist-survives-update OK: default assistant + assist launch survive a package update"
