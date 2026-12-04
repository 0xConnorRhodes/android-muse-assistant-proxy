#!/usr/bin/env bash
# muse_voice photo attachment: the full Photo-button flow. Tap Photo
# opens the rear-camera viewfinder (recording still running — the
# elapsed clock keeps ticking and no hint text is on the viewfinder);
# tapping ANYWHERE takes the picture and returns to the recording
# screen with the attachment bar at the bottom; the Photo button
# STAYS while a photo is attached (another photo can always be
# taken — see multi-photo) and the Screenshot button stays too (one
# screenshot can ride alongside the photos); the X deletes at once;
# Back in the viewfinder returns WITHOUT a
# photo and WITHOUT cancelling the recording; Back on the recording
# discards the clip AND the attachment (pending dir ends empty).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.CAMERA >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

# Later-launch semantics: the one-time first-launch ask already
# happened (seed the flag while the app is dead).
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
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg'" >/dev/null 2>&1 || true
adb_e logcat -c >/dev/null 2>&1 || true

launch_recording() {
    e2e_launch "$PKG/.MainActivity"
    for i in $(seq 1 20); do
        if e2e_text_on_screen "Recording" && e2e_text_on_screen "Attach photo"; then break; fi
        if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
        sleep 1
    done
    e2e_assert_text "Recording"
    e2e_assert_text "Attach photo"
    e2e_assert_text "Attach screenshot"
}

launch_recording
e2e_screenshot 01-recording-buttons
e2e_assert_status_bar_legible "$E2E_OUT/01-recording-buttons.png" "recording"

# --- open the viewfinder --------------------------------------------------
e2e_tap_text "Attach photo"
# The viewfinder is camera frames plus the top indicator only: the
# elapsed timer is the only text on screen (no "Recording" headline, no
# hints — per the approved design). Give the camera a beat to stream
# the emulated scene, then screenshot for the layout pass.
sleep 3
if ! e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | grep -q .; then
    echo "e2e: FAIL — no elapsed timer in the viewfinder" >&2
    e2e_screenshot 99-viewfinder-no-timer
    exit 1
fi
if e2e_text_on_screen "Tap to stop and send"; then
    echo "e2e: FAIL — viewfinder not open (recording screen still showing)" >&2
    e2e_screenshot 99-viewfinder-not-open
    exit 1
fi
e2e_screenshot 02-viewfinder
e2e_assert_status_bar_legible "$E2E_OUT/02-viewfinder.png" "viewfinder"

# Tap anywhere = take the picture: dead center.
read W H <<<"$(e2e_disp_size)"
adb_e shell input tap $((W / 2)) $((H / 2))
e2e_wait_text "Attached photo" 15
e2e_screenshot 03-photo-attached
e2e_assert_status_bar_legible "$E2E_OUT/03-photo-attached.png" "photo-attached"
# The Photo button STAYS while a photo is attached (another photo
# can always be taken), and the Screenshot button stays too: photos
# and one screenshot can ride the same note. Match content-desc
# exactly: the reel button stays as well and its label ("Attach
# photos from reel") contains "Attach photo" as a substring.
if [ "$(e2e_desc_count "Attach photo")" != 1 ] || [ "$(e2e_desc_count "Attach screenshot")" != 1 ]; then
    echo "e2e: FAIL — wrong buttons visible with a photo attached" >&2
    exit 1
fi
adb_e logcat -d 2>/dev/null | grep -q "attachTick" || {
    echo "e2e: FAIL — no attachTick haptic after the capture" >&2
    exit 1
}
# The attachment file is on disk next to the clip.
adb_e shell run-as "$PKG" ls files/pending | grep -q "\.jpg" || {
    echo "e2e: FAIL — no attachment file in files/pending" >&2
    exit 1
}

# --- saved pixels are in capture orientation, EXIF baked in --------------
# Regression check for the sideways-photo bug: the raw sensor frame is
# landscape with the rotation only in EXIF (tag 6 for a portrait shot),
# and consumers that ignore EXIF showed it sideways. The saved file
# must now carry the rotation in its pixels: its dimensions match the
# orientation the display was in when the shot was taken, and its EXIF
# orientation is 1 or absent. Note: the emulator's virtual camera may
# not stamp a rotated EXIF frame in the first place (it can deliver an
# already-portrait frame); this asserts the saved outcome either way,
# and the unit tests cover the forced EXIF 1/3/6/8 cases.
att_name="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep '\.jpg$' | head -1 | tr -d '\r')"
[ -n "$att_name" ] || { echo "e2e: FAIL — no attachment name" >&2; exit 1; }
adb_e shell "run-as $PKG cat files/pending/$att_name" > "$E2E_OUT/captured.jpg"
[ -s "$E2E_OUT/captured.jpg" ] || { echo "e2e: FAIL — pulled attachment empty" >&2; exit 1; }
read DW DH <<<"$(e2e_disp_size)"
read IW IH <<<"$(ffprobe -v error -select_streams v:0 -show_entries stream=width,height -of csv=p=0 "$E2E_OUT/captured.jpg" | tr ',' ' ')"
[ -n "$IW" ] && [ -n "$IH" ] || { echo "e2e: FAIL — ffprobe gave no dimensions for saved attachment" >&2; exit 1; }
echo "e2e: saved attachment ${IW}x${IH}, display ${DW}x${DH}"
if [ "$DH" -gt "$DW" ] && [ "$IH" -le "$IW" ]; then
    echo "e2e: FAIL — portrait capture saved as landscape pixels (${IW}x${IH}); orientation not baked in" >&2; exit 1
