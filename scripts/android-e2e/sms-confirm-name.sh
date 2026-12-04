#!/usr/bin/env bash
# muse_voice SMS proxy: the confirmation prompt names the recipient.
#
# A number that is not on the no-ask list holds for confirmation.
# The prompt Connor approves must say WHO the text goes to, not just
# the number: this scenario seeds a real contact for the target
# number in the emulator Contacts provider, fires a confirmation
# command, and asserts the contact name shows next to the number
# in BOTH pre-send surfaces: the pending notification text and
# the review screen recipient line. It then declines from the
# review screen so nothing sends.
#
# Needs on the build host:
#   MUSE_PROXY_E2E_COUCH_PASS_FILE  file with the CouchDB admin password
#   (default /tmp/couch-pass).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
COUCH="https://db.example.com/assistant-results"
COUCH_PASS_FILE="${MUSE_PROXY_E2E_COUCH_PASS_FILE:-/tmp/couch-pass}"
[ -f "$COUCH_PASS_FILE" ] || { echo "missing couch pass file $COUCH_PASS_FILE"; exit 1; }
note() { echo "scenario: $*" >&2; }
TARGET="+15551230000"
CNAME="E2E Alex Example"

# ---------------------------------------------------------------- setup
adb_e root >/dev/null 2>&1; sleep 2
adb_e shell settings put system screen_off_timeout 6000000 >/dev/null
adb_e shell svc power stayon true >/dev/null
adb_e shell input keyevent KEYCODE_WAKEUP >/dev/null
adb_e shell wm dismiss-keyguard >/dev/null

adb_e shell pm clear "$PKG" >/dev/null
for p in SEND_SMS POST_NOTIFICATIONS READ_CONTACTS READ_PHONE_STATE RECORD_AUDIO CAMERA \
         READ_CALENDAR WRITE_CALENDAR; do
    adb_e shell pm grant "$PKG" "android.permission.$p" >/dev/null 2>&1 || true
done

# Seed the one-time-asked flag so opening the app never pulls up
# permission or consent dialogs (same seed as sms-proxy-flows).
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/muse_voice.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/muse_voice.xml shared_prefs/muse_voice.xml" >/dev/null

# ------------------------------------------------------- seed the contact
# A device-local raw contact whose only phone is the target number.
adb_e shell content insert --uri content://com.android.contacts/raw_contacts \
    --bind account_type:s: --bind account_name:s: >/dev/null
RID="$(adb_e shell content query --uri content://com.android.contacts/raw_contacts --projection _id \
    | grep -oE "[0-9]+" | sort -n | tail -1)"
[ -n "$RID" ] || { echo "scenario: raw contact insert failed" >&2; exit 1; }
adb_e shell content insert --uri content://com.android.contacts/data \
    --bind raw_contact_id:i:"$RID" --bind mimetype:s:vnd.android.cursor.item/name \
    --bind "data1:s:$CNAME" >/dev/null
adb_e shell content insert --uri content://com.android.contacts/data \
    --bind raw_contact_id:i:"$RID" --bind mimetype:s:vnd.android.cursor.item/phone_v2 \
    --bind "data1:s:$TARGET" --bind data2:i:2 >/dev/null
echo "DEBUG raw_contacts:" >&2; adb_e shell content query --uri content://com.android.contacts/raw_contacts --projection _id >&2; echo "DEBUG data:" >&2; adb_e shell content query --uri content://com.android.contacts/data --projection raw_contact_id,mimetype,data1 >&2; echo "DEBUG lookup:" >&2; adb_e shell content query --uri "content://com.android.contacts/phone_lookup/$TARGET" --projection display_name >&2
i=0; until adb_e shell content query --uri "content://com.android.contacts/phone_lookup/$TARGET" \
        --projection display_name | grep -q "$CNAME"; do
    [ "$i" -lt 15 ] || { echo "scenario: phone lookup never returned the seeded contact" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
note "contact seeded: $CNAME $TARGET (raw contact $RID)"

# ---------------------------------------------------------------- helpers
fire() { # cmd-json
    adb_e shell "am broadcast -n $PKG/com.connor.musevoice.remote.SmsCommandReceiver \
        -a com.connor.musevoice.remote.COMMAND --es cmd '$1'" >/dev/null
}

assert_doc() { # command-id expected-status [timeout-s]
    local id="$1" want="$2" timeout="${3:-90}" i=0 out
    while :; do
        out=$(curl -s -u "connor:$(cat "$COUCH_PASS_FILE")" "$COUCH/sms%3A$id" 2>/dev/null)
        if DOC_JSON="$out" python3 - "$want" <<'PY'
import json, os, sys
try:
    d = json.loads(os.environ["DOC_JSON"])
    assert d.get("_id", "").startswith("sms:"), "not a result doc"
    assert d.get("status") == sys.argv[1], "status=" + str(d.get("status"))
except Exception:
    sys.exit(1)
sys.exit(0)
PY
        then
            echo "scenario: doc sms:$id status=$want OK" >&2
            return 0
        fi
        [ "$i" -lt "$timeout" ] || { echo "scenario: doc sms:$id never reached $want" >&2; return 1; }
        sleep 2; i=$((i + 2))
    done
}

delete_doc() { # command-id
    curl -s -u "connor:$(cat "$COUCH_PASS_FILE")" -X DELETE \
        "$COUCH/sms%3A$1" >/dev/null 2>&1 || true
}

notif_dump() { adb_e shell dumpsys notification --noredact 2>/dev/null; }

# ------------------------------------------------------------- the exercise
ID="e2e-name-$(date +%s)"
fire "{\"command_id\":\"$ID\",\"to\":\"$TARGET\",\"body\":\"confirm name check\"}"
i=0; until notif_dump | grep -q "SMS needs approval"; do
    [ "$i" -lt 30 ] || { echo "scenario: pending notification never posted" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
assert_doc "$ID" awaiting_confirmation >/dev/null

# Surface 1: the pending notification text names the recipient.
notif_dump | grep -qF "$CNAME ($TARGET): confirm name check" \
    || { echo "scenario: notification text lacks the contact name" >&2; notif_dump | grep -F "confirm name check" >&2; exit 1; }
note "notification shows: $CNAME ($TARGET): confirm name check"

# Surface 2: the review screen recipient line names the recipient.
adb_e shell am start -n "$PKG/com.connor.musevoice.remote.ReviewActivity" \
    --es command_id "$ID" >/dev/null
e2e_wait_text "Review SMS" 20
e2e_assert_text "$CNAME ($TARGET)"
e2e_screenshot 01-confirm-name-review
e2e_assert_below_status_bar "Review SMS"
e2e_assert_status_bar_legible "$E2E_OUT/01-confirm-name-review.png" confirm-name-review
note "review screen shows recipient: $CNAME ($TARGET)"

# Clean up: decline from the review screen; nothing sends.
e2e_tap_text "Decline"
assert_doc "$ID" declined
delete_doc "$ID"
note "declined from the review screen; nothing sent"
