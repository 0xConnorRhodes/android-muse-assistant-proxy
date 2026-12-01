package com.connor.musevoice

import android.content.Context

/**
 * One recorded MuseVoiceSession.onShow call (v18 diagnostic): the
 * raw flags the system delivered, the decoded source names, and the
 * gate decision taken, with a wall-clock timestamp.
 */
internal data class ShowInvocation(
    val timestampMs: Long,
    val flags: Int,
    val sources: String,
    val decision: ShowDecision,
)

/**
 * The last [MAX_ENTRIES] onShow invocations, newest first, kept in
 * SharedPreferences so Connor can read on the real phone what each
 * trigger (power hold, handle long-press, corner swipe) actually
 * sent. v16 and v17 both shipped on assumptions about those flags;
 * this log is the ground truth. Recording never changes the gate:
 * the decision is computed by ShowSourceGate exactly as before and
 * only written down here.
 */
internal object ShowInvocationLog {

    const val MAX_ENTRIES = 10

    private const val PREFS = "muse_voice"
    private const val KEY = "show_invocations"

    /** Newest first: [entry] at the head, capped at [MAX_ENTRIES]. */
    fun add(entries: List<ShowInvocation>, entry: ShowInvocation): List<ShowInvocation> =
        (listOf(entry) + entries).take(MAX_ENTRIES)

    /** One line per entry: timestamp|flags|sources|decision. The
     *  sources string never contains '|' (names joined with '+'). */
    fun encode(entries: List<ShowInvocation>): String =
        entries.joinToString("\n") { e ->
            "${e.timestampMs}|${e.flags}|${e.sources}|${e.decision.name}"
        }

    fun decode(raw: String?): List<ShowInvocation> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val parts = line.split("|")
            if (parts.size != 4) return@mapNotNull null
            val ts = parts[0].toLongOrNull() ?: return@mapNotNull null
            val flags = parts[1].toIntOrNull() ?: return@mapNotNull null
            val decision = try {
                ShowDecision.valueOf(parts[3])
            } catch (_: IllegalArgumentException) {
                return@mapNotNull null
            }
            ShowInvocation(ts, flags, parts[2], decision)
        }.take(MAX_ENTRIES)
    }

    fun record(context: Context, entry: ShowInvocation) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = add(decode(prefs.getString(KEY, null)), entry)
        prefs.edit().putString(KEY, encode(updated)).apply()
    }

    fun read(context: Context): List<ShowInvocation> =
        decode(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, null)
        )
}
