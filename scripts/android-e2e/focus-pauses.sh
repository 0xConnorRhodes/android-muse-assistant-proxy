#!/usr/bin/env bash
# muse_voice audio-focus flow: while recording, Muse Voice holds
# AUDIOFOCUS_GAIN_TRANSIENT (transient, NON-ducking) so whatever is
# playing pauses, and abandoned focus on every end path resumes it.
#
# The pooled AVD has no podcast app installed, so the "other media" is
# Chrome playing a looping self-contained tone page (a data:URL wav +
# PLAY button — no network, user-gesture autoplay). The scenario plays
# it, records, and asserts:
#   - recording start: Muse Voice logs the granted focus request, the
#     system focus stack shows com.connor.musevoice, Chrome's media
#     player flips started -> paused (paused, not ducked away);
#   - tap to stop and send: Chrome flips back to started;
#   - back gesture discard: Chrome flips back to started again.
#
# On a fold AVD the whole thing runs unfolded AND then folded (the
# amendment wants both postures). On a phone AVD it runs once.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
# Later-launch semantics for the 2026-11 attachment update: seed the
# one-time-asked flag (while the app is dead) so no consent dialog
# blocks the recording screen on a fresh AVD.
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null 2>&1 || true
# This run's send-ending cycles upload real clips: the marker makes
# /wear/voice route them to the syslog chat, never Connor's main chat.
# Off again in cleanup_http (EXIT).
e2e_test_sends_on "$PKG"

launch_muse() { # TAG — launch to the recording screen
    adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
    adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg'" >/dev/null 2>&1 || true
    e2e_launch "$PKG/.MainActivity"
    for i in $(seq 1 20); do
        if e2e_text_on_screen "Recording"; then break; fi
        if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
        sleep 1
    done
    e2e_assert_text "Recording"
}

# Chrome's tone player, in dumpsys audio's players section. Chromium
# creates NO media session for a plain <audio> element, so the signal
# is the AudioPlaybackConfiguration line carrying the fixture's
# sampleRate fingerprint (8000 Hz): its state flips started <-> paused.
chrome_state() {
    adb_e shell dumpsys audio 2>/dev/null |
        grep -E 'AudioPlaybackConfiguration.*state:(started|paused|idle|stopped).*sampleRate[:=]8000' |
        grep -oE 'state:(started|paused|idle|stopped)' | tail -1
}

wait_chrome() { # WANT_REGEX(started|paused|stopped...) [TIMEOUT]
    # Chromium reports its <audio> player as "stopped" on a transient
    # loss and often RELEASES it outright (the AudioPlaybackConfiguration
    # line disappears — empty chrome_state), re-registering "started" on
    # regain. Halt checks therefore match 'paused|stopped|^$'.
    local want="$1" timeout="${2:-12}" waited=0 got
    while true; do
        got="$(chrome_state)"
        if [[ "$got" =~ $want ]]; then
            echo "chrome tone player: ${got:-released}"; return 0
        fi
        if [ "$waited" -ge "$timeout" ]; then
            echo "e2e: FAIL — chrome tone player never became $want (last: '$got')" >&2
            adb_e shell dumpsys audio 2>/dev/null | grep -E 'AudioPlaybackConfiguration.*sampleRate[:=]8000' | tail -3 >&2
            adb_e shell dumpsys audio 2>/dev/null | grep -iE "focus|com.android.chrome" | tail -10 >&2
            return 1
        fi
        sleep 1; waited=$((waited + 1))
    done
}

assert_muse_holds_focus() {
    # The focus stack must hold Muse Voice with a transient NON-ducking
    # gain, and Chrome's focus delegate must have been notified of the
    # loss (that notification is what makes it pause).
    local mine theirs
    mine="$(adb_e shell dumpsys audio 2>/dev/null | grep -i musevoice || true)"
    case "$mine" in
        *GAIN_TRANSIENT*) echo "e2e: focus stack: $mine" ;;
        *)
            echo "e2e: FAIL — musevoice not in the focus stack with GAIN_TRANSIENT (got: '$mine')" >&2
            exit 1
            ;;
    esac
    theirs="$(adb_e shell dumpsys audio 2>/dev/null | grep -i "com.android.chrome" | grep -i "loss" | grep -v "loss: none" || true)"
    if [ -z "$theirs" ]; then
        echo "e2e: FAIL — chrome's focus delegate shows no notified loss while recording" >&2
        adb_e shell dumpsys audio 2>/dev/null | grep -iE "focus stack|com.android.chrome" | tail -6 >&2
        exit 1
    fi
    echo "e2e: chrome focus delegate notified: $(echo "$theirs" | head -1 | tr -s ' ' | cut -c1-160)"
}

