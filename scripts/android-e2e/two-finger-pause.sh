#!/usr/bin/env bash
# muse_voice two-finger-pause: while recording, a two-finger tap on
# the recording screen pauses (background red -> gray, timer frozen,
# waveform hidden, capture paused for real), a second two-finger tap
# resumes (background red again, timer continues from the frozen
# value, waveform back), and a one-finger tap while paused still
# stops and sends.
#
# Two-finger input is injected with the movie_player MT.java injector
# (app_process multi-pointer injection; the emulator's touch devices
# cannot deliver two pointers to one display), the podcasts 98
# pattern. Background color is read from a screenshot patch at
# top-center (pure background there): RecordingRed is (142,31,31),
# the paused gray is (97,97,97).
#
# The paused-capture proof is the timer itself plus the haptics log:
# the display is driven by the same RecordTimer the clip obeys, and
# the pause cue logs under MuseVoiceHaptics when the recorder has
# accepted the pause. The final send is proven against the real
# /wear/voice endpoint exactly as tap-stops-sends proves it (the
# worker deletes the pending clip only on server accept).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="${E2E_PKG:?}"
MT_SH="CLASSPATH=/data/local/tmp/mtinject.dex app_process /system/bin MT"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
# Later-launch semantics: seed the one-time first-launch ask flag
# while the app is dead so no consent dialog blocks the recording
# screen (tap-stops-sends pattern).
cat > "$E2E_OUT/seed_prefs.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="attachment_perms_asked" value="true" />
</map>
XML
adb_e push "$E2E_OUT/seed_prefs.xml" /data/local/tmp/e2e_seed_prefs.xml >/dev/null
adb_e shell "run-as $PKG mkdir -p shared_prefs && run-as $PKG cp /data/local/tmp/e2e_seed_prefs.xml shared_prefs/muse_voice.xml" >/dev/null 2>&1 || true
adb_e shell "run-as $PKG sh -c 'rm -f files/pending/*.ogg files/pending/*.jpg'" >/dev/null 2>&1 || true
# This run's upload is an e2e test: the marker makes /wear/voice route
# it to the syslog chat, never Connor's main chat. Off in the EXIT trap.
e2e_test_sends_on "$PKG"
trap 'e2e_test_sends_off "$PKG"' EXIT

