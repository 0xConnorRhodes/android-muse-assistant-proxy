#!/usr/bin/env bash
# muse_voice reel attach: Reel button (under Screenshot) opens the system
# photo picker in multi-select; picked photos are copied into the pending
# dir at pick time as extra attachments on top of any primary; every
# thumbnail has its own X; sending delivers EVERY attached photo to the
# receiving side (/tmp/assistant-voice/<clip>.jpg on the API host,
# <clip>-2.jpg, ...), proven by listing that dir over ssh after the
# pending dir on the phone clears (server accepted the upload).
# Leg 1: pick two, send, both arrive. Leg 2: pick two, X removes one,
# send, only the other arrives.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

PKG="${E2E_PKG:?}"
IMG_DIR="/tmp/assistant-voice"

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
# This run's uploads are e2e tests: the marker makes /wear/voice route
# them to the syslog chat, never Connor's main chat. Off in the EXIT trap.
e2e_test_sends_on "$PKG"
trap 'e2e_test_sends_off "$PKG"' EXIT

# Seed two distinct images into the media store (newest first in picker).
ffmpeg -v error -f lavfi -i color=c=red:s=480x360 -frames:v 1 "$E2E_OUT/reel-red.jpg" -y
ffmpeg -v error -f lavfi -i color=c=blue:s=480x360 -frames:v 1 "$E2E_OUT/reel-blue.jpg" -y
adb_e push "$E2E_OUT/reel-red.jpg" /sdcard/Pictures/reel-red.jpg >/dev/null
adb_e push "$E2E_OUT/reel-blue.jpg" /sdcard/Pictures/reel-blue.jpg >/dev/null
# Wait until the media store actually indexes BOTH images; the scan
# broadcast is fire-and-forget and races, so re-scan until the query
# sees both display names.
for i in $(seq 1 15); do
    n="$(adb_e shell content query --uri content://media/external/images/media --projection _display_name 2>/dev/null | grep -o 'reel-[a-z]*\.jpg' | sort -u | wc -l)"
    [ "$n" = 2 ] && break
    for f in reel-red.jpg reel-blue.jpg; do
        adb_e shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///sdcard/Pictures/$f" >/dev/null 2>&1 || true
    done
    sleep 2
done
[ "$n" = 2 ] || { echo "e2e: FAIL - media store never indexed both seeded images (saw $n)" >&2; exit 1; }

launch_recording() {
    e2e_launch "$PKG/.MainActivity"
    for i in $(seq 1 20); do
        if e2e_text_on_screen "Recording" && e2e_text_on_screen "Attach photos from reel"; then break; fi
        if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
        sleep 1
    done
    e2e_assert_text "Recording"
    e2e_assert_text "Attach photo"
    e2e_assert_text "Attach screenshot"
    e2e_assert_text "Attach photos from reel"
}

