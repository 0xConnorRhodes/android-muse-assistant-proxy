#!/usr/bin/env bash
# muse_voice calendar proxy: the calendar_add remote-command battery (Muse
# Assistant Proxy).
#
# Fires REAL broadcasts at the exported SmsCommandReceiver (adb root, the
# sms-proxy-flows pattern) with action=calendar_add command JSON and asserts
# every path through the assistant-results result documents (doc ids
# cal:<command-id>) and the calendar provider itself:
#
#   A  insert: a work-shaped calendar (account user@example.com)
#      is seeded straight into the provider (root), the command inserts the
#      event + attendee rows, cal:<id> doc says inserted with the provider
#      eventId, and the event row is verified via content query
#   B  dedupe: a redelivered command_id never inserts a second event
#   C  calendar_not_found: an unknown account inserts nothing
#   D  permission_missing: calendar permissions revoked -> doc says so,
#      nothing inserted; re-grant afterwards
#   E  settings screen shows the Calendar permission section (screenshot
#      for the layout pass)
#
# HARD RULE (standing test rule): attendees are EMPTY or Connor-only. No
# invitation email may reach any other person from any test leg.
#
# Needs on the build host:
#   MUSE_PROXY_E2E_COUCH_PASS_FILE  file with the CouchDB admin password
#   (default /tmp/couch-pass; also used for doc cleanup).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
COUCH="https://db.example.com/assistant-results"
COUCH_PASS_FILE="${MUSE_PROXY_E2E_COUCH_PASS_FILE:-/tmp/couch-pass}"
[ -f "$COUCH_PASS_FILE" ] || { echo "missing couch pass file $COUCH_PASS_FILE"; exit 1; }
WORK_ACCOUNT="user@example.com"
note() { echo "scenario: $*" >&2; }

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

# First-open must go straight to recording (the sms-proxy-flows seed).
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/muse_voice.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/muse_voice.xml shared_prefs/muse_voice.xml" >/dev/null

# Seed the work-shaped calendar directly into the provider (root). The
# pooled AVD has no signed-in accounts, so the sync adapter that would
# normally create it is simulated by this row — inserting as a sync
# adapter is the only way account_name is writable.
adb_e shell "content insert --uri 'content://com.android.calendar/calendars?caller_is_syncadapter=true&account_name=$WORK_ACCOUNT&account_type=com.google' \
    --bind account_name:s:$WORK_ACCOUNT \
    --bind account_type:s:com.google \
    --bind name:s:$WORK_ACCOUNT \
    --bind calendar_displayName:s:$WORK_ACCOUNT \
    --bind ownerAccount:s:$WORK_ACCOUNT \
    --bind calendar_access_level:i:700 \
    --bind sync_events:i:1 \
    --bind visible:i:1 \
    --bind isPrimary:i:1 \
    --bind calendar_timezone:s:America/Chicago" >/dev/null
CAL_ROW=$(adb_e shell content query --uri content://com.android.calendar/calendars \
    | grep -c "$WORK_ACCOUNT" || true)
[ "$CAL_ROW" -ge 1 ] || { echo "scenario: seeded calendar row missing" >&2; exit 1; }

adb_e logcat -c

# Fire one calendar_add command broadcast at the receiver (root). One
# device-side command string, payload single-quoted (the e2e-adb-shell-json
# learning: bare double quotes would split the JSON on its spaces).
fire() { # cmd-json
    adb_e shell "am broadcast -n $PKG/com.connor.musevoice.remote.SmsCommandReceiver \
        -a com.connor.musevoice.remote.COMMAND --es cmd '$1'" >/dev/null
}

# Poll the cal:<id> result doc until it reaches [expected-status] and passes
# the optional python check (the sms-proxy-flows assert_doc, cal: prefix).
assert_doc() { # command-id expected-status [py-check] [timeout-s]
    local id="$1" want="$2" check="${3:-}" timeout="${4:-90}" i=0 out
    while :; do
        out=$(curl -s -u "connor:$(cat "$COUCH_PASS_FILE")" "$COUCH/cal%3A$id" 2>/dev/null)
        if DOC_JSON="$out" python3 - "$want" "$check" <<'PY'
import json, os, sys
try:
    d = json.loads(os.environ["DOC_JSON"])
    assert d.get("_id", "").startswith("cal:"), "not a cal result doc"
    assert d.get("status") == sys.argv[1], f"status={d.get('status')}"
    if sys.argv[2]:
        exec(sys.argv[2], {"d": d})
except Exception:
    sys.exit(1)
sys.exit(0)
PY
        then
            echo "scenario: doc cal:$id status=$want OK" >&2
            return 0
        fi
        [ "$i" -lt "$timeout" ] || {
            echo "scenario: doc cal:$id never reached status=$want; last:" >&2
            printf '%s\n' "$out" >&2 | head -c 800 >&2
            return 1
        }
        sleep 2; i=$((i + 2))
    done
}

delete_doc() { # command-id
    curl -s -u "connor:$(cat "$COUCH_PASS_FILE")" -X DELETE \
        "$COUCH/cal%3A$1" >/dev/null 2>&1 || true
}

# Full-row queries: recent Android `content` builds do not split comma
# projections, and grep owns the assertion anyway. `|| true` keeps
# grep's no-match exit out of set -e (the count is still printed).
events_with_title() { # title -> row count in the provider
    adb_e shell content query --uri content://com.android.calendar/events \
        | grep -cF "$1" || true
}

