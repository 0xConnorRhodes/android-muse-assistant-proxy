import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

/**
 * Multi-pointer touch injector for the e2e emulator. The emulator's virtio
 * touch devices cannot deliver two-finger gestures through the kernel (one
 * pointer per device, extra devices map to other displays, and same-device
 * ABS_MT slots collapse to a single pointer at dispatch), so inject complete
 * multi-pointer MotionEvents directly via the public Instrumentation API.
 *
 * Run from a scenario as:
 *   CLASSPATH=/data/local/tmp/mtinject.dex app_process /system/bin MT <cmd> ...
 *
 * Commands:
 *   tap2 x1 y1 x2 y2                  two-finger tap
 *   swipe2 x1 y1 x2 y2 dx dy ms       two-finger swipe (both fingers move by dx,dy)
 *   swipe2x x1 y1 x2 y2 dx1 dy1 dx2 dy2 ms
 *                                      two-finger swipe with independent
 *                                      per-finger deltas (sloppy human swipe:
 *                                      fingers converge/diverge mid-swipe)
 *   pinch2 x1 y1 x2 y2 spread ms      two-finger pinch (span scales by `spread`)
 *   tapswipe x y dx dy gap ms         single-finger tap at (x,y), finger up,
 *                                      wait `gap` ms, down again at (x,y) and
 *                                      drag by (dx,dy) over `ms` (tap-swipe)
 *   tapswipe2 x y dx dy gap dwell ms   tap-swipe whose second press holds
 *                                      still for `dwell` ms before dragging
 *                                      (the lazy real-hand shape that used to
 *                                      trip the long-press mid-gesture)
 *   dtap x y press gap press2          double tap with exact per-press dwell
 *                                      times (a slow double tap: both presses
 *                                      exceed the old 200ms long-press
 *                                      threshold)
 *   dtaphold x y dy hold ms            double-tap-hold-drag: tap, lift, ~80ms
 *                                      gap, press again, hold still for
 *                                      `hold` ms (arming window), then drag
 *                                      by dy over `ms` — the brightness arm
 *   tapramp x y fastDx totalDx gap fastMs slowMs
 *                                      tap-swipe with a fast start and a
 *                                      long slow climb: first fastDx px over
 *                                      fastMs (crosses touch slop at once —
 *                                      the double-tap-hold arming window
 *                                      never claims it), then the rest
 *                                      slowly so in-flight HUD dumps always
 *                                      land mid-climb
 *   creepswipe x y totalDx creepPx creepMs pauseMs dragMs
 *                                      tap-swipe whose second press CREEPS
 *                                      creepPx (past touch slop, under the
 *                                      tap-swipe commit slop) in tiny
 *                                      per-frame steps over creepMs, rests
 *                                      still for pauseMs (spanning the
 *                                      arming window), then drags the rest
 *                                      of totalDx over dragMs. A correct
 *                                      player cancels the double-tap-hold
 *                                      brightness arm on the creep's TOTAL
 *                                      travel and takes the speed swipe; a
 *                                      per-frame-slop player arms brightness
 *                                      during the pause instead
 */
public class MT {
    // Global input injection (the path the `input` binary uses). API 35's
    // Instrumentation.sendPointerSync instead calls injectInputEventToTarget,
    // which rejects events aimed at windows the caller doesn't own — useless
    // from a shell process targeting another app. InputManagerGlobal is
    // hidden from compile-time API, so reach it via reflection (shell/root
    // processes are exempt from hidden-API enforcement).
    private static Object imGlobal;
    private static Method injectMethod;

    private static void ensureIm() throws Exception {
        if (imGlobal == null) {
            Class<?> c = Class.forName("android.hardware.input.InputManagerGlobal");
            imGlobal = c.getMethod("getInstance").invoke(null);
            injectMethod = c.getMethod("injectInputEvent", InputEvent.class, int.class);
        }
    }

