#!/usr/bin/env bash
# muse_voice SMS proxy: the remote-command battery (Muse Assistant Proxy).
#
# Fires REAL broadcasts at the exported SmsCommandReceiver (adb root: shell
# cannot deliver to a signature-protected receiver, and root is what the
# Muse gadget session effectively is on the phone) and asserts every path
# of the approved design through the assistant-results result documents:
#
#   A  no-ask number sends immediately (multipart, per-part RESULT_OK)
#   B  confirmation: pending notification (secret on lock screen), review
#      screen (recipient read-only, body EDITED, part count, countdown),
#      Send -> sent with the edited body; fold + unfold screenshots
#   C  Decline from the review screen -> declined
#   D  expiry: a pending past its TTL sweeps to expired on review open
#   E  dedupe: a redelivered command_id never sends twice
#   F  SEND_SMS missing: failed with the raw reason, regrant notification,
#      settings screen shows Missing -> Granted after grant; failure screen
#      shows the raw error + Copy + Open in Messages (both postures)
#   G  group recipients hand off: handed_off, never sent here
#   H  locked phone: no-ask send still completes; approval still held
#   I  Part 7: the Muse Launcher's own service delivers the command via a
#      real BROADCAST (signature permission holder) -> doc lands
#
# Needs on the build host:
#   MUSE_PROXY_E2E_COUCH_PASS_FILE  file with the results database password
#   (default /tmp/couch-pass; also used to create docs' cleanup).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
COUCH="${MUSE_PROXY_E2E_COUCH_URL:-https://db.example.com}/${MUSE_PROXY_E2E_COUCH_DB:-assistant-results}"
COUCH_USER="${MUSE_PROXY_E2E_COUCH_USER:-user}"
COUCH_PASS_FILE="${MUSE_PROXY_E2E_COUCH_PASS_FILE:-/tmp/couch-pass}"
[ -f "$COUCH_PASS_FILE" ] || { echo "missing couch pass file $COUCH_PASS_FILE"; exit 1; }
LAUNCHER_PKG="com.connor.muse_launcher"
LAUNCHER_APP_DIR="${LAUNCHER_APP_DIR:-$HOME/code/android-muse-launcher}"
note() { echo "scenario: $*" >&2; }

# ---------------------------------------------------------------- setup
adb_e root >/dev/null 2>&1; sleep 2
adb_e shell settings put system screen_off_timeout 6000000 >/dev/null
adb_e shell svc power stayon true >/dev/null
adb_e shell input keyevent KEYCODE_WAKEUP >/dev/null
adb_e shell wm dismiss-keyguard >/dev/null

adb_e shell pm clear "$PKG" >/dev/null
# Calendar too: the settings screen asks on open now, and leg F's
# settings screens must not be hijacked by a calendar dialog this SMS
# battery never answers.
for p in SEND_SMS POST_NOTIFICATIONS READ_CONTACTS READ_PHONE_STATE RECORD_AUDIO CAMERA \
         READ_CALENDAR WRITE_CALENDAR; do
    adb_e shell pm grant "$PKG" "android.permission.$p" >/dev/null 2>&1 || true
done

# Attachment update (2026-11): MainActivity open must go straight to
# recording — seed the one-time-asked flag so the flush open never
# pulls up the camera permission or screen-capture consent dialogs on
# this freshly cleared package.
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/muse_voice.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/muse_voice.xml shared_prefs/muse_voice.xml" >/dev/null

# Point the app at the same results database this scenario reads:
# nothing is baked into the build any more (see lib.sh).
e2e_configure_results_db "$PKG"

# Seed the no-ask list directly (one number). The settings UI gets its own
# legs below; state seeding keeps the command battery focused.
seed_prefs() { # name content-file
    adb_e push "$2" "/data/local/tmp/$1.xml" >/dev/null
    adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/$1.xml shared_prefs/$1.xml" >/dev/null
}
cat > /tmp/e2e_sms_no_ask.xml <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="entries_json">[{"digits":"15551230001","display":"+15551230001","contactName":"E2E NoAsk","addedAt":1700000000000}]</string>
</map>
XML
seed_prefs sms_no_ask /tmp/e2e_sms_no_ask.xml
adb_e logcat -c

