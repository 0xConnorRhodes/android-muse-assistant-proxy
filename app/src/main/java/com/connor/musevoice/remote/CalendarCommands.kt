package com.connor.musevoice.remote

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * The calendar_add remote command, the send_sms pattern: Muse Launcher
 * BROADCASTS the command JSON to [SmsCommandReceiver] (dispatched here
 * on `action`), this object inserts the event into Android's calendar
 * provider (CalendarContract), and Google Calendar sync carries it to
 * the real calendar — including guest invitations, which the app never
 * sends itself.
 *
 * This is the sanctioned on-device route to Connor's WORK Google
 * Calendar (user@example.com): the work account is never
 * connected to the agent through Google directly.
 *
 * Every outcome ends in a result document (see [CalendarResultDocs])
 * with doc id `cal:<command-id>` in the same assistant-results database
 * the SMS results use. Raw provider/exception text is recorded
 * unsanitized — the standing rule for Connor's own apps. Dedupe on
 * command_id reuses the SMS CommandStore: the first delivery of an id
 * consumes it; a redelivery re-publishes the stored result and never
 * inserts a second event.
 */
object CalendarCommands {

    private const val TAG = "CalendarCommands"

    /** The `action` field value that routes a command here. */
    const val ACTION = "calendar_add"

    /** Default calendar account and event timezone (the agent may omit both). */
    const val DEFAULT_ACCOUNT = "user@example.com"
    const val DEFAULT_TZ = "America/Chicago"

    /** Command JSON fields. */
    const val FIELD_COMMAND_ID = "command_id"
    const val FIELD_ACCOUNT = "account"
    const val FIELD_TITLE = "title"
    const val FIELD_START = "start"
    const val FIELD_END = "end"
    const val FIELD_TIMEZONE = "timezone"
    const val FIELD_LOCATION = "location"
    const val FIELD_DESCRIPTION = "description"
    const val FIELD_ATTENDEES = "attendees"

    /** Result statuses. `received` is the in-flight dedupe marker, the
     *  rest are terminal. Raw reasons ride the `reason` field. */
    const val RECEIVED = "received"
    const val INSERTED = "inserted"
    const val FAILED = "failed"
    const val CALENDAR_NOT_FOUND = "calendar_not_found"
    const val PERMISSION_MISSING = "permission_missing"

    /** The record stored per command (dedupe + re-publish on redelivery). */
    data class Command(
        val commandId: String,
        val account: String,
        val title: String,
        val startMs: Long,
        val endMs: Long,
        val timezone: String,
        val location: String?,
        val description: String?,
        val attendees: List<Attendee>,
    )

    data class Attendee(val name: String?, val email: String)

    /** The receiver entry. Never throws: every failure lands in a result
     *  document and/or a raw notification. */
    suspend fun execute(context: Context, cmdJson: String) = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        // Queued docs first, so this command's docs land after anything
        // still unsent (the SMS path's ordering guarantee).
        runCatching { RemoteResults.flushPending(ctx) }

        val cmd = try {
            JSONObject(cmdJson)
        } catch (e: Exception) {
            val reason = "malformed cmd: ${e.message ?: e.javaClass.simpleName}"
            Log.w(TAG, reason)
            SmsNotifier.notifyRaw(ctx, reason)
            return@withContext
        }

        val commandId = cmd.optString(FIELD_COMMAND_ID, "").trim()
        if (commandId.isEmpty()) {
            val reason = "cmd missing $FIELD_COMMAND_ID"
            Log.w(TAG, reason)
            SmsNotifier.notifyRaw(ctx, reason)
            return@withContext
        }

        // Dedupe on command_id (shared with SMS commands): a redelivered
        // id re-publishes its stored result and never inserts twice.
        val prior = CommandStore.record(ctx, commandId)
        if (prior != null) {
            val priorStatus = prior.optString("status")
            if (priorStatus in TERMINAL) {
                prior.optJSONObject("doc")?.let {
                    runCatching { RemoteResults.publishDoc(ctx, it) }
                    Log.i(TAG, "duplicate command $commandId ($priorStatus): stored result re-published")
                } ?: Log.i(TAG, "duplicate command $commandId ($priorStatus) ignored")
            } else {
                Log.i(TAG, "duplicate command $commandId still in flight ($priorStatus) — ignored")
            }
            return@withContext
        }