# --- fixture: looping tone page, served over http on the build machine.
# Chrome on this image refuses file:// VIEW intents outright, but the
# emulator reaches the host's loopback as 10.0.2.2, so a throwaway
# python http.server serves the page (killed at scenario end).
FIXDIR="$(mktemp -d /tmp/focus_tone.XXXX.d)"
FIXPORT=$((18000 + RANDOM % 2000))
python3 - "$FIXDIR/focus_tone.html" <<'PYEOF'
import base64, math, struct, sys, wave

path = sys.argv[1]
rate = 8000
samples = b"".join(
    struct.pack("<h", int(12000 * math.sin(2 * math.pi * 440 * i / rate)))
    for i in range(rate)
)
with wave.open("/tmp/focus_tone.wav", "wb") as w:
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(rate)
    w.writeframes(samples)
b64 = base64.b64encode(open("/tmp/focus_tone.wav", "rb").read()).decode()
html = f"""<!doctype html><html><body style="background:#111;color:#eee">
<button id="b" onclick="go()" style="position:fixed;top:50%;left:50%;transform:translate(-50%,-50%);
width:80vw;height:50vh;font-size:12vw">PLAY</button>
<script>
const a = new Audio('data:audio/wav;base64,{b64}');
a.loop = true;
function go() {{ a.play(); }}
</script></body></html>"""
open(path, "w").write(html)
PYEOF
python3 -m http.server "$FIXPORT" --bind 127.0.0.1 --directory "$FIXDIR" >/dev/null 2>&1 &
HTTP_PID=$!
cleanup_http() {
    e2e_test_sends_off "$PKG"
    kill "$HTTP_PID" 2>/dev/null || true; rm -rf "$FIXDIR"
}
trap cleanup_http EXIT
for i in $(seq 1 10); do curl -sf "http://127.0.0.1:$FIXPORT/focus_tone.html" >/dev/null && break; sleep 0.5; done
curl -sf "http://127.0.0.1:$FIXPORT/focus_tone.html" >/dev/null || {
    echo "e2e: FAIL — fixture http server never came up on :$FIXPORT" >&2
    exit 1
}
FIXURL="http://10.0.2.2:$FIXPORT/focus_tone.html"

# --- Chrome: first-run experience on a pristine AVD, then the page ----
# Chrome web content does not appear in uiautomator dumps, so the page
# being open is checked via the omnibox (which does appear) and the
# PLAY button is tapped at a fixed offset from the screen center (the
# button is 80vw x 50vh, centered).
tap_play() {
    local dims w h
    dims="$(adb_e shell wm size | grep -oE '[0-9]+x[0-9]+')"
    w="${dims%%x*}"; h="${dims##*x}"
    adb_e shell input tap $((w / 2)) $((h / 2 + 80)) >/dev/null
}

adb_e shell am start -a android.intent.action.VIEW -d "$FIXURL" \
    -t "text/html" >/dev/null 2>&1 || true
for i in $(seq 1 40); do
    # Chrome cold start under swiftshader can ANR; dismiss with Wait
    # (the dialog blocks every dump until answered).
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    for t in "Accept & continue" "Use without an account" "Continue" "No thanks" "Got it" "Next" "Done" "OK"; do
        if e2e_text_on_screen "$t"; then e2e_tap_text "$t" || true; fi
    done
    if e2e_text_on_screen "$FIXPORT"; then break; fi
    if [ "$i" -gt 10 ]; then
        adb_e shell am start -a android.intent.action.VIEW -d "$FIXURL" \
            -t "text/html" >/dev/null 2>&1 || true
    fi
    sleep 1
done
e2e_wait_text "$FIXPORT" 15
e2e_screenshot 00-before-tap
# Tap PLAY (retries: the first tap can land during a load animation).
started=0
for i in 1 2 3; do
    tap_play
    if wait_chrome 'started' 6; then started=1; break; fi
    adb_e shell dumpsys window 2>/dev/null | grep mCurrentFocus >&2
done
[ "$started" = "1" ] || {
    echo "e2e: FAIL — tone never started after 3 taps" >&2
    exit 1
}
e2e_screenshot 01-chrome-playing
e2e_assert_status_bar_legible "$E2E_OUT/01-chrome-playing.png" "chrome-playing"

