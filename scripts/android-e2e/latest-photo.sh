#!/usr/bin/env bash
# muse_voice latest-photo: the "Attach latest photo" button (bottom of
# the button stack) imports the most recently ADDED MediaStore image
# with ONE tap — no picker — through the same reel-attachment path:
# copied into pending at tap time as an extra attachment, rides the
# send to the receiving side. The seeded NEWEST image is identified by
# its pixel dimensions after the JPEG re-encode (the two seeds get
# different sizes; both land in the same DATE_ADDED second, so the
# _ID DESC tiebreak decides — exactly the burst case). Also proves the
# reel picker button still opens the system photo picker, and (AVD
# only) checks the new button's layout on the unfolded display.
#
# Real-device safe (--serial): never wipes pending or rewrites app
# prefs, waits per-clip (not per-directory) for the send, tracks only
# clips THIS run created for cleanup (never Connor's own), skips the
# unfolded leg (wm size overrides must not stick to Connor's phone),
# and removes its seed images from the media store at the end.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

PKG="${E2E_PKG:?}"
IMG_DIR="/tmp/assistant-voice"

command -v ffprobe >/dev/null || { echo "e2e: FAIL - ffprobe not on PATH" >&2; exit 1; }

IS_EMU="$(adb_e shell getprop ro.kernel.qemu | tr -d '\r')"
[ "$IS_EMU" = "1" ] || echo "e2e: real device — guarded mode (no pending wipe, no prefs rewrite, no wm-size leg)"

pending_jpgs() { adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c '\.jpg$' || true; }
ogg_list() { adb_e shell "run-as $PKG ls files/pending 2>/dev/null" | grep '\.ogg$' | sed 's/\.ogg$//' | tr -d '\r' || true; }
dump_logcat() { adb_e logcat -d > "$E2E_OUT/logcat.txt" 2>/dev/null || true; }
jpg_dims() { # FILE -> WIDTHxHEIGHT
    ffprobe -v error -select_streams v:0 -show_entries stream=width,height -of csv=s=x:p=0 "$1" | tr -d '\r\n'
}

# Clip ids created since BEFORE (a multiline ogg_list snapshot).
new_clips() {
    local now
    now="$(ogg_list | sort)"
    [ -z "$now" ] && return 0
    if [ -z "$1" ]; then printf '%s\n' "$now"; return; fi
    comm -13 <(printf '%s\n' "$1" | sort) <(printf '%s\n' "$now")
}

MY_CLIPS=""
LAST_CLIP=""

launch_recording() {
    local before new
    before="$(ogg_list)"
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
    new="$(new_clips "$before")"
    MY_CLIPS="$MY_CLIPS $new"
    LAST_CLIP="$(printf '%s\n' $new | head -1)"
}

# Wait until THIS clip's ogg leaves pending (upload accepted) — not
# until the whole directory is empty: a real device can hold unrelated
# clips from Connor's own use.
send_and_wait_clear() { # CLIPID
    e2e_tap_text "Recording"
    local cleared=0 i
    for i in $(seq 1 90); do
        if ! ogg_list | grep -q "^$1\$"; then
            cleared=1; break
        fi
        sleep 1
    done
    [ "$cleared" = 1 ] || { echo "e2e: FAIL - pending clip $1 never cleared (server did not accept)" >&2; exit 1; }
}

server_files() { # CLIPID - lists receiving-side files for the clip, via ssh on the API host
    ssh -o BatchMode=yes -o ConnectTimeout=10 m "ls $IMG_DIR" 2>/dev/null | grep "^$1" || true
}

pull_pending() { # REMOTE_NAME LOCAL_PATH — exec-out run-as cat (binary-safe stream; app uid cannot cp into /data/local/tmp)
    adb_e exec-out run-as "$PKG" cat "files/pending/$1" > "$2"
}

