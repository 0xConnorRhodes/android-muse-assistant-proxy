package com.connor.musevoice.remote

import android.content.Context
import android.os.Build
import com.connor.musevoice.ServerSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant

/**
 * The command-result document the agent reads from the configured results
 * database (`sms:<command-id>`) to learn what actually happened to a
 * remote SMS command: the launcher's own delivery result only says the
 * broadcast was fired. Music Player's RemoteResults/ResultDocs pattern:
 * build the doc, PUT it, and queue it verbatim on-device when the write
 * cannot land (offline, PUT failed) so a later flush sends exactly what
 * was logged.
 *
 * Shape: {_id, type, id, action, status, reason?, device, receivedVia,
 * updatedAt} plus SMS specifics: `to` (destination number as received),
 * `body` (final body as sent — after any review-screen edit), `parts`
 * (part count) and `partResults` (raw per-part SmsManager result codes,
 * stored unsanitized). Statuses: received, awaiting_confirmation, sent,
 * failed, declined, expired, handed_off.
 */
object SmsResultDocs {

    const val TYPE = "command_result"
    const val RECEIVED_VIA = "muse_launcher"

    fun docId(commandId: String): String = "sms:$commandId"

    fun doc(
        commandId: String,
        action: String,
        status: String,
        reason: String?,
        to: String?,
        body: String?,
        parts: Int?,
        partResults: IntArray?,
        subscriptionId: Int?,
        updatedAtIso: String,
    ): JSONObject = JSONObject().apply {
        put("_id", docId(commandId))
        put("type", TYPE)
        put("id", commandId)
        put("action", action)
        put("status", status)
        if (!reason.isNullOrEmpty()) put("reason", reason)
        if (to != null) put("to", to)
        if (body != null) put("body", body)
        if (parts != null) put("parts", parts)
        if (partResults != null) put("partResults", JSONArray(partResults.toList()))
        if (subscriptionId != null) put("subscriptionId", subscriptionId)
        put("device", Build.MODEL ?: "phone")
        put("receivedVia", RECEIVED_VIA)
        put("updatedAt", updatedAtIso)
    }
}

object RemoteResults {

    /** Build, PUT, and queue-on-failure. Returns true when the doc landed. */
    suspend fun publish(
        context: Context,
        commandId: String,
        status: String,
        reason: String? = null,
        to: String? = null,
        body: String? = null,
        parts: Int? = null,
        partResults: IntArray? = null,
        subscriptionId: Int? = null,
    ): Boolean {
        val doc = SmsResultDocs.doc(
            commandId = commandId,
            action = SmsCommands.ACTION,
            status = status,
            reason = reason,
            to = to,
            body = body,
            parts = parts,
            partResults = partResults,
            subscriptionId = subscriptionId,
            updatedAtIso = nowIso(),
        )
        return publishDoc(context, doc)
    }

    suspend fun publishDoc(context: Context, doc: JSONObject): Boolean {
        val landed = withContext(Dispatchers.IO) { CouchHttp.putDoc(context, doc) }
        if (!landed) {
            CommandStore.queueResult(context, doc.getString("_id"), doc.toString())
        }
        return landed
    }

    /** Send everything earlier runs could not. Called on every command
     *  and on app open. */
    suspend fun flushPending(context: Context) {
        for (pending in CommandStore.queuedDocs(context)) {
            val doc = runCatching { JSONObject(pending.docJson) }.getOrNull() ?: continue
            if (CouchHttp.putDoc(context, doc)) {
                CommandStore.removeQueuedDoc(context, pending.docId)
            }
        }
    }

    fun nowIso(): String = Instant.now().toString()
}

/**
 * Minimal CouchDB client for the configured results database, following the Music
 * Player CouchApi semantics on the app's existing HttpURLConnection
 * stack (no new dependency): reads the current _rev through
 * _all_docs?keys= (GET-by-id paths with %2F get mangled by the Caddy
 * proxy), writes as GET-rev-then-PUT with one 409 retry. Network calls
 * run on Dispatchers.IO callers only.
 */
object CouchHttp {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000

    /** Unit tests point this at a closed local port so a queued doc can
     *  never leak toward the real database (the Music Player CouchApi
     *  pattern). Production always uses the null default. */
    internal var baseUrlOverride: String? = null

    private fun base(settings: ServerSettings): String =
        (baseUrlOverride ?: settings.couchUrl.value).trimEnd('/') + "/" + settings.couchDbName.value

    private fun authHeader(settings: ServerSettings): String {
        val raw = settings.couchUser.value + ":" + settings.couchPassword.value
        return "Basic " + android.util.Base64.encodeToString(raw.toByteArray(), android.util.Base64.NO_WRAP)
    }

    /** PUT a document, fetching its current _rev first and retrying once
     *  on a 409. Returns true on success. While no results database is
     *  configured there is nowhere to write: returns false and the
     *  caller keeps the document queued on-device. */
    fun putDoc(context: Context, doc: JSONObject): Boolean {
        val settings = ServerSettings(context)
        if (baseUrlOverride == null && !settings.couchConfigured()) return false
        val id = doc.getString("_id")
        val body = JSONObject(doc.toString())
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val rev = fetchRev(settings, id)
            if (rev != null) body.put("_rev", rev) else body.remove("_rev")
            val code = put(settings, id, body)
            if (code in 200..299) return true
            if (code != HttpURLConnection.HTTP_CONFLICT) return false
        }
        return false
    }

    private fun fetchRev(settings: ServerSettings, id: String): String? {
        val conn = open(settings, "${base(settings)}/_all_docs") ?: return null
        return try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use {
                it.write(JSONObject().put("keys", JSONArray().put(id)).toString().toByteArray())
            }
            if (conn.responseCode !in 200..299) return null
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val rows = JSONObject(text).optJSONArray("rows") ?: return null
            val row = rows.optJSONObject(0) ?: return null
            if (row.isNull("value")) return null // missing or deleted
            row.optJSONObject("value")?.optString("rev")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun put(settings: ServerSettings, id: String, doc: JSONObject): Int {
        val encodedId = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
        val conn = open(settings, "${base(settings)}/$encodedId") ?: return -1
        return try {
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(doc.toString().toByteArray()) }
            conn.responseCode
        } catch (_: IOException) {
            -1
        } finally {
            conn.disconnect()
        }
    }

    private fun open(settings: ServerSettings, url: String): HttpURLConnection? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.setRequestProperty("Authorization", authHeader(settings))
        conn
    } catch (_: Exception) {
        null
    }
}