        val account = cmd.optString(FIELD_ACCOUNT, "").trim().ifEmpty { DEFAULT_ACCOUNT }
        val title = cmd.optString(FIELD_TITLE, "")
        val timezone = cmd.optString(FIELD_TIMEZONE, "").trim().ifEmpty { DEFAULT_TZ }
        val location = cmd.optString(FIELD_LOCATION, "").trim().ifEmpty { null }
        val description = cmd.optString(FIELD_DESCRIPTION, "").trim().ifEmpty { null }

        if (title.isBlank()) {
            finalize(ctx, commandId, FAILED, reason = "$FIELD_TITLE missing", account = account)
            return@withContext
        }

        val zone = try {
            ZoneId.of(timezone)
        } catch (e: Exception) {
            finalize(
                ctx, commandId, FAILED,
                reason = "unknown timezone '$timezone': ${e.message ?: e.javaClass.simpleName}",
                account = account, title = title,
            )
            return@withContext
        }

        val startMs = try {
            parseEpochMs(jsonValue(cmd, FIELD_START), zone)
        } catch (e: Exception) {
            finalize(
                ctx, commandId, FAILED,
                reason = "bad $FIELD_START '${jsonValue(cmd, FIELD_START)}': ${e.message ?: e.javaClass.simpleName}",
                account = account, title = title, timezone = timezone,
            )
            return@withContext
        }
        val endMs = try {
            parseEpochMs(jsonValue(cmd, FIELD_END), zone)
        } catch (e: Exception) {
            finalize(
                ctx, commandId, FAILED,
                reason = "bad $FIELD_END '${jsonValue(cmd, FIELD_END)}': ${e.message ?: e.javaClass.simpleName}",
                account = account, title = title, timezone = timezone, startMs = startMs,
            )
            return@withContext
        }
        if (endMs <= startMs) {
            finalize(
                ctx, commandId, FAILED,
                reason = "end ($endMs) not after start ($startMs)",
                account = account, title = title, timezone = timezone, startMs = startMs, endMs = endMs,
            )
            return@withContext
        }

        val attendees = try {
            parseAttendees(cmd.optJSONArray(FIELD_ATTENDEES))
        } catch (e: Exception) {
            finalize(
                ctx, commandId, FAILED,
                reason = "bad $FIELD_ATTENDEES: ${e.message ?: e.javaClass.simpleName}",
                account = account, title = title, timezone = timezone, startMs = startMs, endMs = endMs,
            )
            return@withContext
        }

        val command = Command(
            commandId = commandId, account = account, title = title,
            startMs = startMs, endMs = endMs, timezone = timezone,
            location = location, description = description, attendees = attendees,
        )

        // In-flight marker BEFORE any provider write: a concurrent
        // redelivery of this id is ignored, never a double insert.
        CommandStore.setRecord(ctx, commandId, RECEIVED, null)
        runCatching {
            RemoteResults.publishDoc(ctx, doc(command, RECEIVED, reason = null, eventId = null))
        }

        // Missing calendar permissions: do not touch the provider,
        // report permission_missing, and put the re-grant prompt in
        // the shade — the result doc alone reached no one, and the
        // command died silently until Connor found the toggle by hand.
        // The notification names the missing permissions raw and opens
        // the settings screen, which asks on open. Background-start
        // limits rule out a dialog from here; the notification IS the
        // surface.
        val missing = listOf(
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
        ).filter {
            ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            val reason = missing.joinToString(", ") { "$it not granted" }
            SmsNotifier.notifyCalendarRegrant(ctx, reason)
            finalize(
                ctx, commandId, PERMISSION_MISSING,
                reason = reason,
                command = command,
            )
            return@withContext
        }

