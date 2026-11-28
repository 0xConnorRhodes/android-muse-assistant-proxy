#!/usr/bin/env bash
# muse_voice rotation-recording: a recording in progress must survive
# rotation and fold/unfold intact.
#
# Bug (2026-11-28): rotating mid-recording reset the elapsed clock to
# 0 and lost the in-progress clip. MainActivity declared no
# android:configChanges, so every rotation / fold (a configuration
# change) destroyed and recreated the activity: onDestroy stopped
# and released the MediaRecorder (an Activity instance field), the
# Compose `remember` state (elapsedMs, recorderLive, clipId) reset,
# and the recreated activity started a SECOND recorder writing a NEW
# clip file, orphaning the partial first file in files/pending.
#
# This scenario records, samples the elapsed clock, rotates, folds and
# unfolds (fold AVD only), and after each change requires the clock to
# be ABOVE the pre-change value and still advancing. It then stops
# with airplane mode on (so the upload worker keeps the clip instead
# of delivering and deleting it) and probes the saved clip: exactly
# one .ogg in pending (no orphan from a restarted recorder) and its
# duration must cover the pre- and post-change recording time.
#
# Run on the fold AVD for the fold/unfold leg:
#   scripts/bin/android-e2e muse_assistant_proxy rotation-recording --device-class fold
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"

elapsed_s() { # elapsed clock on screen, whole seconds ("0:00" if absent)
    local t
    t="$(e2e_dump | grep -oE 'text="[0-9]+:[0-9]{2}"' | head -1 | grep -oE '[0-9]+:[0-9]{2}' || true)"
    if [ -z "$t" ]; then echo 0; return; fi
    echo $(( ${t%%:*} * 60 + 10#${t##*:} ))
}

wait_elapsed_ge() { # SECONDS — poll the clock until it reaches SECONDS
    local want="$1" waited=0
    while [ "$(elapsed_s)" -lt "$want" ]; do
        if [ "$waited" -ge 30 ]; then
            echo "e2e: FAIL — elapsed never reached ${want}s (now $(elapsed_s)s)" >&2
            return 1
        fi
        sleep 1; waited=$((waited + 1))
    done
}

assert_advanced_past() { # PRE LABEL — clock must be > PRE and still ticking
    local pre="$1" label="$2" a b
    a="$(elapsed_s)"
    sleep 1.3
    b="$(elapsed_s)"
    echo "e2e: $label elapsed pre=${pre}s sampled ${a}s -> ${b}s"
    if [ "$a" -le "$pre" ]; then
        echo "e2e: FAIL — elapsed reset/lost time across $label (${a}s <= pre-change ${pre}s)" >&2
        e2e_screenshot "fail-$label"
        exit 1
    fi
    if [ "$b" -lt "$a" ]; then
        echo "e2e: FAIL — elapsed went backwards after $label (${a}s -> ${b}s)" >&2
        exit 1
    fi
}

posture() { adb_e shell cmd device_state print-state 2>/dev/null | head -1 | tr -dc '0-9'; }

set_posture() { # fold|unfold — no-op when already there / not a fold AVD
    # A phone AVD reports a device_state too but can never unfold;
    # only the fold pool (avd name contains 'fold') gets posture ops.
    case "$(adb_e shell getprop ro.boot.qemu.avd_name 2>/dev/null | tr -d '\r')" in
        *fold*) ;;
        *) return 0 ;;
    esac
    local want="$1" target=0 waited=0
    [ "$want" = unfold ] && target=2
    if [ "$(posture)" = "$target" ] || [ -z "$(posture)" ]; then return 0; fi
    adb_e emu "$want" >/dev/null 2>&1 || return 0
    while [ "$(posture)" != "$target" ]; do
        if [ "$waited" -ge 25 ]; then echo "e2e: posture never became $want" >&2; return 1; fi
        sleep 1; waited=$((waited + 1))
    done
    sleep 2
}

rotate_to() { # 0=portrait 1=landscape
    adb_e shell settings put system accelerometer_rotation 0 >/dev/null
    adb_e shell settings put system user_rotation "$1" >/dev/null
    sleep 2
}

capture() { # NAME — active-display screencap (fold cover display aware)
    local ids idx=0 id
    ids=$(adb_e shell dumpsys SurfaceFlinger --display-id | grep -oE '[0-9]{10,}')
    if [ "$(posture)" = "0" ]; then idx=1; fi
    id=$(printf '%s\n' "$ids" | sed -n "$((idx + 1))p")
    if [ -z "$id" ]; then id=$(printf '%s\n' "$ids" | head -1); fi
    adb_e shell screencap -d "$id" -p /data/local/tmp/e2e_rot_cap.png >/dev/null
    adb_e pull /data/local/tmp/e2e_rot_cap.png "$E2E_OUT/$1.png" >/dev/null
}