fi
if [ "$DW" -gt "$DH" ] && [ "$IW" -le "$IH" ]; then
    echo "e2e: FAIL — landscape capture saved as portrait pixels (${IW}x${IH})" >&2; exit 1
fi
ori="$(python3 - "$E2E_OUT/captured.jpg" <<'PY'
import struct, sys
data = open(sys.argv[1], 'rb').read()
ori = None
i = 2
while i + 4 <= len(data) and data[i] == 0xFF:
    marker = data[i + 1]
    if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD9:
        i += 2; continue
    size = struct.unpack('>H', data[i + 2:i + 4])[0]
    seg = data[i + 4:i + 2 + size]
    if marker == 0xE1 and seg[:6] == b'Exif\x00\x00':
        tiff = seg[6:]
        endian = '<' if tiff[:2] == b'II' else '>'
        ifd = struct.unpack(endian + 'I', tiff[4:8])[0]
        count = struct.unpack(endian + 'H', tiff[ifd:ifd + 2])[0]
        for n in range(count):
            off = ifd + 2 + n * 12
            tag, typ = struct.unpack(endian + 'HH', tiff[off:off + 4])
            if tag == 0x0112 and typ == 3:
                ori = struct.unpack(endian + 'H', tiff[off + 8:off + 10])[0]
        break
    if marker == 0xDA:
        break
    i += 2 + size
print('absent' if ori is None else ori)
PY
)"
echo "e2e: saved attachment EXIF orientation: $ori"
case "$ori" in
    absent|1|0) ;;
    *) echo "e2e: FAIL — saved attachment still carries EXIF orientation $ori" >&2; exit 1 ;;
esac

# --- thumbnail tap opens the annotation editor, X deletes -----------------
bar_center="$(e2e_node_center "Attached photo")" || {
    echo "e2e: FAIL — attachment bar node not found" >&2
    exit 1
}
read TX TY <<<"$bar_center"
adb_e shell input tap "$TX" "$TY"
e2e_wait_text "Done" 10 # editor opened: no delete, no send
e2e_tap_text "Done"
e2e_wait_text "Attached photo" 10
e2e_assert_text "Attached photo" # still there after Done
e2e_tap_text "Delete attachment"
e2e_wait_text "Attach photo" 5
if e2e_text_on_screen "Attached photo"; then
    echo "e2e: FAIL — X did not delete the attachment" >&2
    exit 1
fi
e2e_screenshot 04-deleted-buttons-back

# --- Back in the viewfinder: returns, recording NOT cancelled -------------
e2e_tap_text "Attach photo"
sleep 2
t1="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
adb_e shell input keyevent KEYCODE_BACK >/dev/null
e2e_wait_text "Tap to stop and send" 5
if e2e_text_on_screen "Attached photo"; then
    echo "e2e: FAIL — back out of the viewfinder left an attachment" >&2
    exit 1
fi
sleep 1.2
t2="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
if [ -z "$t1" ] || [ -z "$t2" ] || [ "$t1" = "$t2" ]; then
    echo "e2e: FAIL — recording did not survive the viewfinder (clock $t1 -> $t2)" >&2
    exit 1
fi
echo "e2e: back in viewfinder returned to recording, clock $t1 -> $t2"
if adb_e logcat -d 2>/dev/null | grep -q "recordingDiscarded"; then
    echo "e2e: FAIL — back in the viewfinder discarded the recording" >&2
    exit 1
fi

# --- Back on the recording discards clip AND attachment -------------------
e2e_tap_text "Attach photo"
sleep 2
read W H <<<"$(e2e_disp_size)"
adb_e shell input tap $((W / 2)) $((H / 2))
e2e_wait_text "Attached photo" 15
adb_e shell input keyevent KEYCODE_BACK >/dev/null
app_gone=0
for i in $(seq 1 25); do
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in
        *"$PKG"*) sleep 0.2 ;;
        *) app_gone=1; break ;;
    esac
done
[ "$app_gone" = 1 ] || { echo "e2e: FAIL — app still in foreground after back" >&2; exit 1; }
adb_e logcat -d 2>/dev/null | grep -q "recordingDiscarded" || {
    echo "e2e: FAIL — no recordingDiscarded log on back" >&2
    exit 1
}
# Nothing enqueued, nothing left behind: a 12s watch window on the
# pending dir (upload worker deletes on success, so leftover files
# would mean a send was queued).
sleep 12
leftover="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -E '\.(ogg|jpg)$' || true)"
if [ -n "$leftover" ]; then
    echo "e2e: FAIL — pending dir not empty after discard: $leftover" >&2
    exit 1
fi

echo "photo-attach OK: viewfinder, tap-anywhere capture, bar, X, back paths, discard"