# ---------------------------------------------------------------- A: insert
ID_A="cal-e2e-a-$(date +%s)"
CMD_A="{\"command_id\":\"$ID_A\",\"action\":\"calendar_add\",\"account\":\"$WORK_ACCOUNT\",\"title\":\"E2E proxy insert A\",\"start\":\"2027-01-15T09:30:00\",\"end\":\"2027-01-15T10:00:00\",\"timezone\":\"America/Chicago\",\"location\":\"D11\",\"description\":\"e2e leg A\",\"attendees\":[{\"name\":\"Connor Rhodes\",\"email\":\"$WORK_ACCOUNT\"}]}"
fire "$CMD_A"
assert_doc "$ID_A" inserted 'assert d.get("account")=="'"$WORK_ACCOUNT"'", d; assert d.get("attendeeCount")==1, d; assert d.get("eventId") is not None, d; assert d.get("timezone")=="America/Chicago", d'
[ "$(events_with_title "E2E proxy insert A")" -ge 1 ] \
    || { echo "scenario: event row not in provider" >&2; exit 1; }
# The attendee row: Connor only.
ATT=$(adb_e shell content query --uri content://com.android.calendar/attendees \
    | grep -c "$WORK_ACCOUNT" || true)
[ "$ATT" -ge 1 ] || { echo "scenario: attendee row not in provider" >&2; exit 1; }
note "A: event + Connor-only attendee inserted, doc inserted with eventId"
delete_doc "$ID_A"

# ---------------------------------------------------------------- B: dedupe
ID_B="cal-e2e-b-$(date +%s)"
CMD_B="{\"command_id\":\"$ID_B\",\"action\":\"calendar_add\",\"account\":\"$WORK_ACCOUNT\",\"title\":\"E2E proxy dedupe B\",\"start\":1799104200000,\"end\":1799106000000,\"attendees\":[]}"
fire "$CMD_B"
assert_doc "$ID_B" inserted 'assert d.get("eventId") is not None, d'
BEFORE=$(events_with_title "E2E proxy dedupe B")
fire "$CMD_B"
assert_doc "$ID_B" inserted >/dev/null
sleep 3
AFTER=$(events_with_title "E2E proxy dedupe B")
[ "$BEFORE" = "$AFTER" ] || { echo "scenario: redelivery inserted a second event ($BEFORE -> $AFTER)" >&2; exit 1; }
note "B: redelivered command_id did not insert twice ($BEFORE event row)"
delete_doc "$ID_B"

# ---------------------------------------------------------------- C: calendar_not_found
ID_C="cal-e2e-c-$(date +%s)"
CMD_C="{\"command_id\":\"$ID_C\",\"action\":\"calendar_add\",\"account\":\"nobody@example.com\",\"title\":\"E2E should not exist C\",\"start\":\"2027-01-15T09:30:00\",\"end\":\"2027-01-15T10:00:00\"}"
fire "$CMD_C"
assert_doc "$ID_C" calendar_not_found 'assert "nobody@example.com" in d.get("reason",""), d'
[ "$(events_with_title "E2E should not exist C")" = "0" ] \
    || { echo "scenario: unknown account inserted anyway" >&2; exit 1; }
note "C: unknown account -> calendar_not_found, no insert"
delete_doc "$ID_C"

# ---------------------------------------------------------------- D: permission_missing
adb_e shell pm revoke "$PKG" android.permission.READ_CALENDAR >/dev/null
adb_e shell pm revoke "$PKG" android.permission.WRITE_CALENDAR >/dev/null
ID_D="cal-e2e-d-$(date +%s)"
CMD_D="{\"command_id\":\"$ID_D\",\"action\":\"calendar_add\",\"account\":\"$WORK_ACCOUNT\",\"title\":\"E2E no permission D\",\"start\":\"2027-01-15T09:30:00\",\"end\":\"2027-01-15T10:00:00\"}"
fire "$CMD_D"
assert_doc "$ID_D" permission_missing 'assert "WRITE_CALENDAR" in d.get("reason",""), d'
[ "$(events_with_title "E2E no permission D")" = "0" ] \
    || { echo "scenario: insert happened without permission" >&2; exit 1; }
adb_e shell pm grant "$PKG" android.permission.READ_CALENDAR >/dev/null
adb_e shell pm grant "$PKG" android.permission.WRITE_CALENDAR >/dev/null
note "D: revoked permissions -> permission_missing, nothing inserted, re-granted"
delete_doc "$ID_D"

# ---------------------------------------------------------------- E: settings screen
adb_e shell am force-stop "$PKG" >/dev/null; sleep 1
adb_e shell am start -n "$PKG/.SettingsActivity" >/dev/null
e2e_wait_text "Calendar permission" 20
e2e_assert_text "Granted — remote commands can add events."
e2e_screenshot 01-settings-calendar
e2e_assert_below_status_bar "Calendar permission"
e2e_assert_status_bar_legible "$E2E_OUT/01-settings-calendar.png" settings-calendar
note "E: settings shows the Calendar permission section"

adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
echo "calendar-add OK: insert+attendee, dedupe, calendar_not_found, permission_missing, settings section"
