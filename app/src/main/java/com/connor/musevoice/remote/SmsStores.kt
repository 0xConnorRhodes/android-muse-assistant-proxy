package com.connor.musevoice.remote

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * On-device persistence for the SMS proxy, all in SharedPreferences
 * (the Clock cmdId-dedupe / Music Player CommandLog pattern: no schema,
 * durable across process death, pruned as it grows). One object per
 * concern:
 *
 *  - [CommandStore]: the per-command record (dedupe + the doc to
 *    re-publish on redelivery), pending confirmation sends, per-part
 *    send tracking, queued result docs that could not reach CouchDB,
 *    and the failure records the failure screen shows.
 *
 *  - [NoAskStore]: the send policy — individual phone numbers that
 *    send immediately without confirmation. Per NUMBER, never per
 *    contact: a contact with several numbers has each number
 *    classified separately. Starts EMPTY on first install; nothing
 *    seeds it.
 *
 * Every method is thread-safe: the command receiver runs on Dispatchers.IO
 * while the sent-intent / decision receivers run on the main thread.
 */

/** The status lifecycle recorded per command (also the result doc's
 *  `status` field). `sending` / `handing_off` are in-flight markers so a
 *  redelivered command_id can never double-send. */
object SmsStatus {
    const val RECEIVED = "received"
    const val AWAITING_CONFIRMATION = "awaiting_confirmation"
    const val SENDING = "sending"
    const val SENT = "sent"
    const val FAILED = "failed"
    const val DECLINED = "declined"
    const val EXPIRED = "expired"
    const val HANDING_OFF = "handing_off"
    const val HANDED_OFF = "handed_off"

    /** Redelivery on a finished command returns its stored result; on an
     *  in-flight one it does nothing (the work is already underway). */
    val TERMINAL = setOf(SENT, FAILED, DECLINED, EXPIRED, HANDED_OFF)
}

object CommandStore {
    private const val PREFS = "sms_commands"
    private const val KEY_RECORDS = "records_json"
    private const val KEY_PENDING = "pending_json"
    private const val KEY_QUEUED_DOCS = "queued_docs_json"
    private const val KEY_FAILURES = "failures_json"
    private const val KEY_SEND_SEQ = "send_seq"

    private const val PARTS_PREFIX = "parts:"
    private const val FAILURE_PREFIX = "failure:"

    /** Records and failure rows older than this are pruned on write. */
    private const val TTL_MS = 7 * 24 * 60 * 60 * 1000L

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private inline fun <T> locked(ctx: Context, block: () -> T): T =
        synchronized(prefs(ctx)) { block() }

    // -- per-command records (dedupe) ---------------------------------

    /** The stored record for [commandId], or null when the command was
     *  never seen. Shape: {status, doc?} — doc is the terminal result
     *  document, kept so a redelivery can re-publish what was already
     *  reported instead of doing the work again. */
    fun record(ctx: Context, commandId: String): JSONObject? =
        locked(ctx) {
            JSONObject(prefs(ctx).getString(KEY_RECORDS, "{}"))
                .optJSONObject(commandId)
        }

    fun setRecord(ctx: Context, commandId: String, status: String, doc: JSONObject?) =
        locked(ctx) {
            val all = JSONObject(prefs(ctx).getString(KEY_RECORDS, "{}"))
            val rec = JSONObject().put("status", status).put("at", System.currentTimeMillis())
            if (doc != null) rec.put("doc", doc)
            all.put(commandId, rec)
            prune(all)
            prefs(ctx).edit().putString(KEY_RECORDS, all.toString()).apply()
        }

    /** Drops terminal records past [TTL_MS]; in-flight markers stay (a
     *  week-old "sending" means the phone died mid-send — keep the
     *  dedupe so a replay cannot resurrect it). */
    private fun prune(all: JSONObject) {
        val cutoff = System.currentTimeMillis() - TTL_MS
        val keys = all.keys().asSequence().toList()
        for (k in keys) {
            val rec = all.optJSONObject(k) ?: continue
            val status = rec.optString("status")
            if (status in SmsStatus.TERMINAL && rec.optLong("at", 0) < cutoff) all.remove(k)
        }
    }

    // -- pending confirmation sends ------------------------------------

