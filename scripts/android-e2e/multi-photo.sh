#!/usr/bin/env bash
# muse_voice multiple camera photos on one note (2026-12): the Photo
# button stays offered after a photo is attached, so a second photo
# can be taken on the same clip; both photos sit in the bottom bar as
# their own thumbnails, both files are on disk (<clipId>.photo.jpg +
# <clipId>.photo-1.jpg) and the attach-order sidecar lists both
# (PHOTO,PHOTO-1). Deleting the FIRST photo via its own X leaves the
# second attached — thumbnail, file, and sidecar all agree — and a
# real stop-and-send delivers exactly the surviving photo: the
# receiving side holds one image for the clip and its bytes are the
# surviving photo's bytes.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
IMG_DIR="/tmp/assistant-voice"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO 2>/dev/null || true
adb_e shell pm grant "$PKG" android.permission.CAMERA 2>/dev/null || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG"
# Later-launch semantics: the one-time first-launch ask already
# happened (seed the flag while the app is dead). Same push+cp seed
# photo-attach and reel-attach use: the app reads shared_prefs/muse_voice.xml.
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null
adb_e shell "run-as $PKG rm -rf files/pending" >/dev/null 2>&1 || true
# This run's upload is an e2e test: the marker makes /wear/voice route
# it to the syslog chat, never Connor's main chat. Off in the EXIT trap.
e2e_test_sends_on "$PKG"
trap 'e2e_test_sends_off "$PKG"' EXIT
sleep 1

launch_recording() {
    adb_e shell am start -a android.intent.action.MAIN \
        -c android.intent.category.LAUNCHER -n "$PKG/.MainActivity" >/dev/null
    e2e_wait_text "Recording" 30 || {
        echo "e2e: FAIL — recording screen never appeared" >&2
        exit 1
    }
    # Auto-start fires ~1.2s in; wait for the live state.
    e2e_wait_text "Tap to stop and send" 15 || {
        echo "e2e: FAIL — recording never auto-started" >&2
        exit 1
    }
}

# Open the viewfinder and tap anywhere to shoot. Same dance as
# photo-attach / screenshot-plus-photo.
attach_photo() {
    e2e_tap_text "Attach photo"
    sleep 3
    if e2e_text_on_screen "Tap to stop and send"; then
        echo "e2e: FAIL — viewfinder never opened" >&2
        exit 1
    fi
    read -r W H <<< "$(e2e_disp_size)"
    adb_e shell input tap $((W / 2)) $((H / 2))
}

pending_ls() {
    adb_e shell "run-as $PKG ls files/pending" 2>/dev/null | tr -d '\r'
}

sidecar() {
    local cid="$1"
    adb_e shell "run-as $PKG cat files/pending/$cid.attach_order" 2>/dev/null | tr -d '\r\n'
}

# Wait for exactly N "Attached photo" bars in the bottom bar.
wait_photo_bars() { # COUNT [TIMEOUT_S]
    local want="$1" timeout="${2:-15}" waited=0 got
    while true; do
        got="$(e2e_desc_count "Attached photo")"
        [ "$got" = "$want" ] && return 0
        if [ "$waited" -ge "$timeout" ]; then
            echo "e2e: FAIL — wanted $want Attached photo bars, saw $got" >&2
            return 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
}

launch_recording
e2e_screenshot "01-recording"

# --- Photo #1: the Photo button must STAY offered afterwards. -------
attach_photo
e2e_wait_text "Attached photo" 15 || {
    echo "e2e: FAIL — no attachment bar after the first photo" >&2
    exit 1
}
wait_photo_bars 1 || exit 1
if [ "$(e2e_desc_count "Attach photo")" != 1 ]; then
    echo "e2e: FAIL — Photo button not offered with a photo attached" >&2
    exit 1