cleanup() {
    rotate_to 0 || true
    adb_e shell cmd connectivity airplane-mode disable >/dev/null 2>&1 || true
    adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg files/pending/*.recorded_at'" >/dev/null 2>&1 || true
}
trap cleanup EXIT

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null 2>&1 || true
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg files/pending/*.recorded_at'" >/dev/null 2>&1 || true

# Keep the finished clip on the phone: with no network the upload
# worker retries instead of delivering + deleting it.
adb_e shell cmd connectivity airplane-mode enable >/dev/null 2>&1 || true

set_posture unfold
rotate_to 0
e2e_launch "$PKG/.MainActivity"
for i in $(seq 1 20); do
    if e2e_text_on_screen "Recording"; then break; fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    sleep 1
done
e2e_assert_text "Recording"
e2e_assert_text "Tap to stop and send"
capture 01-recording-portrait
e2e_assert_status_bar_legible "$E2E_OUT/01-recording-portrait.png" "portrait"

# Pre-rotation: several seconds in, exactly one clip file exists.
wait_elapsed_ge 4
pre="$(elapsed_s)"
oggs_before="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'ogg' || true)"
echo "e2e: pre-rotation elapsed=${pre}s pending_oggs=$oggs_before"

# Rotate to landscape mid-recording.
rotate_to 1
e2e_assert_text "Recording"
assert_advanced_past "$pre" "rotation"
capture 02-recording-landscape
e2e_assert_status_bar_legible "$E2E_OUT/02-recording-landscape.png" "landscape"
pre="$(elapsed_s)"

# Fold, then unfold, mid-recording (fold AVD; no-ops elsewhere).
set_posture fold
assert_advanced_past "$pre" "fold"
capture 03-recording-folded
e2e_assert_status_bar_legible "$E2E_OUT/03-recording-folded.png" "folded"
pre="$(elapsed_s)"
set_posture unfold
assert_advanced_past "$pre" "unfold"
pre="$(elapsed_s)"

# Rotate back to portrait; one more leg of audio after the last change.
rotate_to 0
assert_advanced_past "$pre" "rotate-back"
wait_elapsed_ge $((pre + 2))
total="$(elapsed_s)"
echo "e2e: stopping at elapsed=${total}s"

# Tap to stop and send (unchanged behavior, after rotations).
e2e_tap_text "Recording"
for i in $(seq 1 25); do
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in *"$PKG"*) sleep 0.2 ;; *) break ;; esac
done
case "$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)" in
    *"$PKG"*) echo "e2e: FAIL — app still in foreground after stop tap" >&2; exit 1 ;;
esac
sleep 1

# Exactly one clip, and its duration covers pre- + post-change audio
# (2s tolerance for the stop/ffprobe rounding).
oggs="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep 'ogg' || true)"
count="$(printf '%s\n' "$oggs" | grep -c 'ogg' || true)"
if [ "$count" != "1" ]; then
    echo "e2e: FAIL — expected exactly 1 pending clip after rotations, got $count: $oggs" >&2
    exit 1
fi
clip="$(printf '%s\n' "$oggs" | head -1 | tr -d '\r')"
adb_e shell "run-as $PKG cat files/pending/$clip" > "$E2E_OUT/final.ogg"
dur="$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$E2E_OUT/final.ogg")"
echo "e2e: final clip $clip duration=${dur}s for on-screen elapsed=${total}s"
python3 - "$dur" "$total" <<'PY'
import sys
dur, total = float(sys.argv[1]), float(sys.argv[2])
# Lower bound is the assertion that matters: the clip must contain
# the audio from BEFORE the first change as well as after the last.
# Upper bound is loose: the on-screen clock ticks 200ms per loop
# iteration (delay + work), so it lags wall time, and the clip is
# wall-accurate (observed 69.4s of clip for 64s on screen).
assert dur >= total - 2, f"clip duration {dur}s does not cover recorded {total}s"
assert dur <= total * 1.5 + 5, f"clip duration {dur}s implausibly longer than recorded {total}s"
PY

# Back-to-discard after a rotation (unchanged behavior, rotated state):
# relaunch, record, rotate, press back — nothing may be left behind.
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg files/pending/*.recorded_at'" >/dev/null 2>&1 || true
rotate_to 0
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Recording" 20
wait_elapsed_ge 3
pre_back="$(elapsed_s)"
rotate_to 1
assert_advanced_past "$pre_back" "rotation-before-back"
adb_e shell input keyevent KEYCODE_BACK >/dev/null
sleep 2
left="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'ogg' || true)"
if [ "$left" != "0" ]; then
    echo "e2e: FAIL — back after rotation left $left clip(s) in pending" >&2
    exit 1
fi
echo "e2e: back after rotation discarded the clip, pending empty"
rotate_to 0

echo "rotation-recording OK: elapsed survived rotation + fold/unfold (>${pre}s, stopped at ${total}s), one clip of ${dur}s, back-after-rotation discards"
