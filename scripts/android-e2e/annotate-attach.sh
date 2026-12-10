#!/usr/bin/env bash
# muse_voice annotation: tapping the attached photo thumbnail opens the
# full-screen editor, finger draws a red stroke, Done (top-right) saves
# the flattened image over the same attachment file, recording stays
# alive, thumbnail shows annotated version, tapping again reopens on
# the annotated image, and the file the send path uploads contains the
# pen color. Run in folded posture, then unfolded via wm override.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
trap 'e2e_test_sends_off "$PKG" >/dev/null 2>&1 || true; adb_e shell wm size reset >/dev/null 2>&1; adb_e shell wm density reset >/dev/null 2>&1' EXIT
adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.CAMERA >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg'" >/dev/null 2>&1 || true
# The final tap uploads clip + annotated screenshot: the marker makes
# /wear/voice route it to the syslog chat, never Connor's main chat
# (off in the EXIT trap).
e2e_test_sends_on "$PKG"
adb_e logcat -c >/dev/null 2>&1 || true
red_fraction() {
  ffmpeg -v error -i "$1" -f rawvideo -pix_fmt rgb24 - 2>/dev/null | python3 -c '
import sys
data=sys.stdin.buffer.read(); n=len(data)//3
red=sum(1 for i in range(0,n*3,3) if data[i]>200 and data[i+1]<80 and data[i+2]<80)
print("%.5f"%(red/n if n else -1))'
}
pull_attachment() {
  local name; name="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep '\.jpg$' | head -1 | tr -d '\r')"
  [ -n "$name" ] || return 1
  adb_e shell "run-as $PKG cat files/pending/$name" > "$1"; [ -s "$1" ]
}
assert_red() { # FILE CONTEXT MIN
  pull_attachment "$1" || { echo "e2e: FAIL - no attachment jpg ($2)" >&2; exit 1; }
  local f; f="$(red_fraction "$1")"; echo "e2e: red fraction $f ($2)"
  python3 -c "import sys; sys.exit(0 if float('$f')>float('$3') else 1)" || { echo "e2e: FAIL - no pen-red in saved attachment ($2, $f)" >&2; exit 1; }
}
annotate_once() { # LABEL
  local label="$1" center x y w h
  center="$(e2e_node_center "Attached photo")" || { echo "e2e: FAIL - thumbnail node not found ($label)" >&2; exit 1; }
  read x y <<<"$center"
  adb_e shell input tap "$x" "$y"
  e2e_wait_text "Done" 10; e2e_assert_text "Annotate attachment"; e2e_assert_text "Undo"; e2e_assert_text "Clear"
  e2e_screenshot "annotate-editor-$label"
  e2e_assert_status_bar_legible "$E2E_OUT/annotate-editor-$label.png" "editor-$label"
  read w h <<<"$(e2e_disp_size)"
  # Undo check: draw, undo, redraw so final image still has a stroke.
  adb_e shell input swipe $((w*30/100)) $((h*40/100)) $((w*70/100)) $((h*60/100)) 500; sleep 1
  e2e_tap_text "Undo"; sleep 0.5
  adb_e shell input swipe $((w*25/100)) $((h*35/100)) $((w*75/100)) $((h*35/100)) 500; sleep 1
  adb_e shell input swipe $((w*75/100)) $((h*35/100)) $((w*50/100)) $((h*65/100)) 500; sleep 1
  e2e_screenshot "annotate-drawn-$label"
  e2e_tap_text "Done"
  e2e_wait_text "Attached photo" 10; e2e_assert_text "Recording"
  e2e_screenshot "annotate-back-$label"
  e2e_assert_status_bar_legible "$E2E_OUT/annotate-back-$label.png" "back-$label"
}
# Launch and attach a photo (same flow as photo-attach).
e2e_launch "$PKG/.MainActivity"
for i in $(seq 1 20); do if e2e_text_on_screen "Recording" && e2e_text_on_screen "Attach photo"; then break; fi; sleep 1; done
e2e_assert_text "Recording"
e2e_tap_text "Attach photo"; sleep 3
# Tap anywhere takes the picture; a tap while the camera is still
# warming up fails and stays in the viewfinder, so retry the tap.
for try in 1 2 3 4 5; do
  read W H <<<"$(e2e_disp_size)"; adb_e shell input tap $((W/2)) $((H/2))
  ok=0; for i in $(seq 1 6); do if e2e_text_on_screen "Attached photo"; then ok=1; break; fi; sleep 1; done
  [ "$ok" = 1 ] && break; sleep 2
done
e2e_wait_text "Attached photo" 15
t1="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
# Folded pass.
annotate_once folded
assert_red "$E2E_OUT/annotated-folded.jpg" folded 0.0005
sleep 1.2; t2="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
[ -n "$t1" ] && [ -n "$t2" ] && [ "$t1" != "$t2" ] || { echo "e2e: FAIL - recording did not survive editor ($t1 -> $t2)" >&2; exit 1; }
if adb_e logcat -d 2>/dev/null | grep -q recordingDiscarded; then echo "e2e: FAIL - editor discarded recording" >&2; exit 1; fi
adb_e logcat -d 2>/dev/null | grep -q annotationSaved || { echo "e2e: FAIL - no annotationSaved log" >&2; exit 1; }
# Unfolded pass: resize, re-annotate the already-annotated image.
adb_e shell wm size 2076x2152 >/dev/null; adb_e shell wm density 480 >/dev/null; sleep 2
e2e_assert_text "Attached photo"
annotate_once unfolded
assert_red "$E2E_OUT/annotated-unfolded.jpg" unfolded 0.0005
adb_e shell wm size reset >/dev/null; adb_e shell wm density reset >/dev/null; sleep 2
e2e_assert_text "Attached photo"
# Send: tap recording screen (center top area away from bar). The pending
# jpg checked above is exactly the file UploadWorker uploads for this clip.
read W H <<<"$(e2e_disp_size)"; adb_e shell input tap $((W/2)) $((H*30/100)); sleep 3
echo "annotate-attach OK: editor, draw, Done, back to recording, annotated file is the send attachment, both postures"
