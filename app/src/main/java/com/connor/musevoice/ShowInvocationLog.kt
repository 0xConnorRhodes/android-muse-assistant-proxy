package com.connor.musevoice

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionSession

/**
 * One recorded MuseVoiceSession.onShow call: the raw flags the
 * system delivered, every set flag bit decoded by name, the gate
 * decision taken, the full args Bundle rendered as text (v19), and
 * a wall-clock timestamp.
 */
internal data class ShowInvocation(
    val timestampMs: Long,
    val flags: Int,
    val sources: String,
    val decision: ShowDecision,
    val bundleText: String = "",
)

/**
 * The last [MAX_ENTRIES] onShow invocations, newest first, kept in
 * SharedPreferences so Connor can read on the real phone what each
 * trigger (power hold, handle long-press, corner swipe) actually
 * sent. Recording never changes the gate: the decision is computed
 * by ShowSourceGate exactly as before and only written down here.
 *
 * v18 proved the Pixel power hold sends flags=263 with no
 * SHOW_SOURCE_PUSH_TO_TALK, and flags alone cannot separate it
 * from the handle or the corner swipe. v19 therefore also records
 * the complete args Bundle and decodes every flag bit, so the
 * three triggers can be diffed field by field.
 */
internal object ShowInvocationLog {

    const val MAX_ENTRIES = 10

    private const val PREFS = "muse_voice"
    private const val KEY = "show_invocations"

    // Every show-flag constant in the current SDK
    // (VoiceInteractionSession, API 35/36), in bit order. Bit 256,
    // set by the Pixel power hold (flags=263), has NO constant in
    // either SDK: it decodes as UNKNOWN_BIT_256.
    private val KNOWN_BITS: List<Pair<Int, String>> = listOf(
        VoiceInteractionSession.SHOW_WITH_ASSIST to "SHOW_WITH_ASSIST",
        VoiceInteractionSession.SHOW_WITH_SCREENSHOT to "SHOW_WITH_SCREENSHOT",
        VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE to
            "SHOW_SOURCE_ASSIST_GESTURE",
        VoiceInteractionSession.SHOW_SOURCE_APPLICATION to
            "SHOW_SOURCE_APPLICATION",
        VoiceInteractionSession.SHOW_SOURCE_ACTIVITY to "SHOW_SOURCE_ACTIVITY",
        VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK to
            "SHOW_SOURCE_PUSH_TO_TALK",
        VoiceInteractionSession.SHOW_SOURCE_NOTIFICATION to
            "SHOW_SOURCE_NOTIFICATION",
        VoiceInteractionSession.SHOW_SOURCE_AUTOMOTIVE_SYSTEM_UI to
            "SHOW_SOURCE_AUTOMOTIVE_SYSTEM_UI",
    )

    /**
     * Every set bit in [flags] named against the SDK constants, in
     * bit order, joined with '+'. A set bit with no SDK constant is
     * rendered UNKNOWN_BIT_<value>. Zero flags decode as "none".
     */
    fun flagNames(flags: Int): String {
        if (flags == 0) return "none"
        val names = (0..30).mapNotNull { i ->
            val bit = 1 shl i
            if (flags and bit == 0) null
            else KNOWN_BITS.firstOrNull { it.first == bit }?.second
                ?: "UNKNOWN_BIT_$bit"
        }
        return if (names.isEmpty()) "none" else names.joinToString("+")
    }

    /** A Bundle value rendered readably on one line. */
    fun valueToString(value: Any?): String {
        val raw = when (value) {
            null -> "null"
            is Bundle -> renderEntries(bundleEntries(value))
            is IntArray -> value.joinToString(", ", "[", "]")
            is LongArray -> value.joinToString(", ", "[", "]")
            is ShortArray -> value.joinToString(", ", "[", "]")
            is ByteArray -> value.joinToString(", ", "[", "]")
            is BooleanArray -> value.joinToString(", ", "[", "]")
            is FloatArray -> value.joinToString(", ", "[", "]")
            is DoubleArray -> value.joinToString(", ", "[", "]")
            is CharArray -> value.joinToString(", ", "[", "]")
            is Array<*> -> value.joinToString(", ", "[", "]") {
                valueToString(it)
            }
            is Collection<*> -> value.joinToString(", ", "[", "]") {
                valueToString(it)
            }
            else -> value.toString()
        }
        return raw.replace("\n", "\\n")
    }

    /** "key=value; key=value" for [entries], or the empty marker. */
    fun renderEntries(entries: List<Pair<String, Any?>>): String =
        if (entries.isEmpty()) "(empty bundle)"
        else entries.joinToString("; ") { (k, v) -> "$k=${valueToString(v)}" }

    /** The Bundle's entries with keys sorted, for stable diffs. */
    @Suppress("DEPRECATION")
    fun bundleEntries(bundle: Bundle?): List<Pair<String, Any?>> {
        if (bundle == null) return emptyList()
        return bundle.keySet().sorted().map { key -> key to bundle.get(key) }
    }

    /** The full args Bundle of an onShow call, rendered as text. */
    fun renderBundle(bundle: Bundle?): String =
        renderEntries(bundleEntries(bundle))

    /** Newest first: [entry] at the head, capped at [MAX_ENTRIES]. */
    fun add(entries: List<ShowInvocation>, entry: ShowInvocation): List<ShowInvocation> =
        (listOf(entry) + entries).take(MAX_ENTRIES)

    // The bundle text rides as a fifth field, escaped ('\', '|',
    // newline) because bundle values can contain all three. v18
    // records have only four fields and decode with bundleText="".
    private fun escape(s: String): String = s
        .replace("\\", "\\\\")
        .replace("|", "\\|")
        .replace("\n", "\\n")

    private fun unescape(s: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> out.append('\n')
                    '|' -> out.append('|')
                    '\\' -> out.append('\\')
                    else -> out.append(s[i + 1])
                }
                i += 2
            } else {
                out.append(s[i])
                i++
            }
        }
        return out.toString()
    }

    /** One line per entry: timestamp|flags|sources|decision|bundle. */
    fun encode(entries: List<ShowInvocation>): String =
        entries.joinToString("\n") { e ->
            "${e.timestampMs}|${e.flags}|${e.sources}|${e.decision.name}|" +
                escape(e.bundleText)
        }

    fun decode(raw: String?): List<ShowInvocation> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val parts = line.split("|", limit = 5)
            if (parts.size < 4) return@mapNotNull null
            val ts = parts[0].toLongOrNull() ?: return@mapNotNull null
            val flags = parts[1].toIntOrNull() ?: return@mapNotNull null
            val decision = try {
                ShowDecision.valueOf(parts[3])
            } catch (_: IllegalArgumentException) {
                return@mapNotNull null
            }
            val bundleText =
                if (parts.size == 5) unescape(parts[4]) else ""
            ShowInvocation(ts, flags, parts[2], decision, bundleText)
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