build_mt() {
    : "${ANDROID_HOME:?ANDROID_HOME not set}"
    local w jar d8
    w=$(mktemp -d)
    jar="$ANDROID_HOME/platforms/android-35/android.jar"
    d8=$(ls "$ANDROID_HOME"/build-tools/*/d8 | sort -V | tail -1)
    javac --release 11 -cp "$jar" -d "$w" "$(dirname "${BASH_SOURCE[0]}")/../movie_player/MT.java" || return 1
    "$d8" --lib "$jar" --release "$w"/MT.class --output "$w" || return 1
    adb_e push "$w/classes.dex" /data/local/tmp/mtinject.dex >/dev/null || return 1
}
build_mt || { echo "e2e: FAIL - mt injector build failed" >&2; exit 1; }

elapsed_text() {
    e2e_dump | grep -oE 'text="[0-9]+:[0-9]+"' | head -1
}

# Average RGB of a 30x30 patch at top-center of a screenshot PNG.
patch_rgb() { # PNG
    python3 - "$1" <<'PYEOF'
import struct, sys, zlib
data = open(sys.argv[1], "rb").read()
assert data[:8] == b"\x89PNG\r\n\x1a\n", "not a png"
pos, idat, w, h, ctype = 8, b"", 0, 0, 0
while pos < len(data):
    (ln,) = struct.unpack(">I", data[pos:pos + 4])
    typ, chunk = data[pos + 4:pos + 8], data[pos + 8:pos + 8 + ln]
    pos += 12 + ln
    if typ == b"IHDR":
        w, h = struct.unpack(">II", chunk[:8])
        ctype = chunk[9]
    elif typ == b"IDAT":
        idat += chunk
    elif typ == b"IEND":
        break
bpp = 4 if ctype == 6 else 3
raw = zlib.decompress(idat)
stride = w * bpp
rows, prev, off = [], bytearray(stride), 0
for _ in range(h):
    f = raw[off]; off += 1
    line = bytearray(raw[off:off + stride]); off += stride
    if f == 1:
        for i in range(bpp, stride): line[i] = (line[i] + line[i - bpp]) & 0xff
    elif f == 2:
        for i in range(stride): line[i] = (line[i] + prev[i]) & 0xff
    elif f == 3:
        for i in range(stride):
            a = line[i - bpp] if i >= bpp else 0
            line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xff
    elif f == 4:
        for i in range(stride):
            a = line[i - bpp] if i >= bpp else 0
            b = prev[i]
            c = prev[i - bpp] if i >= bpp else 0
            p = a + b - c
            pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
            pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
            line[i] = (line[i] + pr) & 0xff
    rows.append(bytes(line))
    prev = line
cx, cy = w // 2, int(h * 0.15)
rs = gs = bs = n = 0
for yy in range(cy - 15, cy + 15):
    row = rows[yy]
    for xx in range(cx - 15, cx + 15):
        o = xx * bpp
        rs += row[o]; gs += row[o + 1]; bs += row[o + 2]; n += 1
print(rs // n, gs // n, bs // n)
PYEOF
}

assert_red() { # PNG LABEL
    local rgb r g b
    rgb=$(patch_rgb "$1") || { echo "e2e: FAIL - $2: screenshot decode failed" >&2; exit 1; }
    read -r r g b <<<"$rgb"
    if [ "$r" -lt 100 ] || [ $((r - g)) -lt 50 ] || [ $((r - b)) -lt 50 ]; then
        echo "e2e: FAIL - $2: background not red (rgb=$rgb)" >&2
        exit 1
    fi
    echo "e2e: $2: background red (rgb=$rgb)"
}

assert_gray() { # PNG LABEL
    local rgb r g b hi lo
    rgb=$(patch_rgb "$1") || { echo "e2e: FAIL - $2: screenshot decode failed" >&2; exit 1; }
    read -r r g b <<<"$rgb"
    hi=$r; [ "$g" -gt "$hi" ] && hi=$g; [ "$b" -gt "$hi" ] && hi=$b
    lo=$r; [ "$g" -lt "$lo" ] && lo=$g; [ "$b" -lt "$lo" ] && lo=$b
    if [ $((hi - lo)) -gt 30 ] || [ "$r" -lt 60 ] || [ "$r" -gt 140 ]; then
        echo "e2e: FAIL - $2: background not gray (rgb=$rgb)" >&2
        exit 1
    fi
    echo "e2e: $2: background gray (rgb=$rgb)"
}

# Max fraction of near-white pixels in any row of the level-meter
# band. The meter's bars are white (alpha .9) over the background,
# so while recording some row in the band is mostly white (the bars
# span ~73% of the band's width even at minimum height); while
# paused the band is bare background and no row comes close. The
# band excludes the white text: title and timer sit above it, the
# hint and the button stack below it.
meter_white_fraction() { # PNG
    python3 - "$1" <<'PYEOF2'
import struct, sys, zlib
data = open(sys.argv[1], "rb").read()
assert data[:8] == b"\x89PNG\r\n\x1a\n", "not a png"
pos, idat, w, h, ctype = 8, b"", 0, 0, 0
while pos < len(data):
    (ln,) = struct.unpack(">I", data[pos:pos + 4])
    typ, chunk = data[pos + 4:pos + 8], data[pos + 8:pos + 8 + ln]
    pos += 12 + ln
    if typ == b"IHDR":
        w, h = struct.unpack(">II", chunk[:8])
        ctype = chunk[9]
    elif typ == b"IDAT":
        idat += chunk
    elif typ == b"IEND":
        break
bpp = 4 if ctype == 6 else 3
raw = zlib.decompress(idat)
stride = w * bpp
rows, prev, off = [], bytearray(stride), 0
for _ in range(h):
    f = raw[off]; off += 1
    line = bytearray(raw[off:off + stride]); off += stride
    if f == 1:
        for i in range(bpp, stride): line[i] = (line[i] + line[i - bpp]) & 0xff
    elif f == 2:
        for i in range(stride): line[i] = (line[i] + prev[i]) & 0xff
    elif f == 3:
        for i in range(stride):
            a = line[i - bpp] if i >= bpp else 0
            line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xff
    elif f == 4:
        for i in range(stride):
            a = line[i - bpp] if i >= bpp else 0
            b = prev[i]
            c = prev[i - bpp] if i >= bpp else 0
            p = a + b - c
            pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
            pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
            line[i] = (line[i] + pr) & 0xff
    rows.append(bytes(line))
    prev = line
x0, x1 = int(w * 0.08), int(w * 0.80)
best = 0.0
for yy in range(int(h * 0.45), int(h * 0.80)):
    row = rows[yy]
    n = cnt = 0
    for xx in range(x0, x1):
        o = xx * bpp
        n += 1
        if row[o] > 200 and row[o + 1] > 200 and row[o + 2] > 200:
            cnt += 1
    frac = cnt / n
    if frac > best:
        best = frac
print(f"{best:.3f}")
PYEOF2
}

assert_waveform_shown() { # PNG LABEL
    local frac
    frac=$(meter_white_fraction "$1") || { echo "e2e: FAIL - $2: screenshot decode failed" >&2; exit 1; }
    if python3 -c "exit(0 if $frac >= 0.35 else 1)"; then
        echo "e2e: $2: waveform visible (white fraction $frac)"
    else
        echo "e2e: FAIL - $2: waveform not visible (white fraction $frac)" >&2
        exit 1
    fi
}

assert_waveform_hidden() { # PNG LABEL
    local frac
    frac=$(meter_white_fraction "$1") || { echo "e2e: FAIL - $2: screenshot decode failed" >&2; exit 1; }
    if python3 -c "exit(0 if $frac <= 0.10 else 1)"; then
        echo "e2e: $2: waveform hidden (white fraction $frac)"
    else
        echo "e2e: FAIL - $2: waveform still visible (white fraction $frac)" >&2
        exit 1
    fi
}

tap2_screen() {
    local wh w h
    wh=$(e2e_disp_size); w=${wh%% *}; h=${wh##* }
    adb_e shell "$MT_SH tap2 $((w * 40 / 100)) $((h * 35 / 100)) $((w * 60 / 100)) $((h * 35 / 100))"
}

e2e_launch "$PKG/.MainActivity"
for i in $(seq 1 20); do
    if e2e_text_on_screen "Recording"; then break; fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    sleep 1
done
e2e_assert_text "Recording"

# Timer ticking while recording.
t1="$(elapsed_text)"; sleep 1.2; t2="$(elapsed_text)"
if [ -z "$t1" ] || [ -z "$t2" ] || [ "$t1" = "$t2" ]; then
    echo "e2e: FAIL - elapsed clock not ticking before pause (t1=$t1 t2=$t2)" >&2
    exit 1
fi
echo "e2e: elapsed clock ticking ($t1 -> $t2)"
e2e_screenshot 01-recording
assert_red "$E2E_OUT/01-recording.png" "recording"
assert_waveform_shown "$E2E_OUT/01-recording.png" "recording"

# Pause: two-finger tap. Timer must freeze, background must go gray.
sleep 2
adb_e shell logcat -c >/dev/null 2>&1 || true
tap2_screen
sleep 1
p1="$(elapsed_text)"; sleep 1.6; p2="$(elapsed_text)"
if [ -z "$p1" ] || [ "$p1" != "$p2" ]; then
    echo "e2e: FAIL - elapsed clock not frozen while paused (p1=$p1 p2=$p2)" >&2
    exit 1
fi
echo "e2e: elapsed clock frozen while paused ($p1)"
if ! adb_e shell logcat -d -s MuseVoiceHaptics 2>/dev/null | grep -q "recordingPaused"; then
    echo "e2e: FAIL - no recordingPaused haptic in logcat after the two-finger tap" >&2
    exit 1
fi
echo "e2e: pause cue logged"
e2e_screenshot 02-paused
assert_gray "$E2E_OUT/02-paused.png" "paused"
assert_waveform_hidden "$E2E_OUT/02-paused.png" "paused"

# Resume: two-finger tap again. Timer advances, background red again.
tap2_screen
sleep 1
r1="$(elapsed_text)"; sleep 1.3; r2="$(elapsed_text)"
if [ -z "$r1" ] || [ -z "$r2" ] || [ "$r1" = "$r2" ]; then
    echo "e2e: FAIL - elapsed clock not ticking after resume (r1=$r1 r2=$r2)" >&2
    exit 1
fi
echo "e2e: elapsed clock ticking after resume ($r1 -> $r2)"
e2e_screenshot 03-resumed
assert_red "$E2E_OUT/03-resumed.png" "resumed"
assert_waveform_shown "$E2E_OUT/03-resumed.png" "resumed"

# Pause once more, then send WHILE PAUSED with the one-finger tap.
tap2_screen
sleep 1
q1="$(elapsed_text)"; sleep 1.3; q2="$(elapsed_text)"
if [ -z "$q1" ] || [ "$q1" != "$q2" ]; then
    echo "e2e: FAIL - elapsed clock not frozen in the second pause (q1=$q1 q2=$q2)" >&2
    exit 1
fi
e2e_tap_text "Recording"
app_gone_at=""
for i in $(seq 1 25); do
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in
        *"$PKG"*) sleep 0.2 ;;
        *) app_gone_at="$i"; break ;;
    esac
done
if [ -z "$app_gone_at" ]; then
    echo "e2e: FAIL - app still in foreground after the send-while-paused tap" >&2
    e2e_screenshot 04-still-foreground
    exit 1
fi
echo "e2e: send while paused exited the app"
cleared=0
for i in $(seq 1 90); do
    remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'ogg' || true)"
    if [ "$remaining" = "0" ]; then cleared=1; break; fi
    sleep 1
done
if [ "$cleared" -ne 1 ]; then
    echo "e2e: FAIL - pending clip still on the phone 90s after send-while-paused (ogg count=$remaining)" >&2
    exit 1
fi

echo "two-finger-pause OK: pause froze the timer on gray with the waveform hidden, resume restarted it on red with the waveform back, send while paused uploaded the clip"