cleanup() {
    # The e2e marker: a crashed run must not leave Connor's real
    # recordings marked (the app also ignores markers older than 6h).
    e2e_test_sends_off "$PKG"
    # Seeded media-store images: file + index row.
    for f in latest-old.jpg latest-new.jpg; do
        adb_e shell rm -f "/sdcard/Pictures/$f" >/dev/null 2>&1 || true
        adb_e shell content delete --uri content://media/external/images/media --where "_display_name='$f'" >/dev/null 2>&1 || true
    done
    # Clips this run left pending (never sent: leg 2, leg 3). Only ever
    # the ids this run tracked — Connor's own clips are never touched.
    for cid in $MY_CLIPS; do
        adb_e shell "run-as $PKG sh -c \"rm -f files/pending/$cid.*\"" >/dev/null 2>&1 || true
    done
    adb_e shell "run-as $PKG ls files/pending" > "$E2E_OUT/pending-after-cleanup.txt" 2>/dev/null || true
}
trap cleanup EXIT

for perm in RECORD_AUDIO CAMERA POST_NOTIFICATIONS READ_MEDIA_IMAGES; do
    adb_e shell pm grant "$PKG" "android.permission.$perm" >/dev/null 2>&1 || true
done
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

# This run's send legs upload real clips (its own seeds): the marker
# makes /wear/voice route them to the syslog chat, never Connor's main
# chat. Works in guarded device mode too — it is one marker file, not
# a prefs rewrite. Off again in the EXIT cleanup above.
e2e_test_sends_on "$PKG"

if [ "$IS_EMU" = "1" ]; then
    cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
    adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
    adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null
    adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*'" >/dev/null 2>&1 || true
fi
pending_before="$(pending_jpgs)"

# Seed two distinct images; the NEWEST (pushed and scanned second,
# blue 640x480) is what the button must attach. The older red one
# (480x360) is the decoy the wrong ordering would attach. Both are
# removed from the media store again by the EXIT trap.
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

# AVD only: fresh boots attach external_primary LATE, and while the
# volume is unattached APP queries see an empty store (shell's content
# query bypasses the volume check and still lists the rows — the
# empty-cursor window this scenario lost to twice). Wait out the
# post-mount rescan, then re-verify the seeds survived it.
if [ "$IS_EMU" = "1" ]; then
    for i in $(seq 1 60); do
        adb_e logcat -d 2>/dev/null | grep -q "Scanned external_primary due to REASON_MOUNTED" && break
        sleep 2
    done
    for i in $(seq 1 10); do
        n="$(adb_e shell content query --uri content://media/external/images/media --projection _display_name 2>/dev/null | grep -o 'latest-[a-z]*\.jpg' | sort -u | wc -l)"
        [ "$n" = 2 ] && break
        for f in latest-old.jpg latest-new.jpg; do
            adb_e shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///sdcard/Pictures/$f" >/dev/null 2>&1 || true
        done
        sleep 2
    done
    [ "$n" = 2 ] || { echo "e2e: FAIL - seeds lost in the post-mount rescan (saw $n)" >&2; exit 1; }
fi

# Shell's content query sees rows MediaScanner has not PUBLISHED yet
# (is_pending=1); apps do not. Wait until both seeds are published, or
# the app would rightly attach a different "newest" than the probe
# saw. Then the real-device probe below reads the newest APP-VISIBLE
# image — the same view the app's query gets.
for i in $(seq 1 22); do
    pend="0"
    for f in latest-old.jpg latest-new.jpg; do
        p="$(adb_e shell content query --uri content://media/external/images/media --projection is_pending --where "\"_display_name='$f'\"" 2>/dev/null | grep -o 'is_pending=[0-9]' | head -1 | cut -d= -f2)"
        if [ "$p" = "1" ]; then
            pend=1
            # A row stuck pending is exactly what a re-scan unpicks.
            adb_e shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///sdcard/Pictures/$f" >/dev/null 2>&1 || true
        fi
    done
    [ "$pend" = "0" ] && break
    sleep 2
done
[ "$pend" = "0" ] || { echo "e2e: FAIL - seeded images never published (is_pending stuck 1)" >&2; exit 1; }

