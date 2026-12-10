#!/usr/bin/env bash
# muse_voice v21: tapping Attach screenshot captures, attaches, and
# opens the annotation editor at once (no thumbnail tap needed).
# Back with the editor open closes ONLY the editor: the screenshot
# stays attached and the recording keeps running. Reopening from the
# thumbnail, drawing, and closing with Back keeps the annotated
# attachment, and tapping to send uploads clip + screenshot (the
# worker deletes both pending files only on server accept).
# Runs folded, then unfolded via wm override (annotate-attach pattern).
# Capture source is the accessibility fallback: direct launch, so no
# session-start screenshot exists; Settings is the page underneath.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
A11Y_SVC="$PKG/.MuseScreenshotAccessibilityService"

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
# This run's upload is an e2e test: the marker makes /wear/voice route
# it to the syslog chat, never Connor's main chat (off in the EXIT trap).
e2e_test_sends_on "$PKG"
adb_e logcat -c >/dev/null 2>&1 || true

# Enable the a11y capture service AFTER the last force-stop (a
# force-stopped package's service does not rebind on its own).
adb_e shell settings put secure enabled_accessibility_services "$A11Y_SVC" >/dev/null
adb_e shell settings put secure accessibility_enabled 1 >/dev/null
for i in $(seq 1 15); do
    if adb_e logcat -d 2>/dev/null | grep -q "a11yScreenshotServiceConnected"; then break; fi
    sleep 1
done
adb_e logcat -d 2>/dev/null | grep -q "a11yScreenshotServiceConnected" || {
    echo "e2e: FAIL - accessibility service never connected" >&2; exit 1; }

red_fraction() {
  ffmpeg -v error -i "$1" -f rawvideo -pix_fmt rgb24 - 2>/dev/null | python3 -c '
import sys
data=sys.stdin.buffer.read(); n=len(data)//3
red=sum(1 for i in range(0,n*3,3) if data[i]>200 and data[i+1]<80 and data[i+2]<80)
print("%.5f"%(red/n if n else -1))'
}
pull_attachment() { # OUT
  local name; name="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep '\.jpg$' | head -1 | tr -d '\r')"
  [ -n "$name" ] || return 1
  adb_e shell "run-as $PKG cat files/pending/$name" > "$1"; [ -s "$1" ]
}
assert_recording_alive() { # CONTEXT
  if adb_e logcat -d 2>/dev/null | grep -q recordingDiscarded; then
      echo "e2e: FAIL - recording was discarded ($1)" >&2; exit 1; fi
  local t1 t2
  t1="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
  sleep 1.2
  t2="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1)"
  if [ -z "$t1" ] || [ -z "$t2" ] || [ "$t1" = "$t2" ]; then
      echo "e2e: FAIL - recording not running ($1: $t1 -> $t2)" >&2; exit 1; fi
  echo "e2e: recording alive ($1: $t1 -> $t2)"
}

run_pass() { # LABEL ANNOTATE(0|1)
  local label="$1" annotate="$2" center x y w h
  adb_e shell am start -a android.settings.SETTINGS >/dev/null 2>&1 || true
  sleep 2
  e2e_launch "$PKG/.MainActivity"
  for i in $(seq 1 20); do
      if e2e_text_on_screen "Recording" && e2e_text_on_screen "Attach screenshot"; then break; fi
      sleep 1
  done
  e2e_assert_text "Recording"
  # Tap screenshot: editor must open on its own.
  e2e_tap_text "Attach screenshot"
  e2e_wait_text "Annotate attachment" 20
  e2e_assert_text "Done"; e2e_assert_text "Undo"; e2e_assert_text "Clear"
  e2e_screenshot "01-editor-auto-open-$label"
  e2e_assert_status_bar_legible "$E2E_OUT/01-editor-auto-open-$label.png" "editor-$label"
  echo "e2e: editor auto-opened on screenshot tap ($label)"
  # Back closes only the overlay.
  adb_e shell input keyevent KEYCODE_BACK >/dev/null
  e2e_wait_text "Attached screenshot" 10
  e2e_wait_gone "Annotate attachment" 10
  e2e_assert_text "Recording"
  assert_recording_alive "after editor Back, $label"
  e2e_screenshot "02-back-to-recording-$label"
  if [ "$annotate" = 1 ]; then
      # Reopen from the thumbnail, draw, close with Back: the
      # annotated attachment is kept and is the send file.
      center="$(e2e_node_center "Attached screenshot")" || { echo "e2e: FAIL - thumbnail node not found ($label)" >&2; exit 1; }
      read x y <<<"$center"
      adb_e shell input tap "$x" "$y"
      e2e_wait_text "Annotate attachment" 10
      read w h <<<"$(e2e_disp_size)"
      adb_e shell input swipe $((w*25/100)) $((h*35/100)) $((w*75/100)) $((h*35/100)) 500; sleep 1
      adb_e shell input swipe $((w*75/100)) $((h*35/100)) $((w*50/100)) $((h*65/100)) 500; sleep 1
      e2e_screenshot "03-drawn-$label"
      adb_e shell input keyevent KEYCODE_BACK >/dev/null
      e2e_wait_text "Attached screenshot" 10
      e2e_wait_gone "Annotate attachment" 10
      assert_recording_alive "after annotate Back, $label"
      pull_attachment "$E2E_OUT/annotated-$label.jpg" || { echo "e2e: FAIL - no attachment jpg after annotate ($label)" >&2; exit 1; }
      local f; f="$(red_fraction "$E2E_OUT/annotated-$label.jpg")"; echo "e2e: pen-red fraction $f ($label)"
      python3 -c "import sys; sys.exit(0 if float('$f')>0.0005 else 1)" || { echo "e2e: FAIL - annotation not saved in attachment ($label)" >&2; exit 1; }
      adb_e logcat -d 2>/dev/null | grep -q annotationSaved || { echo "e2e: FAIL - no annotationSaved log ($label)" >&2; exit 1; }
  fi
  # Send: tap the recording screen; the queue uploads clip +
  # screenshot and deletes both pending files only on server accept.
  pull_attachment "$E2E_OUT/send-$label.jpg" || { echo "e2e: FAIL - screenshot not attached at send ($label)" >&2; exit 1; }
  e2e_tap_text "Recording"
  local cleared=0 remaining=""
  for i in $(seq 1 90); do
      remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -cE '\.(ogg|jpg)$' || true)"
      if [ "$remaining" = "0" ]; then cleared=1; break; fi
      sleep 1
  done
  if [ "$cleared" -ne 1 ]; then
      echo "e2e: FAIL - pending clip/screenshot not uploaded within 90s ($label, left=$remaining)" >&2; exit 1; fi
  echo "e2e: pass OK ($label): auto-open, Back kept attachment + recording, send carried the screenshot"
}

run_pass folded 1
adb_e shell wm size 2076x2152 >/dev/null; adb_e shell wm density 480 >/dev/null; sleep 2
run_pass unfolded 0
adb_e shell wm size reset >/dev/null; adb_e shell wm density reset >/dev/null
adb_e shell settings put secure accessibility_enabled 0 >/dev/null 2>&1 || true

echo "screenshot-auto-editor OK: screenshot tap auto-opens editor, Back closes only the editor, annotate + send verified, both postures"
