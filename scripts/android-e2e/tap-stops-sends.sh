#!/usr/bin/env bash
# muse_voice tap-stops-sends (the fire-and-forget flow): record, tap
# anywhere, and the app must leave the foreground at once — the app
# Connor came from is back, no status screen — while the upload queue
# finishes the send with the activity gone.
#
# Observation method: topResumedActivity (dumpsys) owns "is the app in
# front", polled fast right after the tap; uiautomator dumps are too
# slow to catch a sub-second exit. Background completion is proven
# deterministically against the REAL /wear/voice endpoint: the worker
# deletes the pending clip only after the server accepts the upload
# (2xx), and the AVD mic records silence whose transcript is empty —
# the endpoint answers 200 with status=empty and nothing reaches the
# Muse chat (same pattern as the wear_voice e2e).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

PKG="${E2E_PKG:?}"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
# Later-launch semantics for the 2026-11 attachment update: the
# one-time first-launch ask (camera + screen-capture consent) already
# happened — seed the flag while the app is dead so no consent dialog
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
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.m4a files/pending/*.jpg'" >/dev/null 2>&1 || true
# This run's upload is an e2e test: the marker makes /wear/voice route
# it to the syslog chat, never Connor's main chat. Off in the EXIT trap.
e2e_test_sends_on "$PKG"
trap 'e2e_test_sends_off "$PKG"' EXIT

e2e_launch "$PKG/.MainActivity"
for i in $(seq 1 20); do
    if e2e_text_on_screen "Recording"; then break; fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    sleep 1
done
e2e_assert_text "Recording"
e2e_assert_text "Tap to stop and send"
e2e_screenshot 01-recording
e2e_assert_status_bar_legible "$E2E_OUT/01-recording.png" "recording"

# The level meter and elapsed clock must both be live (the meter redraws
# from mic amplitude every 100 ms; the clock ticks every 200 ms). Sample
# the elapsed text twice, a second apart, and require it moved.
t1="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
sleep 1.2
t2="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
if [ -z "$t1" ] || [ -z "$t2" ] || [ "$t1" = "$t2" ]; then
    echo "e2e: FAIL — elapsed clock not ticking (t1=$t1 t2=$t2)" >&2
    exit 1
fi
echo "e2e: elapsed clock ticking ($t1 -> $t2)"

# Record briefly, then tap to stop and send. The whole screen is the
# tap target while recording.
sleep 3
e2e_tap_text "Recording"

# The app must leave the foreground on its own, fast.
app_gone_at=""
for i in $(seq 1 25); do
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in
        *"$PKG"*) sleep 0.2 ;;
        *)
            app_gone_at="$i"
            echo "e2e: app left foreground after ~$((i * 2))00ms; top is now: $top"
            break
            ;;
    esac
done
if [ -z "$app_gone_at" ]; then
    echo "e2e: FAIL — app still in foreground after the stop tap; no auto-exit" >&2
    e2e_screenshot 02-still-foreground
    exit 1
fi
# Let the dying activity's window tear down and the launcher paint, so
# this shot shows where the user actually landed (a screencap taken
# immediately races the teardown and catches the old window).
sleep 2
e2e_screenshot 02-after-stop

# With the activity gone, the queue must still deliver to the real
# endpoint. The worker deletes the clip only on server success, so an
# empty pending dir proves the enqueued work ran to the server.
cleared=0
for i in $(seq 1 90); do
    remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'ogg' || true)"
    if [ "$remaining" = "0" ]; then
        cleared=1
        break
    fi
    sleep 1
done
if [ "$cleared" -ne 1 ]; then
    echo "e2e: FAIL — pending clip still on the phone 90s after exit (ogg count=$remaining)" >&2
    exit 1
fi

echo "tap-stops-sends OK: tap -> app exited in ~$((app_gone_at * 2))00ms -> clip uploaded to /wear/voice in background"