    public static void main(String[] args) throws Exception {
        // Instrumentation.sendPointerSync refuses the process main thread
        // (in a bare app_process both myLooper() and getMainLooper() are
        // null, so their equality check trips). Run on a worker looper.
        final String[] a = args;
        final Throwable[] err = new Throwable[1];
        Thread t = new Thread(() -> {
            try {
                Looper.prepare();
                dispatch(a);
            } catch (Throwable e) {
                err[0] = e;
            }
        }, "mt-inject");
        t.start();
        t.join();
        if (err[0] != null) {
            err[0].printStackTrace();
            System.exit(2);
        }
    }

    static void dispatch(String[] args) throws Exception {
        String cmd = args[0];
        switch (cmd) {
            case "tap2":
                tap2(f(args[1]), f(args[2]), f(args[3]), f(args[4]));
                break;
            case "swipe2":
                swipe2(f(args[1]), f(args[2]), f(args[3]), f(args[4]),
                      f(args[5]), f(args[6]), Long.parseLong(args[7]));
                break;
            case "swipe2x":
                swipe2x(f(args[1]), f(args[2]), f(args[3]), f(args[4]),
                       f(args[5]), f(args[6]), f(args[7]), f(args[8]),
                       Long.parseLong(args[9]));
                break;
            case "hswipe2":
                // x1 y1 x2 y2 dx1 dy1 dx2 dy2 hold ms
                swipe2x(f(args[1]), f(args[2]), f(args[3]), f(args[4]),
                       f(args[5]), f(args[6]), f(args[7]), f(args[8]),
                       Long.parseLong(args[10]), Long.parseLong(args[9]));
                break;
            case "pinch2":
                pinch2(f(args[1]), f(args[2]), f(args[3]), f(args[4]),
                       f(args[5]), Long.parseLong(args[6]));
                break;
            case "tapswipe":
                tapswipe(f(args[1]), f(args[2]), f(args[3]), f(args[4]),
                         Long.parseLong(args[5]), Long.parseLong(args[6]));
                break;
            case "tapswipe2":
                tapswipe2(f(args[1]), f(args[2]), f(args[3]), f(args[4]),
                          Long.parseLong(args[5]), Long.parseLong(args[6]),
                          Long.parseLong(args[7]));
                break;
            case "dtap":
                dtap(f(args[1]), f(args[2]),
                     Long.parseLong(args[3]), Long.parseLong(args[4]),
                     Long.parseLong(args[5]));
                break;
            case "dtaphold":
                dtaphold(f(args[1]), f(args[2]), f(args[3]),
                         Long.parseLong(args[4]), Long.parseLong(args[5]));
                break;
            case "tapramp":
                tapramp(f(args[1]), f(args[2]), f(args[3]), f(args[4]),
                        Long.parseLong(args[5]), Long.parseLong(args[6]),
                        Long.parseLong(args[7]));
                break;
            case "creepswipe":
                creepswipe(f(args[1]), f(args[2]), f(args[3]), f(args[4]),
                        Long.parseLong(args[5]), Long.parseLong(args[6]),
                        Long.parseLong(args[7]));
                break;
            case "holdjitter":
                holdjitter(f(args[1]), f(args[2]), f(args[3]),
                        Long.parseLong(args[4]), Long.parseLong(args[5]),
                        f(args[6]));
                break;
            case "oscdrag":
                oscdrag(f(args[1]), f(args[2]), f(args[3]), f(args[4]),
                        Integer.parseInt(args[5]), Long.parseLong(args[6]));
                break;
            case "trackdrag":
                trackdrag(f(args[1]), f(args[2]), f(args[3]),
                        Integer.parseInt(args[4]), Long.parseLong(args[5]));
                break;
            default:
                throw new IllegalArgumentException("unknown cmd " + cmd);
        }
    }

    static float f(String s) { return Float.parseFloat(s); }

    static MotionEvent.PointerProperties pp(int id) {
        MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
        p.id = id;
        p.toolType = MotionEvent.TOOL_TYPE_FINGER;
        return p;
    }