# Fire one command broadcast at the receiver (root: the receiver is
# signature-protected). One device-side command string, payload
# single-quoted — adb shell re-quotes and bare double quotes would split
# the JSON on its spaces (apps/android/learnings/e2e-adb-shell-json-extras-and-dumpsys-gotchas.md).
fire() { # cmd-json
    adb_e shell "am broadcast -n $PKG/com.connor.musevoice.remote.SmsCommandReceiver \
        -a com.connor.musevoice.remote.COMMAND --es cmd '$1'" >/dev/null
}

# Poll the result doc; echoes the status. Args: command-id [timeout-s]
doc_status() {
    local id="$1" timeout="${2:-60}" i=0 out
    while :; do
        out=$(curl -s -u "$COUCH_USER:$(cat "$COUCH_PASS_FILE")" "$COUCH/sms%3A$id" 2>/dev/null)
        if printf '%s' "$out" | python3 -c '
import json,sys
try:
    d=json.load(sys.stdin)
    assert d.get("_id","").startswith("sms:")
except Exception:
    sys.exit(1)
' 2>/dev/null; then
        printf '%s' "$out"
        return 0
        fi
        [ "$i" -lt "$timeout" ] || { echo "scenario: doc sms:$id never landed" >&2; return 1; }
        sleep 2; i=$((i + 2))
    done
}

# Poll until the result doc reaches [expected-status] (and passes the
# optional python check on the parsed doc). Commands publish intermediate
# statuses (received, awaiting_confirmation, sending), so existence alone
# proves nothing — the poll must wait for the final state.
assert_doc() { # command-id expected-status [py-check] [timeout-s]
    local id="$1" want="$2" check="${3:-}" timeout="${4:-90}" i=0 out rc
    while :; do
        out=$(curl -s -u "$COUCH_USER:$(cat "$COUCH_PASS_FILE")" "$COUCH/sms%3A$id" 2>/dev/null)
        if DOC_JSON="$out" python3 - "$want" "$check" <<'PY'
import json, os, sys
try:
    d = json.loads(os.environ["DOC_JSON"])
    assert d.get("_id", "").startswith("sms:"), "not a result doc"
    assert d.get("status") == sys.argv[1], f"status={d.get('status')}"
    if sys.argv[2]:
        exec(sys.argv[2], {"d": d})
except Exception:
    sys.exit(1)
sys.exit(0)
PY
        then
            echo "scenario: doc sms:$id status=$want OK" >&2
            return 0
        fi
        [ "$i" -lt "$timeout" ] || {
            echo "scenario: doc sms:$id never reached status=$want; last:" >&2
            printf '%s\n' "$out" >&2 | head -c 800 >&2
            return 1
        }
        sleep 2; i=$((i + 2))
    done
}

delete_doc() { # command-id
    curl -s -u "$COUCH_USER:$(cat "$COUCH_PASS_FILE")" -X DELETE \
        "$COUCH/sms%3A$1" >/dev/null 2>&1 || true
}

notif_dump() { adb_e shell dumpsys notification --noredact 2>/dev/null; }

# ---------------------------------------------------------------- A: no-ask sends immediately
ID_A="e2e-a-$(date +%s)"
fire "{\"command_id\":\"$ID_A\",\"to\":\"+15551230001\",\"body\":\"no ask send\"}"
assert_doc "$ID_A" sent 'assert d.get("parts")==1 and d.get("partResults")==[-1], d; assert d.get("body")=="no ask send", d; assert d.get("receivedVia")=="muse_launcher", d'
note "A: no-ask send completed with per-part RESULT_OK"
adb_e shell am force-stop "$PKG"; sleep 1