# Tap the first N selectable photo cells in the system photo picker.
cat > "$E2E_OUT/pick.py" <<'PY'
import os, re, sys
xml = sys.stdin.read()
want = int(os.environ["E2E_WANT"])
out = []
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    dm = re.search(r'content-desc="([^"]*)"', tag)
    desc = dm.group(1) if dm else ""
    if not (desc.startswith("Photo") or desc.startswith("Image")):
        continue
    bm = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
    if not bm: continue
    x1, y1, x2, y2 = map(int, bm.groups())
    if x2 - x1 < 40 or y2 - y1 < 40: continue
    out.append(((x1 + x2) // 2, (y1 + y2) // 2))
    if len(out) >= want: break
for x, y in out: print(x, y)
PY
pick_first_n() { # N
    local want="$1" picked=0 i centers=""
    for i in $(seq 1 10); do
        centers="$(e2e_dump | tee "$E2E_OUT/picker-dump.xml" | E2E_WANT="$want" python3 "$E2E_OUT/pick.py")"
        [ "$(printf '%s\n' "$centers" | grep -c '[0-9]')" = "$want" ] && break
        sleep 2
    done
    [ -n "$centers" ] || { echo "e2e: FAIL - no photo cells found in picker" >&2; e2e_screenshot 99-picker-empty; exit 1; }
    while read -r x y; do
        adb_e shell input tap "$x" "$y" </dev/null
        picked=$((picked + 1))
        sleep 1
    done <<< "$centers"
    [ "$picked" = "$want" ] || { echo "e2e: FAIL - picked $picked of $want" >&2; exit 1; }
    # Confirm button reads "Add (N)" in this picker build.
    cat > "$E2E_OUT/addtap.py" <<'PY'
import re, sys
xml = sys.stdin.read()
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r'text="([^"]*)"', tag)
    text = tm.group(1) if tm else ""
    if not (text.startswith("Add") or text == "Done"):
        continue
    bm = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    break
PY
    c="$(e2e_dump | python3 "$E2E_OUT/addtap.py")"
    [ -n "$c" ] || { echo "e2e: FAIL - no Add/Done in picker" >&2; e2e_screenshot 99-picker-noconfirm; exit 1; }
    read -r x y <<< "$c"; adb_e shell input tap "$x" "$y"
}

pending_jpgs() { adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c '\.jpg$' || true; }
clip_id_now() { adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep '\.ogg$' | head -1 | sed 's/\.ogg$//' | tr -d '\r'; }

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

server_files() { # CLIPID - lists receiving-side files for the clip, via ssh on the API host
    ssh -o BatchMode=yes -o ConnectTimeout=10 m "ls $IMG_DIR" 2>/dev/null | grep "^$1" || true
}

run_leg() { # LEG PICK REMOVE(0/1) EXPECT_ARRIVALS
    local leg="$1" pick="$2" remove="$3" expect="$4"
    launch_recording
    e2e_screenshot "$leg-01-recording"
    e2e_assert_status_bar_legible "$E2E_OUT/$leg-01-recording.png" "recording-$leg"
    e2e_tap_text "Attach photos from reel"
    sleep 2
    e2e_screenshot "$leg-02-picker"
    pick_first_n "$pick"
    # Thumbnails appear in the bottom bar; pending dir holds the copies.
    for i in $(seq 1 20); do [ "$(pending_jpgs)" = "$pick" ] && break; sleep 1; done
    [ "$(pending_jpgs)" = "$pick" ] || { echo "e2e: FAIL - $pick reel copies not in pending (got $(pending_jpgs))" >&2; exit 1; }
    e2e_screenshot "$leg-03-attached"
    e2e_dump > "$E2E_OUT/$leg-03-attached.xml" || true
    e2e_assert_status_bar_legible "$E2E_OUT/$leg-03-attached.png" "attached-$leg"
    if [ "$remove" = 1 ]; then
        c="$(e2e_node_center_nth "Delete attachment" 1)" || { echo "e2e: FAIL - no Delete node" >&2; exit 1; }
        read -r x y <<< "$c"; adb_e shell input tap "$x" "$y"
        for i in $(seq 1 10); do [ "$(pending_jpgs)" = "$expect" ] && break; sleep 1; done
        [ "$(pending_jpgs)" = "$expect" ] || { echo "e2e: FAIL - X did not remove exactly one (pending jpgs=$(pending_jpgs))" >&2; exit 1; }
        e2e_screenshot "$leg-04-after-remove"
    fi
    cid="$(clip_id_now)"
    [ -n "$cid" ] || { echo "e2e: FAIL - no clip id" >&2; exit 1; }
    send_and_wait_clear
    sleep 3
    got="$(server_files "$cid")"
    echo "e2e: receiving side for clip $cid: $got"
    count="$(printf '%s\n' "$got" | grep -c '\.jpg$' || true)"
    [ "$count" = "$expect" ] || { echo "e2e: FAIL - expected $expect image(s) on receiving side, got $count: $got" >&2; exit 1; }
}

run_leg leg1 2 0 2
run_leg leg2 2 1 1
# Leg 3: same pick-and-send flow on the unfolded inner display size
# (wm override, so screencap and dumps see the 2076x2152 display).
_e2e_unfold
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
sleep 3
run_leg leg3 2 0 2
_e2e_posture_reset
echo "reel-attach OK: picker multi-pick, copies in pending, X removes one, all photos arrive on receiving side"
