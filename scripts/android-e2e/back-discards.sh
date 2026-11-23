#!/usr/bin/env bash
# muse_voice back-gesture discard: recording, back gesture, the app
# closes, and NOTHING is enqueued — the clip file is deleted at once
# and the pending dir stays empty (no delayed upload), proven over a
# 15s watch window. The tap-to-send path is covered by
# tap-stops-sends.sh; this is its counterpart.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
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
# A previous scenario's orphaned clip (a recorder force-stopped mid-run
# leaves its file behind) must not poison the pending-dir assertions:
# start from an empty queue.
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg'" >/dev/null 2>&1 || true
adb_e logcat -c >/dev/null 2>&1 || true

e2e_launch "$PKG/.MainActivity"
for i in $(seq 1 20); do
    if e2e_text_on_screen "Recording"; then break; fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    sleep 1
done
e2e_assert_text "Recording"
e2e_screenshot 01-recording
e2e_assert_status_bar_legible "$E2E_OUT/01-recording.png" "recording"

sleep 3
adb_e shell input keyevent KEYCODE_BACK >/dev/null

# The app must close at once.
app_gone_at=""
for i in $(seq 1 25); do
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in
        *"$PKG"*) sleep 0.2 ;;
        *) app_gone_at="$i"; break ;;
    esac
done
if [ -z "$app_gone_at" ]; then
    echo "e2e: FAIL — app still in foreground after the back gesture" >&2
    e2e_screenshot 02-still-foreground
    exit 1
fi
echo "e2e: app closed ~$((app_gone_at * 2))00ms after the back gesture"
# Same teardown race as tap-stops-sends: let the launcher paint first.
sleep 2
e2e_screenshot 02-after-back

# Discard bookkeeping: the discard path deletes the clip file and
# enqueues nothing. The discard log line plus an empty pending dir
# over 15s (a short upload would clear faster, but the point is nothing
# ever lands there to begin with) prove no send was queued.
if adb_e logcat -d 2>/dev/null | grep -q "recordingDiscarded"; then
    echo "e2e: recordingDiscarded logged"
else
    echo "e2e: FAIL — no recordingDiscarded log after the back gesture" >&2
    adb_e logcat -d 2>/dev/null | grep -i "MuseVoice" | tail -5 >&2
    exit 1
fi
still_empty=1
for i in $(seq 1 15); do
    count="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'ogg' || true)"
    if [ "$count" != "0" ]; then
        still_empty=0
        break
    fi
    sleep 1
done
if [ "$still_empty" -ne 1 ]; then
    echo "e2e: FAIL — a clip was enqueued by the back gesture (ogg count=$count)" >&2
    exit 1
fi

echo "back-discards OK: back -> app closed, clip deleted, nothing enqueued"