# The real device's newest roll image is whatever Connor's phone last
# saved, not our seed — probe it (newest _id row; _id DESC matches the
# app's DATE_ADDED DESC + _id DESC order) and expect ITS dimensions.
# The import re-encodes with EXIF orientation baked in, so accept
# swapped width/height for rotated photos.
EXPECT_DIMS="640x480"
if [ "$IS_EMU" != "1" ]; then
    top_data="$(adb_e shell content query --uri content://media/external/images/media --projection _data --sort "'_id DESC'" 2>/dev/null | head -1 | sed 's/^Row: [0-9]* _data=//' | tr -d '\r')"
    [ -n "$top_data" ] || { echo "e2e: FAIL - could not read the newest roll image path" >&2; exit 1; }
    adb_e pull "$top_data" "$E2E_OUT/expected-newest.jpg" >/dev/null
    EXPECT_DIMS="$(jpg_dims "$E2E_OUT/expected-newest.jpg")"
    echo "e2e: real device — newest app-visible roll image: $top_data (${EXPECT_DIMS})"
fi

# --- leg 1: one tap attaches the newest roll photo, and it sends -------
launch_recording
e2e_screenshot 01-recording
e2e_assert_status_bar_legible "$E2E_OUT/01-recording.png" "recording"
e2e_tap_text "Attach latest photo"
adb_e logcat -c 2>/dev/null || true   # boot spew evicts the app's own lines; keep only what happens after the tap
want_jpgs="$((pending_before + 1))"
for i in $(seq 1 20); do [ "$(pending_jpgs)" = "$want_jpgs" ] && break; sleep 1; done
[ "$(pending_jpgs)" = "$want_jpgs" ] || { dump_logcat; adb_e shell "dumpsys window windows 2>/dev/null | grep -iE 'musevoice|FocusedWindow'" > "$E2E_OUT/windows.txt" 2>/dev/null || true; e2e_dump > "$E2E_OUT/fail-tree.xml" 2>/dev/null || true; echo "e2e: FAIL - latest photo not attached (pending jpgs=$(pending_jpgs), want $want_jpgs)" >&2; exit 1; }
cid="$LAST_CLIP"
[ -n "$cid" ] || { echo "e2e: FAIL - no clip id" >&2; exit 1; }
pull_pending "$cid.reel-0.jpg" "$E2E_OUT/attached.jpg"
dims="$(jpg_dims "$E2E_OUT/attached.jpg")"
dw="${EXPECT_DIMS%x*}"; dh="${EXPECT_DIMS#*x}"
if [ "$dims" != "$EXPECT_DIMS" ] && [ "$dims" != "${dh}x${dw}" ]; then
    dump_logcat
    adb_e shell "content query --uri content://media/external/images/media --projection _display_name --sort '_id DESC'" 2>/dev/null | head -4 > "$E2E_OUT/mediastore-top.txt" || true
    echo "e2e: FAIL - attached image is $dims, expected the newest roll image $EXPECT_DIMS (mediastore-top.txt has the store's newest rows)" >&2
    exit 1
fi
e2e_screenshot 02-attached
e2e_assert_status_bar_legible "$E2E_OUT/02-attached.png" "attached"
send_and_wait_clear "$cid"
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

# --- leg 3 (AVD only): same one-tap attach on the unfolded display -----
if [ "$IS_EMU" = "1" ]; then
    _e2e_unfold
    adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
    sleep 3
    launch_recording
    e2e_tap_text "Attach latest photo"
    adb_e logcat -c 2>/dev/null || true
    for i in $(seq 1 20); do [ "$(pending_jpgs)" = "1" ] && break; sleep 1; done
    [ "$(pending_jpgs)" = "1" ] || { dump_logcat; echo "e2e: FAIL - unfolded: latest photo not attached (pending jpgs=$(pending_jpgs))" >&2; exit 1; }
    e2e_screenshot 04-unfolded-attached
    e2e_assert_status_bar_legible "$E2E_OUT/04-unfolded-attached.png" "unfolded-attached"
    _e2e_posture_reset
fi
echo "latest-photo OK: one tap attached the newest roll photo ($EXPECT_DIMS), it arrived on the receiving side, picker still opens${IS_EMU:+, unfolded layout checked}"