    data class PendingSend(
        val commandId: String,
        val to: String,
        val body: String,
        val subscriptionId: Int?,
        val receivedAt: Long,
        val expiresAt: Long,
    ) {
        fun toJson() = JSONObject()
            .put("commandId", commandId)
            .put("to", to)
            .put("body", body)
            .put("subscriptionId", subscriptionId ?: JSONObject.NULL)
            .put("receivedAt", receivedAt)
            .put("expiresAt", expiresAt)

        companion object {
            fun fromJson(o: JSONObject) = PendingSend(
                commandId = o.getString("commandId"),
                to = o.getString("to"),
                body = o.getString("body"),
                subscriptionId = if (o.isNull("subscriptionId")) null else o.getInt("subscriptionId"),
                receivedAt = o.getLong("receivedAt"),
                expiresAt = o.getLong("expiresAt"),
            )
        }
    }

    fun addPending(ctx: Context, send: PendingSend) = locked(ctx) {
        val arr = JSONArray(prefs(ctx).getString(KEY_PENDING, "[]"))
        arr.put(send.toJson())
        prefs(ctx).edit().putString(KEY_PENDING, arr.toString()).apply()
    }

    fun pendingSends(ctx: Context): List<PendingSend> = locked(ctx) {
        val arr = JSONArray(prefs(ctx).getString(KEY_PENDING, "[]"))
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(PendingSend::fromJson) }
    }

    fun getPending(ctx: Context, commandId: String): PendingSend? =
        pendingSends(ctx).firstOrNull { it.commandId == commandId }

    fun removePending(ctx: Context, commandId: String) = locked(ctx) {
        val arr = JSONArray(prefs(ctx).getString(KEY_PENDING, "[]"))
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("commandId") != commandId) out.put(o)
        }
        prefs(ctx).edit().putString(KEY_PENDING, out.toString()).apply()
    }

    /** Review-screen edit: changes only the body of a still-pending send. */
    fun updatePendingBody(ctx: Context, commandId: String, newBody: String) = locked(ctx) {
        val arr = JSONArray(prefs(ctx).getString(KEY_PENDING, "[]"))
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("commandId") == commandId) {
                o.put("body", newBody)
                prefs(ctx).edit().putString(KEY_PENDING, arr.toString()).apply()
                return@locked
            }
        }
    }

    // -- per-part send tracking -----------------------------------------
    // SmsManager reports each part of a multipart send through its own
    // sent PendingIntent. The parts record holds the final body, total
    // count, and per-part raw codes; the send counts as sent only when
    // every part reports RESULT_OK.

    data class PartsRecord(
        val total: Int,
        val to: String,
        val body: String,
        val subscriptionId: Int?,
        val codes: IntArray,
        var errorCodes: Map<Int, Int>,
    ) {
        fun complete(): Boolean = codes.all { it != 0 }
        fun allOk(): Boolean = codes.all { it == Activity.RESULT_OK }

        /** Raw reason line: every non-OK part with its code name and
         *  number, verbatim — the app UI never wraps these. */
        fun failureReason(): String = codes.mapIndexed { i, code ->
            if (code != Activity.RESULT_OK && code != 0) {
                val name = codeName(code)
                val extra = errorCodes[i]
                "part ${i + 1}/$total $name ($code)" +
                    (if (extra != null) " errorCode=$extra" else "")
            } else {
                null
            }
        }.filterNotNull().joinToString("; ")

        companion object {
            fun codeName(code: Int): String = when (code) {
                Activity.RESULT_OK -> "RESULT_OK"
                SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "RESULT_ERROR_GENERIC_FAILURE"
                SmsManager.RESULT_ERROR_RADIO_OFF -> "RESULT_ERROR_RADIO_OFF"
                SmsManager.RESULT_ERROR_NULL_PDU -> "RESULT_ERROR_NULL_PDU"
                SmsManager.RESULT_ERROR_NO_SERVICE -> "RESULT_ERROR_NO_SERVICE"
                else -> "RESULT_$code"
            }

            fun toJson(r: PartsRecord) = JSONObject()
                .put("total", r.total)
                .put("to", r.to)
                .put("body", r.body)
                .put("subscriptionId", r.subscriptionId ?: JSONObject.NULL)
                .put("codes", JSONArray(r.codes.map { if (it == 0) JSONObject.NULL else it }))
                .put("errorCodes", JSONObject().apply { r.errorCodes.forEach { (k, v) -> put(k.toString(), v) } })

            fun fromJson(id: String, o: JSONObject): PartsRecord {
                val codes = o.optJSONArray("codes") ?: JSONArray()
                val errs = o.optJSONObject("errorCodes") ?: JSONObject()
                return PartsRecord(
                    total = o.getInt("total"),
                    to = o.getString("to"),
                    body = o.getString("body"),
                    subscriptionId = if (o.isNull("subscriptionId")) null else o.getInt("subscriptionId"),
                    codes = IntArray(codes.length()) { if (codes.isNull(it)) 0 else codes.optInt(it, 0) },
                    errorCodes = errs.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let { it to errs.optInt(k) } }.toMap(),
                )
            }
        }
    }

    /** A fresh monotonic send sequence number: PendingIntent request codes
     *  must never repeat across sends (Intent.filterEquals ignores extras,
     *  so an equal request code + component would reuse the first send's
     *  PendingIntent and misattribute its part results). */
    fun nextSendSeq(ctx: Context): Int = locked(ctx) {
        val next = prefs(ctx).getInt(KEY_SEND_SEQ, 0) + 1
        prefs(ctx).edit().putInt(KEY_SEND_SEQ, next).apply()
        next
    }

    /** Creates the empty tracking record; [codes] are 0 until each part's
     *  sent intent reports in. */
    fun beginParts(ctx: Context, seq: Int, commandId: String, total: Int, to: String, body: String, subscriptionId: Int?) =
        locked(ctx) {
            val rec = PartsRecord(total, to, body, subscriptionId, IntArray(total) { 0 }, emptyMap())
            prefs(ctx).edit().putString(PARTS_PREFIX + seq, rec.withId(commandId).toString()).apply()
        }

    private fun PartsRecord.withId(id: String): JSONObject =
        PartsRecord.toJson(this).put("commandId", id)

    /** Records one part's raw result; returns the finished record (with
     *  [commandId]) once every part has reported, else null. */
    fun recordPart(
        ctx: Context,
        seq: Int,
        part: Int,
        code: Int,
        errorCode: Int?,
    ): Pair<String, PartsRecord>? = locked(ctx) {
        val key = PARTS_PREFIX + seq
        val raw = prefs(ctx).getString(key, null) ?: return@locked null
        val o = JSONObject(raw)
        val rec = PartsRecord.fromJson(o.optString("commandId"), o)
        if (part < 0 || part >= rec.total) return@locked null
        rec.codes[part] = code
        if (errorCode != null && errorCode != Int.MIN_VALUE) {
            rec.errorCodes = rec.errorCodes + (part to errorCode)
        }
        o.put("codes", PartsRecord.toJson(rec).getJSONArray("codes"))
        o.put("errorCodes", PartsRecord.toJson(rec).getJSONObject("errorCodes"))
        prefs(ctx).edit().putString(key, o.toString()).apply()
        if (rec.complete()) {
            prefs(ctx).edit().remove(key).apply()
            o.optString("commandId") to rec
        } else {
            null
        }
    }

    // -- result docs that could not reach CouchDB yet --------------------
    // Built once, persisted verbatim, flushed later (next command or app
    // open) — the Music Player re-ship-until-confirmed pattern, so a
    // rebuild can never disagree with what was logged.

    data class PendingDoc(val docId: String, val docJson: String)

    fun queueResult(ctx: Context, docId: String, docJson: String) = locked(ctx) {
        val arr = JSONArray(prefs(ctx).getString(KEY_QUEUED_DOCS, "[]"))
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") != docId) out.put(o)
        }
        out.put(JSONObject().put("id", docId).put("doc", docJson))
        prefs(ctx).edit().putString(KEY_QUEUED_DOCS, out.toString()).apply()
    }

    fun queuedDocs(ctx: Context): List<PendingDoc> = locked(ctx) {
        val arr = JSONArray(prefs(ctx).getString(KEY_QUEUED_DOCS, "[]"))
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let {
                val id = it.optString("id")
                val doc = it.optString("doc")
                if (id.isNotBlank() && doc.isNotBlank()) PendingDoc(id, doc) else null
            }
        }
    }

    fun removeQueuedDoc(ctx: Context, docId: String) = locked(ctx) {
        val arr = JSONArray(prefs(ctx).getString(KEY_QUEUED_DOCS, "[]"))
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") != docId) out.put(o)
        }
        prefs(ctx).edit().putString(KEY_QUEUED_DOCS, out.toString()).apply()
    }

    // -- failure records (what the failure screen shows) -----------------

    data class FailureRecord(
        val commandId: String,
        val to: String,
        val body: String,
        val reason: String,
    ) {
        fun toJson() = JSONObject()
            .put("commandId", commandId).put("to", to)
            .put("body", body).put("reason", reason)
            .put("at", System.currentTimeMillis())

        companion object {
            fun fromJson(o: JSONObject) = FailureRecord(
                commandId = o.optString("commandId"),
                to = o.optString("to"),
                body = o.optString("body"),
                reason = o.optString("reason"),
            )
        }
    }

    fun saveFailure(ctx: Context, record: FailureRecord) = locked(ctx) {
        val ids = JSONArray(prefs(ctx).getString(KEY_FAILURES, "[]"))
        ids.put(record.commandId)
        while (ids.length() > 10) ids.remove(0)
        prefs(ctx).edit()
            .putString(KEY_FAILURES, ids.toString())
            .putString(FAILURE_PREFIX + record.commandId, record.toJson().toString())
            .apply()
    }

    fun getFailure(ctx: Context, commandId: String): FailureRecord? = locked(ctx) {
        prefs(ctx).getString(FAILURE_PREFIX + commandId, null)
            ?.let { runCatching { FailureRecord.fromJson(JSONObject(it)) }.getOrNull() }
    }

    fun newCommandId(): String = UUID.randomUUID().toString()
}