        insertEvent(ctx, command)
    }

    /**
     * Resolves the calendar by ACCOUNT NAME and inserts the event plus
     * its attendee rows. Only calendars whose account_name equals the
     * command's account are considered — never a guess from another
     * account; no match is a calendar_not_found result. Among the
     * account's calendars the primary owned one wins (ownerAccount ==
     * account, visible), else the same order the calendar list app
     * shows.
     */
    private fun insertEvent(context: Context, command: Command) {
        val ctx = context.applicationContext
        val resolver = ctx.contentResolver
        try {
            val calendarId = resolveCalendarId(resolver, command.account)
                ?: run {
                    finalize(
                        ctx, command.commandId, CALENDAR_NOT_FOUND,
                        reason = "no calendar with account_name=${command.account}",
                        command = command,
                    )
                    return
                }

            val eventValues = android.content.ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.TITLE, command.title)
                put(CalendarContract.Events.DTSTART, command.startMs)
                put(CalendarContract.Events.DTEND, command.endMs)
                put(CalendarContract.Events.EVENT_TIMEZONE, command.timezone)
                put(CalendarContract.Events.EVENT_END_TIMEZONE, command.timezone)
                put(CalendarContract.Events.ORGANIZER, command.account)
                command.location?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
                command.description?.let { put(CalendarContract.Events.DESCRIPTION, it) }
            }
            val eventUri = resolver.insert(CalendarContract.Events.CONTENT_URI, eventValues)
                ?: throw IllegalStateException("provider insert returned null for event")
            val eventId = ContentUris.parseId(eventUri)

            // Attendee rows; Google Calendar sync sends the invitations
            // when the event uploads — this app sends no email itself.
            var attendeeError: String? = null
            for (attendee in command.attendees) {
                val attendeeValues = android.content.ContentValues().apply {
                    put(CalendarContract.Attendees.EVENT_ID, eventId)
                    put(CalendarContract.Attendees.ATTENDEE_NAME, attendee.name)
                    put(CalendarContract.Attendees.ATTENDEE_EMAIL, attendee.email)
                    put(CalendarContract.Attendees.ATTENDEE_RELATIONSHIP,
                        CalendarContract.Attendees.RELATIONSHIP_ATTENDEE)
                    put(CalendarContract.Attendees.ATTENDEE_TYPE,
                        CalendarContract.Attendees.TYPE_REQUIRED)
                    put(CalendarContract.Attendees.ATTENDEE_STATUS,
                        CalendarContract.Attendees.ATTENDEE_STATUS_INVITED)
                }
                try {
                    resolver.insert(CalendarContract.Attendees.CONTENT_URI, attendeeValues)
                } catch (e: Exception) {
                    // The event exists; record the row failure raw, stay
                    // truthful with status inserted.
                    attendeeError = (attendeeError?.let { "$it; " } ?: "") +
                        "attendee ${attendee.email}: ${e.javaClass.simpleName}: ${e.message ?: "no message"}"
                }
            }

            finalize(
                ctx, command.commandId, INSERTED,
                reason = attendeeError,
                command = command,
                eventId = eventId,
            )
        } catch (e: Exception) {
            val reason = "${e.javaClass.simpleName}: ${e.message ?: "no message"}"
            Log.w(TAG, "insert failed: id=${command.commandId} $reason")
            finalize(ctx, command.commandId, FAILED, reason = reason, command = command)
        }
    }

    /** The calendar id for [account]: calendars with this account_name
     *  only, preferring the account's own visible primary. Returns null
     *  when the account has no calendars at all. */
    internal fun resolveCalendarId(resolver: android.content.ContentResolver, account: String): Long? {
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.OWNER_ACCOUNT,
            CalendarContract.Calendars.VISIBLE,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Calendars.IS_PRIMARY,
        )
        resolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            "${CalendarContract.Calendars.ACCOUNT_NAME}=?",
            arrayOf(account),
            null,
        )?.use { cursor ->
            var best: Long? = null
            var bestScore = -1
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val owner = cursor.getString(2) ?: ""
                val visible = cursor.getInt(3)
                val access = cursor.getInt(4)
                val primary = cursor.getInt(5)
                // Deterministic pick within the account, the calendar
                // list app's order: the account's own calendar first,
                // then primary, then visible, then writable access as
                // the tie-break. Weights far exceed access_level's 0-700
                // range so the earlier criteria always win.
                val score = (if (owner == account) 10_000 else 0) +
                    (if (primary != 0) 1_000 else 0) +
                    (if (visible != 0) 100 else 0) +
                    access
                if (best == null || score > bestScore) {
                    best = id
                    bestScore = score
                }
            }
            return best
        }
        return null
    }

    /**
     * The single finalizer: builds the result document, PUTs it (queued
     * verbatim when the write cannot land), and stores it as the
     * command's record so a redelivery re-publishes exactly what was
     * reported. Same shape as the SMS finalizer.
     */
    private fun finalize(
        context: Context,
        commandId: String,
        status: String,
        reason: String?,
        account: String? = null,
        title: String? = null,
        timezone: String? = null,
        startMs: Long? = null,
        endMs: Long? = null,
        command: Command? = null,
        eventId: Long? = null,
    ) {
        val ctx = context.applicationContext
        val doc = if (command != null) {
            doc(command, status, reason, eventId)
        } else {
            docPartial(commandId, account, title, timezone, startMs, endMs, status, reason, eventId)
        }
        CommandStore.setRecord(ctx, commandId, status, doc)
        // Queue FIRST, then flush (the SMS ordering: durable even when
        // the process dies mid-write).
        CommandStore.queueResult(ctx, doc.getString("_id"), doc.toString())
        CoroutineScope(Dispatchers.IO).launch {
            val landed = runCatching { CouchHttp.putDoc(ctx, doc) }.getOrDefault(false)
            if (landed) CommandStore.removeQueuedDoc(ctx, doc.getString("_id"))
        }
    }

    /** Terminal statuses: a redelivery re-publishes the stored doc. */
    val TERMINAL = setOf(INSERTED, FAILED, CALENDAR_NOT_FOUND, PERMISSION_MISSING)

    // -- result documents ------------------------------------------------

    /** Doc id in the assistant-results store. */
    fun docId(commandId: String): String = "cal:$commandId"

    fun doc(command: Command, status: String, reason: String?, eventId: Long?): JSONObject =
        docPartial(
            commandId = command.commandId,
            account = command.account,
            title = command.title,
            timezone = command.timezone,
            startMs = command.startMs,
            endMs = command.endMs,
            status = status,
            reason = reason,
            eventId = eventId,
            location = command.location,
            description = command.description,
            attendeeCount = command.attendees.size,
        )

    private fun docPartial(
        commandId: String,
        account: String?,
        title: String?,
        timezone: String?,
        startMs: Long?,
        endMs: Long?,
        status: String,
        reason: String?,
        eventId: Long?,
        location: String? = null,
        description: String? = null,
        attendeeCount: Int? = null,
    ): JSONObject = JSONObject().apply {
        put("_id", docId(commandId))
        put("type", SmsResultDocs.TYPE)
        put("id", commandId)
        put("action", ACTION)
        put("status", status)
        if (!reason.isNullOrEmpty()) put("reason", reason)
        if (account != null) put("account", account)
        if (!title.isNullOrEmpty()) put("title", title)
        if (startMs != null) put("start", startMs)
        if (endMs != null) put("end", endMs)
        if (timezone != null) put("timezone", timezone)
        if (location != null) put("location", location)
        if (description != null) put("description", description)
        if (attendeeCount != null) put("attendeeCount", attendeeCount)
        if (eventId != null) put("eventId", eventId)
        put("device", android.os.Build.MODEL ?: "phone")
        put("receivedVia", SmsResultDocs.RECEIVED_VIA)
        put("updatedAt", RemoteResults.nowIso())
    }

    // -- parsing ---------------------------------------------------------

    /** A JSON field's raw string form (numbers keep their literal). */
    internal fun jsonValue(cmd: JSONObject, field: String): String {
        val v = cmd.opt(field) ?: return ""
        return if (v == JSONObject.NULL) "" else v.toString()
    }

    /**
     * start/end accept epoch milliseconds (JSON number or numeric
     * string) or an ISO timestamp: with offset/Z parsed as an instant,
     * otherwise as LOCAL time in the command's timezone.
     */
    internal fun parseEpochMs(raw: String, zone: ZoneId): Long {
        val s = raw.trim()
        if (s.isEmpty()) throw IllegalArgumentException("empty timestamp")
        if (s.matches(Regex("-?\\d+"))) return s.toLong()
        try {
            return OffsetDateTime.parse(s).toInstant().toEpochMilli()
        } catch (_: Exception) {
            // fall through
        }
        try {
            return Instant.parse(s).toEpochMilli()
        } catch (_: Exception) {
            // fall through
        }
        return LocalDateTime.parse(s).atZone(zone).toInstant().toEpochMilli()
    }

    /** attendees: [{name?, email}] — name optional, email required. */
    internal fun parseAttendees(arr: JSONArray?): List<Attendee> {
        if (arr == null) return emptyList()
        val out = mutableListOf<Attendee>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
                ?: throw IllegalArgumentException("attendee $i is not an object")
            val email = o.optString("email", "").trim()
            if (email.isEmpty()) throw IllegalArgumentException("attendee $i missing email")
            val name = o.optString("name", "").trim().ifEmpty { null }
            out.add(Attendee(name, email))
        }
        return out
    }
}