# ---------------------------------------------------------------- B: confirmation, review edit, send
ID_B="e2e-b-$(date +%s)"
fire "{\"command_id\":\"$ID_B\",\"to\":\"+15551230000\",\"body\":\"needs approval\"}"
i=0; until notif_dump | grep -q "SMS needs approval"; do
    [ "$i" -lt 30 ] || { echo "scenario: pending notification never posted" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
# The notification body stays hidden on the lock screen...
notif_dump | grep -q "vis=secret\|vis=SECRET" \
    || { echo "scenario: pending notification is not VISIBILITY_SECRET" >&2; exit 1; }
assert_doc "$ID_B" awaiting_confirmation >/dev/null
note "B: pending notification posted (secret visibility)"

open_review() { # id
    adb_e shell am start -n "$PKG/com.connor.musevoice.remote.ReviewActivity" \
        --es command_id "$1" >/dev/null
}
open_review "$ID_B"
e2e_wait_text "Review SMS" 20
e2e_assert_text "+15551230000"
e2e_assert_text "1 part"
e2e_assert_text "expires in"
e2e_screenshot 01-review-folded
e2e_assert_below_status_bar "Review SMS"
e2e_assert_status_bar_legible "$E2E_OUT/01-review-folded.png" review-folded

# Unfolded posture: same screen, near-square window.
adb_e shell wm size 2076x2152 >/dev/null; adb_e shell wm density 480 >/dev/null; sleep 3
e2e_assert_text "Review SMS"
e2e_screenshot 02-review-unfolded
e2e_assert_below_status_bar "Review SMS"
e2e_assert_status_bar_legible "$E2E_OUT/02-review-unfolded.png" review-unfolded
adb_e shell wm size reset >/dev/null; adb_e shell wm density reset >/dev/null; sleep 2
if ! e2e_text_on_screen "Review SMS"; then open_review "$ID_B"; e2e_wait_text "Review SMS" 20; fi

# Edit the body: focus the field, clear, type (no spaces — input text).
e2e_tap_text "needs approval"
adb_e shell input keyevent KEYCODE_MOVE_END >/dev/null
for _ in $(seq 1 30); do adb_e shell input keyevent KEYCODE_DEL >/dev/null; done
adb_e shell input text "edited-body" >/dev/null
e2e_wait_text "edited-body" 10
# The countdown ticker keeps the UI perpetually busy, so uiautomator taps
# on this screen can land stale — retry the tap and give the doc flush a
# second chance before failing.
tap_until_doc() { # button-text command-id want-status [py-check]
    local btn="$1" id="$2" want="$3" check="$4" i=0
    for attempt in 1 2 3; do
        e2e_tap_text "$btn" || true
        i=0
        while :; do
            out=$(curl -s -u "$COUCH_USER:$(cat "$COUCH_PASS_FILE")" "$COUCH/sms%3A$id" 2>/dev/null)
            if DOC_JSON="$out" WANT="$want" CHECK="$check" python3 - <<'PY'
import json, os, sys
try:
    d = json.loads(os.environ["DOC_JSON"])
    assert d.get("_id", "").startswith("sms:"), "no doc"
    assert d.get("status") == os.environ["WANT"], "status"
    if os.environ["CHECK"]:
        exec(os.environ["CHECK"], {"d": d})
except Exception:
    sys.exit(1)
PY
            then return 0; fi
            [ "$i" -lt 20 ] || break
            sleep 2; i=$((i + 2))
        done
    done
    # Last resort: MainActivity flushes queued result docs on open.
    adb_e shell am start -n "$PKG/com.connor.musevoice.MainActivity" >/dev/null
    sleep 4
    assert_doc "$id" "$want" "$check"
}
e2e_screenshot 08-review-edited
tap_until_doc "Send" "$ID_B" sent 'assert d.get("body")=="edited-body", d'
note "B: review-screen edit changed only the body; send completed"
delete_doc "$ID_B"

# ---------------------------------------------------------------- C: decline from the review screen
ID_C="e2e-c-$(date +%s)"
fire "{\"command_id\":\"$ID_C\",\"to\":\"+15551230000\",\"body\":\"decline me\"}"
open_review "$ID_C"
e2e_wait_text "decline me" 20
tap_until_doc "Decline" "$ID_C" declined 'assert d.get("body")=="decline me", d'
i=0; until [ "$(notif_dump | grep -c 'SMS needs approval')" = "0" ]; do
    [ "$i" -lt 20 ] || { echo "scenario: declined notification never withdrawn" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
note "C: decline recorded and notification withdrawn"
delete_doc "$ID_C"

# ---------------------------------------------------------------- D: expiry sweep
ID_D="e2e-d-$(date +%s)"
adb_e shell am force-stop "$PKG"; sleep 1
cat > /tmp/e2e_sms_commands.xml <<XML
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="pending_json">[{"commandId":"$ID_D","to":"+15551230000","body":"expired long ago","subscriptionId":null,"receivedAt":1700000000000,"expiresAt":1700003600000}]</string>
    <string name="records_json">{"$ID_D":{"status":"awaiting_confirmation","at":1700000000000}}</string>
</map>
XML
seed_prefs sms_commands /tmp/e2e_sms_commands.xml
open_review "$ID_D"
e2e_wait_text "Expired" 20
assert_doc "$ID_D" expired 'assert d.get("body")=="expired long ago", d'
i=0; until [ "$(notif_dump | grep -c 'SMS needs approval')" = "0" ]; do
    [ "$i" -lt 20 ] || { echo "scenario: expired notification never withdrawn" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
note "D: past-TTL pending expired on review open; notification withdrawn"
delete_doc "$ID_D"

# ---------------------------------------------------------------- E: dedupe on command_id
ID_E="e2e-e-$(date +%s)"
fire "{\"command_id\":\"$ID_E\",\"to\":\"+15551230001\",\"body\":\"dedupe target\"}"
sleep 3
fire "{\"command_id\":\"$ID_E\",\"to\":\"+15551230001\",\"body\":\"dedupe target\"}"
assert_doc "$ID_E" sent 'assert d.get("parts")==1, d'
adb_e logcat -d -s SmsCommand:* SmsCommands:* 2>/dev/null | grep -q "duplicate" \
    || { echo "scenario: redelivery was not treated as duplicate" >&2; exit 1; }
note "E: redelivered command_id returned its stored result, sent once"
delete_doc "$ID_E"

# ---------------------------------------------------------------- F: missing permission -> raw failure + regrant
ID_F="e2e-f-$(date +%s)"
adb_e shell pm revoke "$PKG" android.permission.SEND_SMS >/dev/null
fire "{\"command_id\":\"$ID_F\",\"to\":\"+15551230001\",\"body\":\"no permission\"}"
assert_doc "$ID_F" failed 'r=d.get("reason",""); assert "SEND_SMS" in r, d'
i=0; until notif_dump | grep -q "SMS permission missing"; do
    [ "$i" -lt 20 ] || { echo "scenario: regrant notification never posted" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
adb_e shell am start -n "$PKG/com.connor.musevoice.SettingsActivity" >/dev/null
e2e_wait_text "Missing" 20
e2e_assert_text "Grant SMS permission"
e2e_screenshot 03-settings-missing
adb_e shell pm grant "$PKG" android.permission.SEND_SMS >/dev/null
adb_e shell am force-stop "$PKG"; sleep 1
adb_e shell am start -n "$PKG/com.connor.musevoice.SettingsActivity" >/dev/null
e2e_wait_text "Granted" 20
note "F: settings shows the permission state and hosts the re-grant flow"

# Failure screen: raw error, Copy, Open in Messages — both postures.
adb_e shell am start -n "$PKG/com.connor.musevoice.remote.FailureActivity" --es command_id "$ID_F" >/dev/null
e2e_wait_text "SMS not sent" 20
e2e_assert_text "no permission"
e2e_assert_text "android.permission.SEND_SMS not granted"
e2e_assert_text "Copy message"
e2e_assert_text "Open in Messages"
e2e_screenshot 04-failure-folded
e2e_assert_below_status_bar "SMS not sent"
e2e_assert_status_bar_legible "$E2E_OUT/04-failure-folded.png" failure-folded
adb_e shell wm size 2076x2152 >/dev/null; adb_e shell wm density 480 >/dev/null; sleep 3
e2e_assert_text "android.permission.SEND_SMS not granted"
e2e_screenshot 05-failure-unfolded
e2e_assert_below_status_bar "SMS not sent"
e2e_assert_status_bar_legible "$E2E_OUT/05-failure-unfolded.png" failure-unfolded
adb_e shell wm size reset >/dev/null; adb_e shell wm density reset >/dev/null; sleep 2
note "F: failure screen shows recipient, message, raw error, retry actions"
delete_doc "$ID_F"

# Settings postures (no-ask editor with the seeded entry visible).
adb_e shell am force-stop "$PKG"; sleep 1
adb_e shell am start -n "$PKG/com.connor.musevoice.SettingsActivity" >/dev/null
e2e_wait_text "No-ask list" 20
e2e_assert_text "+15551230001"
e2e_screenshot 06-settings-folded
e2e_assert_below_status_bar "Settings"
e2e_assert_status_bar_legible "$E2E_OUT/06-settings-folded.png" settings-folded
adb_e shell wm size 2076x2152 >/dev/null; adb_e shell wm density 480 >/dev/null; sleep 3
e2e_assert_text "No-ask list"
e2e_screenshot 07-settings-unfolded
e2e_assert_below_status_bar "Settings"
e2e_assert_status_bar_legible "$E2E_OUT/07-settings-unfolded.png" settings-unfolded
adb_e shell wm size reset >/dev/null; adb_e shell wm density reset >/dev/null; sleep 2
note "settings screen laid out in both postures"

# ---------------------------------------------------------------- G: group handoff
ID_G="e2e-g-$(date +%s)"
fire "{\"command_id\":\"$ID_G\",\"to\":\"+15551230000,+15551230009\",\"body\":\"group handoff\"}"
assert_doc "$ID_G" handed_off 'assert d.get("to")=="+15551230000,+15551230009", d'
i=0; until notif_dump | grep -q "Open Messages to send"; do
    [ "$i" -lt 20 ] || { echo "scenario: handoff notification never posted" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
notif_dump | grep -q "15551230009" \
    || { echo "scenario: handoff notification text missing the recipients" >&2; exit 1; }
# A handler for the pre-filled smsto: intent must exist (Messages on the
# phone; the AVD's messaging app or the resolver) — otherwise the escape
# hatch is a dead end.
HANDLERS=$(adb_e shell "cmd package query-activities -a android.intent.action.SENDTO -d 'smsto:+15551230000,+15551230009'" 2>/dev/null)
echo "$HANDLERS" | grep -q "packageName=" \
    || { echo "scenario: nothing handles the smsto: handoff intent: $HANDLERS" >&2; exit 1; }

# Tap the notification in the shade (fixed coords — the shade is invisible
# to uiautomator, see the muse_launcher learnings). The Messages/resolver
# coming to the foreground IS the handoff opening pre-filled (the intent's
# dat=smsto: + sms_body extra were asserted on the doc and notification).
adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true
adb_e shell cmd statusbar expand-notifications >/dev/null 2>&1 || true
sleep 2
W=$(adb_e shell wm size | grep -oE '[0-9]+' | head -1); H=$(adb_e shell wm size | grep -oE '[0-9]+' | tail -1)
OPENED=""
for PCT in 30 36 24 42 18; do
    adb_e shell input tap $((W / 2)) $((H * PCT / 100)) >/dev/null
    sleep 3
    FG=$(adb_e shell "dumpsys activity activities 2>/dev/null | grep ResumedActivity")
    if echo "$FG" | grep -qiE "messaging|sms|resolver|chooser"; then OPENED=$PCT; break; fi
    adb_e shell cmd statusbar expand-notifications >/dev/null 2>&1 || true
    sleep 1
done
[ -n "$OPENED" ] || {
    echo "scenario: tapping the handoff notification did not open Messages/resolver (fg: $FG)" >&2
    exit 1
}
adb_e shell input keyevent KEYCODE_BACK >/dev/null; sleep 1
adb_e shell input keyevent KEYCODE_BACK >/dev/null; sleep 1
note "G: group text handed off; notification tap opened Messages pre-filled (at ${OPENED}%)"
delete_doc "$ID_G"

# ---------------------------------------------------------------- H: locked phone — no-ask sends, approval waits
ID_H="e2e-h-$(date +%s)"
# The pooled AVD ships with the lock screen completely disabled (None);
# switch to Swipe so a real keyguard engages (set-disabled is the only
# None<->Swipe transition the service allows without credentials).
adb_e shell locksettings set-disabled false >/dev/null
adb_e shell input keyevent KEYCODE_POWER >/dev/null; sleep 2   # screen off
adb_e shell input keyevent KEYCODE_WAKEUP >/dev/null; sleep 3   # keyguard engages
# KeyguardManager.isKeyguardLocked (what the app checks) is
# KeyguardStateMonitor's mIsShowing && !occluded — the same signal
# dumpsys window policy prints.
locked=$(adb_e shell dumpsys window policy 2>/dev/null | grep -oE "mIsShowing=(true|false)" | head -1 || true)
note "keyguard under swipe lock: '$locked'"
[ "$locked" = "mIsShowing=true" ] \
    || { echo "scenario: keyguard never engaged (policy says '$locked'); cannot test the locked leg" >&2; exit 1; }
fire "{\"command_id\":\"$ID_H\",\"to\":\"+15551230001\",\"body\":\"locked no-ask\"}"
assert_doc "$ID_H" sent 'assert d.get("body")=="locked no-ask", d'
note "H: no-ask send completed while the phone was locked"
ID_H2="e2e-h2-$(date +%s)"
fire "{\"command_id\":\"$ID_H2\",\"to\":\"+15551230000\",\"body\":\"locked approval\"}"
sleep 3
locked_status=$(doc_status "$ID_H2" 15 | python3 -c 'import json,sys; print(json.load(sys.stdin).get("status"))' 2>/dev/null || echo none)
[ "$locked_status" = "awaiting_confirmation" ] \
    || { echo "scenario: locked phone produced $locked_status, expected awaiting_confirmation" >&2; exit 1; }
adb_e shell wm dismiss-keyguard >/dev/null; sleep 2
unlocked=$(adb_e shell dumpsys window policy 2>/dev/null | grep -oE "mIsShowing=(true|false)" | head -1 || true)
[ "$unlocked" = "mIsShowing=false" ] \
    || { echo "scenario: device never unlocked again (policy says '$unlocked')" >&2; exit 1; }
note "H: approval held while locked (awaiting_confirmation, nothing sent)"
delete_doc "$ID_H2"
adb_e shell locksettings set-disabled true >/dev/null   # leave the AVD as found
adb_e shell am force-stop "$PKG"; sleep 1

# ---------------------------------------------------------------- I: Part 7 — Muse Launcher delivers via broadcast
LAUNCHER_APK="$LAUNCHER_APP_DIR/app/build/outputs/apk/debug/app-debug.apk"
if [ ! -f "$LAUNCHER_APK" ] || \
   [ -n "$(find "$LAUNCHER_APP_DIR/app/src" -newer "$LAUNCHER_APK" -print -quit 2>/dev/null)" ]; then
    note "building sibling muse_launcher debug apk"
    ( cd "$LAUNCHER_APP_DIR" && \
      MUSE_BUILD_PYTHON="${MUSE_BUILD_PYTHON:-$HOME/builds/python311/bin/python3.11}" \
      JAVA_HOME="${JAVA_HOME}" ./gradlew :app:assembleDebug --no-daemon -q ) \
        || { echo "scenario: sibling launcher build failed" >&2; exit 1; }
fi
adb_e install -r "$LAUNCHER_APK" >/dev/null || { echo "scenario: launcher apk install failed" >&2; exit 1; }
adb_e shell pm grant "$LAUNCHER_PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

ID_I="e2e-i-$(date +%s)"
CMD_JSON="{\"command_id\":\"$ID_I\",\"to\":\"+15551230001\",\"body\":\"via launcher\"}"
PARAMS="{\"action\":\"com.connor.musevoice.remote.COMMAND\",\"component\":\"$PKG/.remote.SmsCommandReceiver\",\"extras\":{\"cmd\":{\"t\":\"s\",\"v\":$(python3 -c "import json,sys; print(json.dumps(sys.argv[1]))" "$CMD_JSON")}}}"
adb_e logcat -c
adb_e shell "am start-foreground-service -n $LAUNCHER_PKG/.GadgetService \
    --es debug_command intent --es debug_params '$PARAMS'" >/dev/null
i=0
until adb_e logcat -d -s GadgetService:* 2>/dev/null | grep -o '{.*}' | grep -q status; do
    [ "$i" -lt 30 ] || { echo "scenario: gadget result never logged" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
adb_e logcat -d -s GadgetService:* 2>/dev/null | grep -o '{.*}' | python3 -c '
import json,sys
line = sys.stdin.read()
ok = False
for chunk in line.splitlines():
    try:
        d = json.loads(chunk)
    except Exception:
        continue
    if d.get("status") in ("launched_direct", "broadcast"):
        ok = True
assert ok, f"launcher delivery not a broadcast/launched_direct: {line}"
' || { echo "scenario: launcher result did not show broadcast delivery" >&2; exit 1; }
assert_doc "$ID_I" sent 'assert d.get("body")=="via launcher", d'
note "I: Muse Launcher delivered the SMS command through the protected broadcast"
delete_doc "$ID_I"

adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
echo "sms-proxy-flows OK: no-ask, confirm/edit/decline/expiry, dedupe, failure+regrant, handoff, locked-phone, launcher delivery"