object NoAskStore {
    private const val PREFS = "sms_no_ask"
    private const val KEY_ENTRIES = "entries_json"

    data class Entry(
        val digits: String,
        val display: String,
        val contactName: String,
        val addedAt: Long,
    ) {
        fun toJson() = JSONObject()
            .put("digits", digits).put("display", display)
            .put("contactName", contactName).put("addedAt", addedAt)

        companion object {
            fun fromJson(o: JSONObject) = Entry(
                digits = o.optString("digits"),
                display = o.optString("display"),
                contactName = o.optString("contactName"),
                addedAt = o.optLong("addedAt"),
            )
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Everything but the digits: "+1 (555) 123-4567" -> "15551234567". */
    fun normalize(number: String): String = number.filter { it.isDigit() }

    fun entries(ctx: Context): List<Entry> {
        val raw = prefs(ctx).getString(KEY_ENTRIES, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(Entry::fromJson) }
    }

    fun add(ctx: Context, entry: Entry) {
        val current = entries(ctx).filter { it.digits != entry.digits }
        val updated = current + entry
        val arr = JSONArray()
        updated.forEach { arr.put(it.toJson()) }
        prefs(ctx).edit().putString(KEY_ENTRIES, arr.toString()).apply()
    }

    fun remove(ctx: Context, digits: String) {
        val updated = entries(ctx).filter { it.digits != digits }
        val arr = JSONArray()
        updated.forEach { arr.put(it.toJson()) }
        prefs(ctx).edit().putString(KEY_ENTRIES, arr.toString()).apply()
    }

    fun contains(ctx: Context, digits: String): Boolean =
        entries(ctx).any { matches(digits, it.digits) }

    /**
     * Per-number matching: exact digit equality, or a national-form
     * contact entry that is the suffix of an E.164 destination (or vice
     * versa) with at least [MIN_SUFFIX_DIGITS] digits — the same loose
     * comparison PhoneNumberUtils does, without needing a locale. Numbers
     * shorter than that never match on suffix, so short codes stay exact.
     */
    fun matches(destinationDigits: String, entryDigits: String): Boolean {
        if (destinationDigits.isEmpty() || entryDigits.isEmpty()) return false
        if (destinationDigits == entryDigits) return true
        val (longer, shorter) =
            if (destinationDigits.length >= entryDigits.length) destinationDigits to entryDigits
            else entryDigits to destinationDigits
        return shorter.length >= MIN_SUFFIX_DIGITS && longer.endsWith(shorter)
    }

    private const val MIN_SUFFIX_DIGITS = 7
}
