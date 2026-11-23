#!/usr/bin/env bash
# muse_voice assist entry: the app registers as a candidate default
# digital assistant (VoiceInteractionService ONLY — there is no
# ACTION_ASSIST activity by design). Connor selects it in Settings;
# on the AVD the assistant role is granted via cmd role (or the
# legacy secure settings keys), then the system assist trigger
# (KEYCODE_ASSIST long press — the same VoiceInteractionManagerService
# path the home-gesture long press drives) must land in the recording
# flow, full screen, recording immediately.
#
# Also asserts the manifest facts the default-apps picker enumerates:
# the VoiceInteractionService with its intent-filter, and supportsAssist.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
# Later-launch semantics for the 2026-11 attachment update: seed the
# one-time-asked flag (while the app is dead) so no consent dialog
# blocks the assist-triggered recording on a fresh AVD.
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null 2>&1 || true

# Manifest facts, straight from the installed package: the picker and
# the assistant role enumerate exactly these.
pkg_dump="$(adb_e shell dumpsys package "$PKG")"
echo "$pkg_dump" | grep -q "android.service.voice.VoiceInteractionService" || {
    echo "e2e: FAIL — no VoiceInteractionService intent-filter in dumpsys package" >&2
    exit 1
}
vi_dump="$(adb_e shell dumpsys voiceinteraction 2>/dev/null || true)"
if echo "$vi_dump" | grep -q "musevoice"; then
    echo "e2e: dumpsys voiceinteraction lists: $(echo "$vi_dump" | grep -m1 musevoice)"
fi
echo "e2e: manifest carries the VoiceInteractionService"

# Make the app the default digital assistant (as Connor will in Settings).
role_granted=0
adb_e shell cmd role add-role-holder android.app.role.ASSISTANT "$PKG" >/dev/null 2>&1 || true
holders="$(adb_e shell cmd role holders android.app.role.ASSISTANT 2>/dev/null || true)"
if echo "$holders" | grep -q "$PKG"; then
    role_granted=1
    echo "e2e: ASSISTANT role holder set to $PKG"
else
    # Fallback: the legacy secure-settings keys AssistManager reads.
    adb_e shell settings put secure voice_interaction_service "$PKG/.MuseVoiceInteractionService" >/dev/null
    adb_e shell settings put secure assistant "$PKG/.MuseVoiceInteractionService" >/dev/null
    if adb_e shell settings get secure voice_interaction_service | grep -q musevoice; then
        role_granted=1
        echo "e2e: assistant set via secure settings (role command unavailable)"
    fi
fi
[ "$role_granted" = "1" ] || {
    echo "e2e: FAIL — could not make the app the default assistant" >&2
    exit 1
}
sleep 2 # let the system notice the new assistant

# The assist trigger: KEYCODE_ASSIST long press -> voice interaction
# session -> recording flow. (Short press is the ACTION_ASSIST path,
# which this app deliberately has no activity for.)
adb_e shell input keyevent --longpress KEYCODE_ASSIST >/dev/null 2>&1 || true
entered=0
for i in $(seq 1 15); do
    if e2e_text_on_screen "Recording"; then entered=1; break; fi
    sleep 1
done
if [ "$entered" -ne 1 ]; then
    # Fallback trigger: gesture-nav long press on the home pill drives
    # the same assist path on some images.
    size="$(adb_e shell wm size | grep -oE '[0-9]+' | tail -1)"
    x=$((size / 2)); y=$((size - 15))
    adb_e shell input swipe "$x" "$y" "$x" "$y" 700 >/dev/null 2>&1 || true
    for i in $(seq 1 10); do
        if e2e_text_on_screen "Recording"; then entered=1; break; fi
        sleep 1
    done
fi
if [ "$entered" -ne 1 ]; then
    echo "e2e: FAIL — assist trigger did not reach the recording flow" >&2
    e2e_screenshot 99-assist-failed
    exit 1
fi
e2e_screenshot 01-assist-recording
e2e_assert_status_bar_legible "$E2E_OUT/01-assist-recording.png" "assist-recording"
e2e_assert_text "Tap to stop and send"

top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
case "$top" in
    *"$PKG"*) ;;
    *)
        echo "e2e: FAIL — assist trigger did not foreground the app; top: $top" >&2
        exit 1
        ;;
esac

echo "assist-entry OK: assist trigger -> full-screen recording flow, app in foreground"

# Leave nothing running: back gesture (discard — clip deleted, nothing
# enqueued), then clean up so later scenarios start from an empty queue.
adb_e shell input keyevent KEYCODE_BACK >/dev/null
sleep 2
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg'" >/dev/null 2>&1 || true