    static MotionEvent.PointerCoords pc(float x, float y) {
        MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
        c.x = x;
        c.y = y;
        c.pressure = 1f;
        c.size = 1f;
        return c;
    }

    static void send(MotionEvent e) throws Exception {
        ensureIm();
        injectMethod.invoke(imGlobal, e, 0); // 0 = INJECT_INPUT_EVENT_MODE_ASYNC
        e.recycle();
    }

    static MotionEvent obtain(long downT, long t, int action,
                              MotionEvent.PointerProperties[] props,
                              MotionEvent.PointerCoords[] coords) {
        return MotionEvent.obtain(downT, t, action, props.length, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    static void down2(long downT, float x1, float y1, float x2, float y2) throws Exception {
        send(obtain(downT, downT, MotionEvent.ACTION_DOWN,
                new MotionEvent.PointerProperties[]{pp(0)},
                new MotionEvent.PointerCoords[]{pc(x1, y1)}));
        send(obtain(downT, downT + 8,
                (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        | MotionEvent.ACTION_POINTER_DOWN,
                new MotionEvent.PointerProperties[]{pp(0), pp(1)},
                new MotionEvent.PointerCoords[]{pc(x1, y1), pc(x2, y2)}));
    }

    static void move2(long downT, long t, float x1, float y1, float x2, float y2) throws Exception {
        send(obtain(downT, t, MotionEvent.ACTION_MOVE,
                new MotionEvent.PointerProperties[]{pp(0), pp(1)},
                new MotionEvent.PointerCoords[]{pc(x1, y1), pc(x2, y2)}));
    }

    static void up2(long downT, long t, float x1, float y1, float x2, float y2) throws Exception {
        send(obtain(downT, t,
                (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        | MotionEvent.ACTION_POINTER_UP,
                new MotionEvent.PointerProperties[]{pp(0), pp(1)},
                new MotionEvent.PointerCoords[]{pc(x1, y1), pc(x2, y2)}));
        send(obtain(downT, t + 8, MotionEvent.ACTION_UP,
                new MotionEvent.PointerProperties[]{pp(0)},
                new MotionEvent.PointerCoords[]{pc(x1, y1)}));
    }

    static void tap2(float x1, float y1, float x2, float y2) throws Exception {
        long downT = SystemClock.uptimeMillis();
        down2(downT, x1, y1, x2, y2);
        Thread.sleep(60);
        up2(downT, SystemClock.uptimeMillis(), x1, y1, x2, y2);
    }

    static void swipe2(float x1, float y1, float x2, float y2,
                       float dx, float dy, long ms) throws Exception {
        swipe2x(x1, y1, x2, y2, dx, dy, dx, dy, ms);
    }

    static void swipe2x(float x1, float y1, float x2, float y2,
                        float dx1, float dy1, float dx2, float dy2,
                        long ms) throws Exception {
        swipe2x(x1, y1, x2, y2, dx1, dy1, dx2, dy2, ms, 0L);
    }

    /** swipe2x with a stationary two-finger hold before the drag — the
     * player arms its swipe mode after a ~500ms rest, so brightness-swipe
     * injections must HOLD first (holdMs=0 degenerates to swipe2x). */
    static void swipe2x(float x1, float y1, float x2, float y2,
                        float dx1, float dy1, float dx2, float dy2,
                        long ms, long holdMs) throws Exception {
        long downT = SystemClock.uptimeMillis();
        down2(downT, x1, y1, x2, y2);
        Thread.sleep(holdMs);
        int steps = Math.max(2, (int) (ms / 16));
        for (int i = 1; i <= steps; i++) {
            float f = i / (float) steps;
            move2(downT, SystemClock.uptimeMillis(),
                    x1 + dx1 * f, y1 + dy1 * f, x2 + dx2 * f, y2 + dy2 * f);
            Thread.sleep(ms / steps);
        }
        up2(downT, SystemClock.uptimeMillis(),
                x1 + dx1, y1 + dy1, x2 + dx2, y2 + dy2);
    }

    static void pinch2(float x1, float y1, float x2, float y2,
                       float spread, long ms) throws Exception {
        // Scale the separation between the two fingers by `spread` around
        // their midpoint: spread=2.0 pulls them apart to twice the distance.
        float mx = (x1 + x2) / 2f, my = (y1 + y2) / 2f;
        long downT = SystemClock.uptimeMillis();
        down2(downT, x1, y1, x2, y2);
        int steps = Math.max(2, (int) (ms / 16));
        for (int i = 1; i <= steps; i++) {
            float f = 1 + (spread - 1) * (i / (float) steps);
            move2(downT, SystemClock.uptimeMillis(),
                    mx + (x1 - mx) * f, my + (y1 - my) * f,
                    mx + (x2 - mx) * f, my + (y2 - my) * f);
            Thread.sleep(ms / steps);
        }
        up2(downT, SystemClock.uptimeMillis(),
                mx + (x1 - mx) * spread, my + (y1 - my) * spread,
                mx + (x2 - mx) * spread, my + (y2 - my) * spread);
    }

    static void down1(long t, float x, float y) throws Exception {
        send(obtain(t, t, MotionEvent.ACTION_DOWN,
                new MotionEvent.PointerProperties[]{pp(0)},
                new MotionEvent.PointerCoords[]{pc(x, y)}));
    }

    static void move1(long downT, long t, float x, float y) throws Exception {
        send(obtain(downT, t, MotionEvent.ACTION_MOVE,
                new MotionEvent.PointerProperties[]{pp(0)},
                new MotionEvent.PointerCoords[]{pc(x, y)}));
    }

    static void up1(long downT, long t, float x, float y) throws Exception {
        send(obtain(downT, t, MotionEvent.ACTION_UP,
                new MotionEvent.PointerProperties[]{pp(0)},
                new MotionEvent.PointerCoords[]{pc(x, y)}));
    }

    /** Tap, brief lift, then press again at the same spot and drag — the
     * tap-swipe gesture. `gap` must stay under the app's tap-swipe window
     * (400ms) for the second press to ride the recent tap. */
    static void tapswipe(float x, float y, float dx, float dy,
                         long gap, long ms) throws Exception {
        tapswipeCore(x, y, dx, dy, gap, 0, ms);
    }

    /** Same, but the second press holds still for `dwell` ms before the
     * drag starts — real hands often land, pause, then swipe, and that
     * pause is exactly what used to fire the long-press mid-gesture. */
    static void tapswipe2(float x, float y, float dx, float dy,
                          long gap, long dwell, long ms) throws Exception {
        tapswipeCore(x, y, dx, dy, gap, dwell, ms);
    }

    static void tapswipeCore(float x, float y, float dx, float dy,
                             long gap, long dwell, long ms) throws Exception {
        long t = SystemClock.uptimeMillis();
        down1(t, x, y);
        Thread.sleep(60);
        up1(t, SystemClock.uptimeMillis(), x, y);
        Thread.sleep(gap);
        long d2 = SystemClock.uptimeMillis();
        down1(d2, x, y);
        Thread.sleep(dwell);
        int steps = Math.max(2, (int) (ms / 16));
        for (int i = 1; i <= steps; i++) {
            float f = i / (float) steps;
            move1(d2, SystemClock.uptimeMillis(), x + dx * f, y + dy * f);
            Thread.sleep(ms / steps);
        }
        up1(d2, SystemClock.uptimeMillis(), x + dx, y + dy);
    }

    /** Tap, then swipe `dx` px, then HOLD the finger down at the swipe's
     * end point, emitting ±`jitterPx` px jitter moves at ~16 ms for
     * `jitterMs` before lifting. Models a real thumb resting on the
     * engaged speed pill: touch digitizers keep reporting micro-moves
     * (noise of a pixel or two) while the user is holding still, which is
     * the input pattern behind the speed-swipe audio-crackle bug. */
    static void holdjitter(float x, float y, float dx, long gap,
                           long jitterMs, float jitterPx) throws Exception {
        long t = SystemClock.uptimeMillis();
        down1(t, x, y);
        Thread.sleep(60);
        up1(t, SystemClock.uptimeMillis(), x, y);
        Thread.sleep(gap);
        long d2 = SystemClock.uptimeMillis();
        down1(d2, x, y);
        int steps = Math.max(2, (int) (Math.abs(dx) / 8));
        for (int i = 1; i <= steps; i++) {
            float f = i / (float) steps;
            move1(d2, SystemClock.uptimeMillis(), x + dx * f, y);
            Thread.sleep(16);
        }
        float holdX = x + dx;
        long end = SystemClock.uptimeMillis() + jitterMs;
        boolean up = true;
        while (SystemClock.uptimeMillis() < end) {
            float j = up ? jitterPx : -jitterPx;
            move1(d2, SystemClock.uptimeMillis(), holdX + j, y);
            up = !up;
            Thread.sleep(16);
        }
        up1(d2, SystemClock.uptimeMillis(), holdX, y);
    }

    /** Double tap with exact per-press dwell times: press1 for `press1Ms`,
     * lift, `gap` ms, press2 for `press2Ms`. Slow presses (300ms+) are the
     * human shape that a too-short long-press threshold used to swallow. */
    static void dtap(float x, float y,
                     long press1Ms, long gap, long press2Ms) throws Exception {
        long t = SystemClock.uptimeMillis();
        down1(t, x, y);
        Thread.sleep(press1Ms);
        up1(t, SystemClock.uptimeMillis(), x, y);
        Thread.sleep(gap);
        long t2 = SystemClock.uptimeMillis();
        down1(t2, x, y);
        Thread.sleep(press2Ms);
        up1(t2, SystemClock.uptimeMillis(), x, y);
    }

    /** Double-tap-hold-drag: tap, brief lift, short gap, press again at the
     * same spot and HOLD STILL for `holdMs` (the player's arming window —
     * the fingertip glow fills), then drag vertically by `dy` over `ms`.
     * The drag starts only after the hold, so the gesture must be the held
     * brightness gesture, never a tap-swipe. */
    static void dtaphold(float x, float y, float dy,
                         long holdMs, long ms) throws Exception {
        long t = SystemClock.uptimeMillis();
        down1(t, x, y);
        Thread.sleep(60);
        up1(t, SystemClock.uptimeMillis(), x, y);
        Thread.sleep(80);
        long d2 = SystemClock.uptimeMillis();
        down1(d2, x, y);
        Thread.sleep(holdMs);
        int steps = Math.max(2, (int) (ms / 16));
        for (int i = 1; i <= steps; i++) {
            float f = i / (float) steps;
            move1(d2, SystemClock.uptimeMillis(), x, y + dy * f);
            Thread.sleep(ms / steps);
        }
        up1(d2, SystemClock.uptimeMillis(), x, y + dy);
    }

    /** Tap-swipe with a fast start and a long slow climb. The fast segment
     * crosses touch slop almost immediately (so the player classifies the
     * gesture as a tap-swipe before the double-tap-hold arming window
     * could claim a slow drag); once the tap-swipe commits, the arming is
     * dead and the remaining travel can crawl — slow enough that any
     * uiautomator dump taken mid-gesture lands while the HUD is still
     * climbing. */
    static void tapramp(float x, float y, float fastDx, float totalDx,
                        long gap, long fastMs, long slowMs) throws Exception {
        long t = SystemClock.uptimeMillis();
        down1(t, x, y);
        Thread.sleep(60);
        up1(t, SystemClock.uptimeMillis(), x, y);
        Thread.sleep(gap);
        long d2 = SystemClock.uptimeMillis();
        down1(d2, x, y);
        segment(d2, x, y, x + fastDx, y, fastMs);
        segment(d2, x + fastDx, y, x + totalDx, y, slowMs);
        up1(d2, SystemClock.uptimeMillis(), x + totalDx, y);
    }

    /** Tap, brief lift, press again, creep [creepPx] horizontally in
     * tiny steps, rest still past the arming window, then drag to the
     * full [totalDx]. See the command list at the top of this file for
     * what this shape discriminates. */
    static void creepswipe(float x, float y, float totalDx, float creepPx,
                           long creepMs, long pauseMs, long dragMs)
            throws Exception {
        long t = SystemClock.uptimeMillis();
        down1(t, x, y);
        Thread.sleep(60);
        up1(t, SystemClock.uptimeMillis(), x, y);
        Thread.sleep(80);
        long d2 = SystemClock.uptimeMillis();
        down1(d2, x, y);
        segment(d2, x, y, x + creepPx, y, creepMs);
        Thread.sleep(pauseMs);
        segment(d2, x + creepPx, y, x + totalDx, y, dragMs);
        up1(d2, SystemClock.uptimeMillis(), x + totalDx, y);
    }

    /** Tap, swipe preDx px to commit, then oscillate ±amp px with legMs
     * per leg (cycles legs total), then lift. Models deliberate FINE speed
     * adjustment: small back-and-forth corrections of ~0.01-0.05x while
     * deciding, and (with a bigger amp) direction reversals mid-drag. */
    static void oscdrag(float x, float y, float preDx, float amp,
                        int cycles, long legMs) throws Exception {
        long t = SystemClock.uptimeMillis();
        down1(t, x, y);
        Thread.sleep(60);
        up1(t, SystemClock.uptimeMillis(), x, y);
        Thread.sleep(80);
        long d2 = SystemClock.uptimeMillis();
        down1(d2, x, y);
        int steps = Math.max(2, (int) (Math.abs(preDx) / 8));
        for (int i = 1; i <= steps; i++) {
            float f = i / (float) steps;
            move1(d2, SystemClock.uptimeMillis(), x + preDx * f, y);
            Thread.sleep(16);
        }
        float center = x + preDx;
        float from = center;
        for (int c = 0; c < cycles; c++) {
            boolean dir = (c % 2 == 0);
            float target = center + (dir ? amp : -amp);
            int leg = Math.max(2, (int) (legMs / 16));
            for (int i = 1; i <= leg; i++) {
                float f = i / (float) leg;
                move1(d2, SystemClock.uptimeMillis(),
                        from + (target - from) * f, y);
                Thread.sleep(legMs / leg);
            }
            from = target;
        }
        up1(d2, SystemClock.uptimeMillis(), from, y);
    }

    /** Press down at (x,y) — no preceding tap — and oscillate ±amp px for
     * cycles legs of legMs each, then lift. For dragging the OSD speed
     * SLIDER (a control-bar widget, not the gesture surface): the slider
     * quantizes to its own 0.05x steps, so this exercises fine slider
     * adjustments. */
    static void trackdrag(float x, float y, float amp,
                          int cycles, long legMs) throws Exception {
        long d2 = SystemClock.uptimeMillis();
        down1(d2, x, y);
        Thread.sleep(80);
        float from = x;
        for (int c = 0; c < cycles; c++) {
            boolean dir = (c % 2 == 0);
            float target = x + (dir ? amp : -amp);
            int leg = Math.max(2, (int) (legMs / 16));
            for (int i = 1; i <= leg; i++) {
                float f = i / (float) leg;
                move1(d2, SystemClock.uptimeMillis(),
                        from + (target - from) * f, y);
                Thread.sleep(legMs / leg);
            }
            from = target;
        }
        up1(d2, SystemClock.uptimeMillis(), from, y);
    }

    /** Drag from (x1,y1) to (x2,y2) over `ms` in ~16ms steps. */
    static void segment(long downT, float x1, float y1, float x2, float y2,
                        long ms) throws Exception {
        int steps = Math.max(2, (int) (ms / 16));
        for (int i = 1; i <= steps; i++) {
            float f = i / (float) steps;
            move1(downT, SystemClock.uptimeMillis(),
                    x1 + (x2 - x1) * f, y1 + (y2 - y1) * f);
            Thread.sleep(ms / steps);
        }
    }
}
