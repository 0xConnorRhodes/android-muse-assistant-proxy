package com.connor.musevoice

/**
 * The recording timer with pause: it counts only the spans the
 * recorder is actually capturing, so a pause freezes the on-screen
 * clock and the paused span never enters the total. Pure (the caller
 * passes the clock reading) so unit tests drive it with fake times.
 *
 * The recorder itself pauses for real (MediaRecorder.pause), so the
 * paused span is absent from the clip too, not just from the clock:
 * the two always agree.
 */
internal class RecordTimer {
    /** Start of the current unpaused segment; null before [start]. */
    private var segmentStartMs: Long? = null

    /** Milliseconds banked by completed unpaused segments. */
    private var bankedMs: Long = 0L

    var isPaused: Boolean = false
        private set

    val isStarted: Boolean get() = segmentStartMs != null

    fun start(nowMs: Long) {
        segmentStartMs = nowMs
        bankedMs = 0L
        isPaused = false
    }

    /** Freeze the clock at its current value. No-op unless recording. */
    fun pause(nowMs: Long) {
        val since = segmentStartMs ?: return
        if (isPaused) return
        bankedMs += nowMs - since
        isPaused = true
    }

    /** Continue the clock from the frozen value. No-op unless paused. */
    fun resume(nowMs: Long) {
        if (!isPaused) return
        segmentStartMs = nowMs
        isPaused = false
    }

    /** Recorded milliseconds at [nowMs]; frozen while paused. */
    fun elapsedMs(nowMs: Long): Long {
        val since = segmentStartMs ?: return 0L
        return bankedMs + if (isPaused) 0L else nowMs - since
    }

    fun reset() {
        segmentStartMs = null
        bankedMs = 0L
        isPaused = false
    }
}

/** Longest press that still counts as a two-finger tap (not a hold). */
internal const val TWO_FINGER_TAP_MAX_MS = 500L

/**
 * A two-finger tap: at least two pointers went down together, none
 * travelled past touch slop (a swipe or drag is not a tap), and the
 * press was short. Pure so the rule is unit-testable (the Podcasts
 * player's predicate, minus its cover-art band: here the whole
 * recording screen is the target).
 */
internal fun isTwoFingerTap(
    maxPointers: Int,
    movedBeyondSlop: Boolean,
    durationMs: Long,
): Boolean =
    maxPointers >= 2 && !movedBeyondSlop &&
        durationMs in 0..TWO_FINGER_TAP_MAX_MS

/** What a completed press on the recording screen means. */
internal enum class RecordGesture {
    /** One finger: the long-standing tap to stop and send. */
    SINGLE_TAP,

    /** Two fingers: pause, or resume when already paused. */
    TWO_FINGER_TAP,
}

/**
 * Classify a completed press. A press a child control already
 * consumed (a button tap) is spoiled and means nothing here. A
 * two-finger press that is not a tap (a hold, a swipe) also means
 * nothing: with two fingers involved the app never sends, so a grip
 * or a fumbled pause cannot fire a clip off. A one-finger press is
 * the send tap whatever its duration or travel, exactly as the old
 * detectTapGestures(onTap) behaved.
 */
internal fun classifyRecordGesture(
    maxPointers: Int,
    movedBeyondSlop: Boolean,
    durationMs: Long,
    spoiled: Boolean,
): RecordGesture? = when {
    spoiled -> null
    isTwoFingerTap(maxPointers, movedBeyondSlop, durationMs) ->
        RecordGesture.TWO_FINGER_TAP
    maxPointers >= 2 -> null
    else -> RecordGesture.SINGLE_TAP
}

/**
 * Whether the level meter (the waveform) may be on screen and fed.
 * The meter is live audio feedback, so it belongs to the actively
 * recording state only: while paused it is hidden entirely and the
 * sampler does not read the paused recorder, so the meter's window
 * freezes along with the timer and the pre-pause shape is still
 * there when the recording resumes. Pure so the rule is
 * unit-testable; the recording screen and the sampler both key off
 * it.
 */
internal fun waveformVisible(paused: Boolean): Boolean = !paused