fi
files="$(pending_ls)"
cid="$(printf '%s\n' "$files" | grep '\.ogg$' | head -1 | sed 's/\.ogg$//')"
[ -n "$cid" ] || { echo "e2e: FAIL — no clip in pending" >&2; exit 1; }
printf '%s\n' "$files" | grep -qx "$cid.photo.jpg" || {
    echo "e2e: FAIL — first photo file missing: $files" >&2
    exit 1
}
[ "$(sidecar "$cid")" = "PHOTO" ] || {
    echo "e2e: FAIL — sidecar after photo #1: '$(sidecar "$cid")'" >&2
    exit 1
}
e2e_screenshot "02-one-photo"

# --- Photo #2: second file, second bar, sidecar lists both. ---------
attach_photo
wait_photo_bars 2 || exit 1
files="$(pending_ls)"
printf '%s\n' "$files" | grep -qx "$cid.photo.jpg" || {
    echo "e2e: FAIL — first photo file gone after photo #2: $files" >&2
    exit 1
}
printf '%s\n' "$files" | grep -qx "$cid.photo-1.jpg" || {
    echo "e2e: FAIL — second photo file missing: $files" >&2
    exit 1
}
[ "$(sidecar "$cid")" = "PHOTO,PHOTO-1" ] || {
    echo "e2e: FAIL — sidecar after photo #2: '$(sidecar "$cid")'" >&2
    exit 1
}
e2e_screenshot "03-two-photos"

# Keep the second photo's bytes: after the first photo is deleted,
# the send must deliver exactly these.
adb_e shell "run-as $PKG cat files/pending/$cid.photo-1.jpg" > "$E2E_OUT/survivor.jpg"
[ -s "$E2E_OUT/survivor.jpg" ] || {
    echo "e2e: FAIL — could not pull the second photo's bytes" >&2
    exit 1
}

# --- Delete the FIRST photo via its own X. --------------------------
# Bars render in attach order, so the first "Delete attachment" X is
# photo #1's own (same convention as screenshot-plus-photo).
e2e_tap_text "Delete attachment"
wait_photo_bars 1 || exit 1
files="$(pending_ls)"
if printf '%s\n' "$files" | grep -qx "$cid.photo.jpg"; then
    echo "e2e: FAIL — first photo file survived its X" >&2
    exit 1
fi
printf '%s\n' "$files" | grep -qx "$cid.photo-1.jpg" || {
    echo "e2e: FAIL — second photo file wrongly deleted: $files" >&2
    exit 1
}
[ "$(sidecar "$cid")" = "PHOTO-1" ] || {
    echo "e2e: FAIL — sidecar after deleting photo #1: '$(sidecar "$cid")'" >&2
    exit 1
}
e2e_screenshot "04-first-photo-deleted"

# --- Real send: the receiver gets exactly the surviving photo. ------
e2e_tap_text "Recording"
sleep 2
for _ in $(seq 1 30); do
    adb_e shell pidof "$PKG" >/dev/null 2>&1 || break
    sleep 1
done
waited=0
while [ "$(pending_ls | grep -c "\.ogg$")" != 0 ]; do
    if [ "$waited" -ge 90 ]; then
        echo "e2e: FAIL — clip never left pending (upload never accepted)" >&2
        exit 1
    fi
    sleep 2
    waited=$((waited + 2))
done
if pending_ls | grep -q "^$cid"; then
    echo "e2e: FAIL — leftovers for $cid in pending after send" >&2
    exit 1
fi

# The receiving side holds exactly ONE image for this clip (a real
# send through the production /wear/voice endpoint), and its bytes
# are the surviving photo's.
received="$(ssh -o BatchMode=yes -o ConnectTimeout=10 m "ls $IMG_DIR" 2>/dev/null \
    | grep "^$cid" | grep '\.jpg$' || true)"
if [ "$(printf '%s\n' "$received" | grep -c .)" != 1 ]; then
    echo "e2e: FAIL — expected exactly one received image for $cid, got: $received" >&2
    exit 1
fi
ssh -o BatchMode=yes -o ConnectTimeout=10 m "cat $IMG_DIR/$received" \
    > "$E2E_OUT/received.jpg" 2>/dev/null
if ! cmp -s "$E2E_OUT/survivor.jpg" "$E2E_OUT/received.jpg"; then
    echo "e2e: FAIL — received image is not the surviving photo" >&2
    exit 1
fi
e2e_screenshot "05-sent"
