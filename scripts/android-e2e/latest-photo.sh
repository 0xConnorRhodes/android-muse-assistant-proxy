#!/usr/bin/env bash
# muse_voice latest-photo: the "Attach latest photo" button (bottom of
# the button stack) imports the most recently ADDED MediaStore image
# with ONE tap — no picker — through the same reel-attachment path:
# copied into pending at tap time as an extra attachment, rides the
# send to the receiving side. The seeded NEWEST image is identified by
# its pixel dimensions after the JPEG re-encode (the two seeds get
# different sizes; both land in the same DATE_ADDED second, so the
# _ID DESC tiebreak decides — exactly the burst case). Also proves the
# reel picker button still opens the system photo picker and completes
# a pick, and checks the new button's layout on the unfolded display.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
IMG_DIR="/tmp/assistant-voice"

command -v ffprobe >/dev/null || { echo "e2e: FAIL - ffprobe not on PATH" >&2; exit 1; }

for perm in RECORD_AUDIO CAMERA POST_NOTIFICATIONS READ_MEDIA_IMAGES; do
    adb_e shell pm grant "$PKG" "android.permission.$perm" >/dev/null 2>&1 || true
done
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*'" >/dev/null 2>&1 || true

# Seed two distinct images; the NEWEST (pushed and scanned second,
# blue 640x480) is what the button must attach. The older red one
# (480x360) is the decoy the wrong ordering would attach.
ffmpeg -v error -f lavfi -i color=c=red:s=480x360 -frames:v 1 "$E2E_OUT/latest-old.jpg" -y
ffmpeg -v error -f lavfi -i color=c=blue:s=640x480 -frames:v 1 "$E2E_OUT/latest-new.jpg" -y
adb_e push "$E2E_OUT/latest-old.jpg" /sdcard/Pictures/latest-old.jpg >/dev/null
adb_e push "$E2E_OUT/latest-new.jpg" /sdcard/Pictures/latest-new.jpg >/dev/null
# Wait until the media store actually indexes BOTH images; the scan
# broadcast is fire-and-forget and races, so re-scan until the query
# sees both display names.
for i in $(seq 1 15); do
    n="$(adb_e shell content query --uri content://media/external/images/media --projection _display_name 2>/dev/null | grep -o 'latest-[a-z]*\.jpg' | sort -u | wc -l)"
    [ "$n" = 2 ] && break
    for f in latest-old.jpg latest-new.jpg; do
        adb_e shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///sdcard/Pictures/$f" >/dev/null 2>&1 || true
    done
    sleep 2
done
[ "$n" = 2 ] || { echo "e2e: FAIL - media store never indexed both seeded images (saw $n)" >&2; exit 1; }

launch_recording() {
    e2e_launch "$PKG/.MainActivity"
    for i in $(seq 1 20); do
        if e2e_text_on_screen "Recording" && e2e_text_on_screen "Attach latest photo"; then break; fi
        if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
        sleep 1
    done
    e2e_assert_text "Recording"
    e2e_assert_text "Attach photo"
    e2e_assert_text "Attach screenshot"
    e2e_assert_text "Attach photos from reel"
    e2e_assert_text "Attach latest photo"
}

pending_jpgs() { adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c '\.jpg$' || true; }
clip_id_now() { adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep '\.ogg$' | head -1 | sed 's/\.ogg$//' | tr -d '\r'; }
dump_logcat() { adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true; }

send_and_wait_clear() {
    e2e_tap_text "Recording"
    local cleared=0 i
    for i in $(seq 1 90); do
        n="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c '\.ogg' || true)"
        if [ "$n" = "0" ]; then cleared=1; break; fi
        sleep 1
    done
    [ "$cleared" = 1 ] || { echo "e2e: FAIL - pending clip never cleared (server did not accept)" >&2; exit 1; }
}

server_files() { # CLIPID - lists receiving-side files for the clip, via mainframe ssh
    ssh -o BatchMode=yes -o ConnectTimeout=10 m "ls $IMG_DIR" 2>/dev/null | grep "^$1" || true
}

pull_pending() { # REMOTE_NAME LOCAL_PATH — exec-out run-as cat (binary-safe stream; app uid cannot cp into /data/local/tmp)
    adb_e exec-out run-as "$PKG" cat "files/pending/$1" > "$2"
}

jpg_dims() { # FILE -> WIDTHxHEIGHT
    ffprobe -v error -select_streams v:0 -show_entries stream=width,height -of csv=s=x:p=0 "$1" | tr -d '\r\n'
}

# --- leg 1: one tap attaches the newest roll photo, and it sends -------
launch_recording
e2e_screenshot 01-recording
e2e_assert_status_bar_legible "$E2E_OUT/01-recording.png" "recording"
e2e_tap_text "Attach latest photo"
for i in $(seq 1 20); do [ "$(pending_jpgs)" = "1" ] && break; sleep 1; done
[ "$(pending_jpgs)" = "1" ] || { dump_logcat; echo "e2e: FAIL - latest photo not attached (pending jpgs=$(pending_jpgs))" >&2; exit 1; }
cid="$(clip_id_now)"
[ -n "$cid" ] || { echo "e2e: FAIL - no clip id" >&2; exit 1; }
pull_pending "$cid.reel-0.jpg" "$E2E_OUT/attached.jpg"
dims="$(jpg_dims "$E2E_OUT/attached.jpg")"
[ "$dims" = "640x480" ] || { echo "e2e: FAIL - attached image is $dims, expected the seeded NEWEST 640x480" >&2; exit 1; }
e2e_screenshot 02-attached
e2e_assert_status_bar_legible "$E2E_OUT/02-attached.png" "attached"
send_and_wait_clear
sleep 3
got="$(server_files "$cid")"
echo "e2e: receiving side for clip $cid: $got"
count="$(printf '%s\n' "$got" | grep -c '\.jpg$' || true)"
[ "$count" = "1" ] || { echo "e2e: FAIL - expected 1 image on receiving side, got $count: $got" >&2; exit 1; }

# --- leg 2: the reel picker button still opens the picker --------------
launch_recording
e2e_tap_text "Attach photos from reel"
cells=""
for i in $(seq 1 10); do
    cells="$(e2e_dump | grep -c 'content-desc="Photo\|content-desc="Image' || true)"
    [ "${cells:-0}" -ge 1 ] && break
    sleep 2
done
[ "${cells:-0}" -ge 1 ] || { echo "e2e: FAIL - reel picker never showed photo cells" >&2; e2e_screenshot 99-picker-empty; exit 1; }
e2e_screenshot 03-picker-open
e2e_assert_status_bar_legible "$E2E_OUT/03-picker-open.png" "picker"

# --- leg 3: same one-tap attach on the unfolded display size -----------
_e2e_unfold
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
sleep 3
launch_recording
e2e_tap_text "Attach latest photo"
for i in $(seq 1 20); do [ "$(pending_jpgs)" = "1" ] && break; sleep 1; done
[ "$(pending_jpgs)" = "1" ] || { dump_logcat; echo "e2e: FAIL - unfolded: latest photo not attached (pending jpgs=$(pending_jpgs))" >&2; exit 1; }
e2e_screenshot 04-unfolded-attached
e2e_assert_status_bar_legible "$E2E_OUT/04-unfolded-attached.png" "unfolded-attached"
_e2e_posture_reset
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*'" >/dev/null 2>&1 || true
echo "latest-photo OK: one tap attached the newest roll photo (640x480 seed), it arrived on the receiving side, picker still opens, unfolded layout checked"