# --- posture: on a fold AVD run the flows unfolded, then folded -------
# (cmd device_state answers on phone AVDs too — it just never changes —
# so foldability is detected by AVD name, like the runner's pool.)
is_fold=0
avd_name="$(adb_e emu avd name 2>/dev/null | head -1)"
case "$avd_name" in
    *fold*) is_fold=1 ;;
esac
set_posture_fn() {
    [ "$is_fold" = "1" ] || return 0
    local want="$1" cur target waited=0
    cur="$(adb_e shell cmd device_state print-state 2>/dev/null | head -1 | tr -dc '0-9')"
    [ "$want" = unfold ] && target=2 || target=0
    if [ "$cur" != "$target" ]; then
        if [ "$want" = unfold ]; then adb_e emu unfold >/dev/null; else adb_e emu fold >/dev/null; fi
    fi
    while [ "$(adb_e shell cmd device_state print-state 2>/dev/null | head -1 | tr -dc '0-9')" != "$target" ]; do
        if [ "$waited" -ge 25 ]; then echo "e2e: posture never became $want" >&2; return 1; fi
        sleep 1; waited=$((waited + 1))
    done
    sleep 2
}

if [ "$is_fold" = "1" ]; then set_posture_fn unfold; fi

run_cycle() { # TAG ENDING(send|discard) — play tone, record, end
    local tag="$1" ending="$2"
    # Tone playing (page already open; Chrome is behind the launcher
    # after the previous cycle, so re-fire the intent to bring it up,
    # then re-tap PLAY if Chrome lost it).
    adb_e shell am start -a android.intent.action.VIEW -d "$FIXURL" \
        -t "text/html" >/dev/null 2>&1 || true
    for i in $(seq 1 10); do
        if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
        if e2e_text_on_screen "$FIXPORT"; then break; fi
        sleep 1
    done
    if [ "$(chrome_state | grep -c started)" = "0" ]; then
        tap_play
        wait_chrome 'started' 8 || exit 1
    fi
    adb_e logcat -c >/dev/null 2>&1 || true

    launch_muse "$tag"
    adb_e logcat -d 2>/dev/null | grep -q "audio focus request granted=true" || {
        echo "e2e: FAIL — no granted focus request in logcat at record start" >&2
        exit 1
    }
    assert_muse_holds_focus
    wait_chrome 'paused|stopped|^$' 10 || exit 1
    echo "e2e: $tag — recording paused Chrome's playback"
    e2e_screenshot "$tag-recording-paused"
    e2e_assert_status_bar_legible "$E2E_OUT/$tag-recording-paused.png" "$tag"

    sleep 2
    if [ "$ending" = send ]; then
        e2e_tap_text "Recording"
    else
        adb_e shell input keyevent KEYCODE_BACK >/dev/null
    fi
    for i in $(seq 1 25); do
        top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
        case "$top" in *"$PKG"*) sleep 0.2 ;; *) break ;; esac
    done
    wait_chrome 'started' 12 || exit 1
    sleep 2 # let the launcher paint before the screenshot
    e2e_screenshot "$tag-chrome-resumed"
    adb_e logcat -d 2>/dev/null | grep -q "audio focus abandoned" || {
        echo "e2e: FAIL — no abandoned focus in logcat after $ending" >&2
        exit 1
    }
    echo "e2e: $tag — $ending ended recording, Chrome resumed"
}

if [ "$is_fold" = "1" ]; then set_posture_fn unfold; else is_fold=0; fi
TAG_A=02; TAG_B=03
POSTURE_TAG=""
if [ "$is_fold" = "1" ]; then POSTURE_TAG="-unfolded"; fi

run_cycle "${TAG_A}${POSTURE_TAG}" send
run_cycle "${TAG_B}${POSTURE_TAG}" discard

if [ "$is_fold" = "1" ]; then
    set_posture_fn fold
    TAG_A=04; TAG_B=05; POSTURE_TAG="-folded"
    run_cycle "${TAG_A}${POSTURE_TAG}" send
    run_cycle "${TAG_B}${POSTURE_TAG}" discard
    adb_e shell wm size reset >/dev/null 2>&1 || true
    adb_e shell wm density reset >/dev/null 2>&1 || true
fi

# Cleanup so later scenarios start clean.
adb_e shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
sleep 1
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg'" >/dev/null 2>&1 || true
cleanup_http || true

echo "focus-pauses OK: recording pauses playback, every end path resumes it"
