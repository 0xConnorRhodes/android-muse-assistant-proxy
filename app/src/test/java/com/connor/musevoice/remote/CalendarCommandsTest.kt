package com.connor.musevoice.remote

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CalendarContract
import androidx.test.core.app.ApplicationProvider
import com.connor.musevoice.R
import com.connor.musevoice.SettingsActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The calendar_add command pipeline against Robolectric: routing by
 * action, provider insert (event + attendee rows), result documents
 * (cal:<id>), dedupe on command_id, calendar_not_found,
 * permission_missing, and raw failure reasons. CouchHttp is pointed at
 * a closed local port so docs queue verbatim instead of touching any
 * network (the SmsProxyTest pattern), and a fake content provider
 * stands in for the calendar provider.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CalendarCommandsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val provider = FakeCalendarProvider()

    @Before
    fun setUp() {
        CouchHttp.baseUrlOverride = "http://127.0.0.1:1"
        context.getSharedPreferences("sms_commands", Context.MODE_PRIVATE).edit().clear().commit()
        val app = shadowOf(context.applicationContext as Application)
        app.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.denyPermissions(
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
        )
        ShadowContentResolver.registerProviderInternal(CalendarContract.AUTHORITY, provider)
    }

    @After
    fun tearDown() {
        CouchHttp.baseUrlOverride = null
    }

    private fun grantCalendar() {
        shadowOf(context.applicationContext as Application).grantPermissions(
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
        )
    }

    private fun exec(json: String) = runBlocking { CalendarCommands.execute(context, json) }

    private fun route(json: String) = runBlocking { ProxyCommands.execute(context, json) }

    /** A calendar_add command for the work account. Attendees stay
     *  empty or Connor-only (the standing test rule). */
    private fun command(
        id: String = "c1111111-2222-3333-4444-555555555555",
        account: String = "user@example.com",
        title: String = "TEST: proxy calendar insert",
        start: Any = "2026-01-15T14:00:00",
        end: Any = 1768516800000L,
        extra: String = "",
    ): String {
        val startJson = if (start is Number) start.toString() else "\"$start\""
        val endJson = if (end is Number) end.toString() else "\"$end\""
        val fields = StringBuilder()
            .append("\"command_id\":\"").append(id).append("\"")
            .append(",\"action\":\"").append(CalendarCommands.ACTION).append("\"")
            .append(",\"account\":\"").append(account).append("\"")
            .append(",\"title\":\"").append(title).append("\"")
            .append(",\"start\":").append(startJson)
            .append(",\"end\":").append(endJson)
        if (extra.isNotEmpty()) fields.append(",").append(extra)
        return "{" + fields + "}"
    }

    private fun record(commandId: String): JSONObject? =
        CommandStore.record(context, commandId)?.optJSONObject("doc")

    private fun queuedDoc(commandId: String): JSONObject? =
        CommandStore.queuedDocs(context)
            .firstOrNull { it.docId == CalendarCommands.docId(commandId) }
            ?.let { runCatching { JSONObject(it.docJson) }.getOrNull() }

    @Test
    fun insertEventWritesEventAttendeeRowsAndResultDoc() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))
        val tz = ZoneId.of("America/Chicago")
        val expectedStart = LocalDateTime.of(2026, 1, 15, 14, 0, 0).atZone(tz)
            .toInstant().toEpochMilli()

        exec(
            command(
                extra = """"location":"D11","description":"from the agent",""" +
                    """"timezone":"America/Chicago",""" +
                    """"attendees":[{"name":"Connor Rhodes","email":"user@example.com"}]""",
            ),
        )

        assertEquals(1, provider.events.size)
        val ev = provider.events[0]
        assertEquals(14L, ev.getAsLong(CalendarContract.Events.CALENDAR_ID))
        assertEquals("TEST: proxy calendar insert", ev.getAsString(CalendarContract.Events.TITLE))
        assertEquals(expectedStart, ev.getAsLong(CalendarContract.Events.DTSTART))
        assertEquals(1768516800000L, ev.getAsLong(CalendarContract.Events.DTEND))
        assertEquals("America/Chicago", ev.getAsString(CalendarContract.Events.EVENT_TIMEZONE))
        assertEquals("user@example.com", ev.getAsString(CalendarContract.Events.ORGANIZER))
        assertEquals("D11", ev.getAsString(CalendarContract.Events.EVENT_LOCATION))
        assertEquals("from the agent", ev.getAsString(CalendarContract.Events.DESCRIPTION))

        assertEquals(1, provider.attendees.size)
        val at = provider.attendees[0]
        assertEquals(101L, at.getAsLong(CalendarContract.Attendees.EVENT_ID))
        assertEquals("user@example.com", at.getAsString(CalendarContract.Attendees.ATTENDEE_EMAIL))
        assertEquals("Connor Rhodes", at.getAsString(CalendarContract.Attendees.ATTENDEE_NAME))
        assertEquals(CalendarContract.Attendees.RELATIONSHIP_ATTENDEE,
            at.getAsInteger(CalendarContract.Attendees.ATTENDEE_RELATIONSHIP))
        assertEquals(CalendarContract.Attendees.ATTENDEE_STATUS_INVITED,
            at.getAsInteger(CalendarContract.Attendees.ATTENDEE_STATUS))

        val doc = record("c1111111-2222-3333-4444-555555555555")
        assertNotNull(doc)
        assertEquals("cal:c1111111-2222-3333-4444-555555555555", doc!!.getString("_id"))
        assertEquals(CalendarCommands.ACTION, doc.getString("action"))
        assertEquals(CalendarCommands.INSERTED, doc.getString("status"))
        assertEquals(101L, doc.getLong("eventId"))
        assertEquals(1, doc.getInt("attendeeCount"))
        assertEquals("muse_launcher", doc.getString("receivedVia"))
        assertNotNull(queuedDoc("c1111111-2222-3333-4444-555555555555"))
    }

    @Test
    fun repeatedCommandIdNeverInsertsTwice() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))
        val json = command()
        exec(json)
        exec(json)
        assertEquals(1, provider.events.size)
    }

    @Test
    fun redeliveredTerminalCommandRepublishesStoredDoc() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))
        val json = command()
        exec(json)
        // Lose the first queued doc: the redelivery must re-publish the
        // same result (and still not touch the provider).
        CommandStore.removeQueuedDoc(context, CalendarCommands.docId("c1111111-2222-3333-4444-555555555555"))
        exec(json)
        assertEquals(1, provider.events.size)
        assertNotNull(queuedDoc("c1111111-2222-3333-4444-555555555555"))
    }

    @Test
    fun unknownAccountIsCalendarNotFoundNotAGuess() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command(account = "someone.else@example.com"))

        assertEquals(0, provider.events.size)
        val doc = record("c1111111-2222-3333-4444-555555555555")
        assertEquals(CalendarCommands.CALENDAR_NOT_FOUND, doc!!.getString("status"))
        assertTrue(doc.getString("reason").contains("someone.else@example.com"))
    }

    @Test
    fun missingCalendarPermissionIsPermissionMissing() {
        // setUp denied both calendar permissions; still no insert.
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command())

        assertEquals(0, provider.events.size)
        val doc = record("c1111111-2222-3333-4444-555555555555")
        assertEquals(CalendarCommands.PERMISSION_MISSING, doc!!.getString("status"))
        assertTrue(doc.getString("reason").contains("WRITE_CALENDAR"))
    }

    @Test
    fun missingPermissionAlsoPostsRegrantNotification() {
        // Same command as above, plus the shade: the prompt names the
        // missing permission raw and taps into the settings screen,
        // which asks on open.
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command())

        val title = context.getString(R.string.calendar_notif_regrant_title)
        val nm = context.getSystemService(NotificationManager::class.java)
        val notif = shadowOf(nm).allNotifications
            .firstOrNull { it.extras.getString(Notification.EXTRA_TITLE) == title }
        assertNotNull("no regrant notification posted", notif)
        val text = notif!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(
            "notification must name the missing permission raw, got: $text",
            text.contains("android.permission.WRITE_CALENDAR") && text.contains("not granted"),
        )
        val intent = shadowOf(notif.contentIntent).savedIntent
        assertEquals(SettingsActivity::class.java.name, intent.component!!.className)
    }

    @Test
    fun grantedCommandPostsNoRegrantNotification() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command())

        assertEquals(
            CalendarCommands.INSERTED,
            record("c1111111-2222-3333-4444-555555555555")!!.getString("status"),
        )
        val title = context.getString(R.string.calendar_notif_regrant_title)
        val nm = context.getSystemService(NotificationManager::class.java)
        assertTrue(shadowOf(nm).allNotifications.none { it.extras.getString(Notification.EXTRA_TITLE) == title })
    }

    @Test
    fun readWithoutWritePermissionIsStillPermissionMissing() {
        shadowOf(context.applicationContext as Application)
            .grantPermissions(Manifest.permission.READ_CALENDAR)
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command())

        assertEquals(0, provider.events.size)
        assertEquals(
            CalendarCommands.PERMISSION_MISSING,
            record("c1111111-2222-3333-4444-555555555555")!!.getString("status"),
        )
    }

    @Test
    fun badTimezoneFailsWithRawReason() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command(extra = "\"timezone\":\"Mars/Olympus\""))

        assertEquals(0, provider.events.size)
        val doc = record("c1111111-2222-3333-4444-555555555555")
        assertEquals(CalendarCommands.FAILED, doc!!.getString("status"))
        assertTrue(doc.getString("reason").contains("Mars/Olympus"))
    }

    @Test
    fun badStartFailsWithRawReason() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command(start = "not-a-time"))

        assertEquals(0, provider.events.size)
        val doc = record("c1111111-2222-3333-4444-555555555555")
        assertEquals(CalendarCommands.FAILED, doc!!.getString("status"))
        assertTrue(doc.getString("reason").contains("not-a-time"))
    }

    @Test
    fun endNotAfterStartFails() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command(start = 1768516800000L, end = 1768516800000L))

        assertEquals(0, provider.events.size)
        assertEquals(
            CalendarCommands.FAILED,
            record("c1111111-2222-3333-4444-555555555555")!!.getString("status"),
        )
    }

    @Test
    fun attendeeInsertFailureKeepsStatusInsertedWithRawReason() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))
        provider.failAttendeeInserts = true

        exec(command(extra = "\"attendees\":[{\"email\":\"user@example.com\"}]"))

        assertEquals(1, provider.events.size)
        val doc = record("c1111111-2222-3333-4444-555555555555")
        assertEquals(CalendarCommands.INSERTED, doc!!.getString("status"))
        assertTrue(doc.getString("reason").contains("attendee"))
    }

    @Test
    fun calendarPickPrefersOwnVisiblePrimary() {
        grantCalendar()
        // The 8a's shape: shared calendars under the same account_name
        // (readable, invisible) plus the account's own visible primary.
        provider.calendars.add(
            FakeCalendarProvider.cal(7, "user@example.com", owner = "alex.example@example.com"),
        )
        provider.calendars.add(
            FakeCalendarProvider.cal(
                14, "user@example.com",
                owner = "user@example.com", visible = true, primary = true,
            ),
        )

        exec(command())

        assertEquals(14L, provider.events[0].getAsLong(CalendarContract.Events.CALENDAR_ID))
    }

    @Test
    fun emptyAttendeesAreFine() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command(extra = "\"attendees\":[]"))

        assertEquals(0, provider.attendees.size)
        assertEquals(
            CalendarCommands.INSERTED,
            record("c1111111-2222-3333-4444-555555555555")!!.getString("status"),
        )
    }

    @Test
    fun attendeeWithoutEmailFailsWithRawReason() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        exec(command(extra = "\"attendees\":[{\"name\":\"No Address\"}]"))

        assertEquals(0, provider.events.size)
        val doc = record("c1111111-2222-3333-4444-555555555555")
        assertEquals(CalendarCommands.FAILED, doc!!.getString("status"))
        assertTrue(doc.getString("reason").contains("email"))
    }

    @Test
    fun routingByAction() {
        grantCalendar()
        provider.calendars.add(FakeCalendarProvider.cal(14, "user@example.com"))

        // calendar_add routes to the calendar path.
        route(command(id = "d1111111-2222-3333-4444-555555555555"))
        assertEquals(1, provider.events.size)
        assertEquals(
            CalendarCommands.docId("d1111111-2222-3333-4444-555555555555"),
            CommandStore.queuedDocs(context).first().docId,
        )

        // No action (a plain send_sms command, the historical shape)
        // routes to the SMS path, which here fails on the denied
        // SEND_SMS permission and writes an sms: doc.
        route(command(id = "e1111111-2222-3333-4444-555555555555", title = "x")
            .replace("\"action\":\"${CalendarCommands.ACTION}\",", "")
            .replace("\"account\":\"user@example.com\",", "")
            .replace("\"title\":\"x\",", "\"to\":\"+15551230000\",\"body\":\"hi\","))
        assertEquals(1, provider.events.size)
        assertEquals(
            "sms:e1111111-2222-3333-4444-555555555555",
            CommandStore.record(context, "e1111111-2222-3333-4444-555555555555")!!
                .optJSONObject("doc")!!.getString("_id"),
        )
    }

    @Test
    fun missingCommandIdNotifiesWithoutDoc() {
        grantCalendar()
        val json = command().replace("\"command_id\":\"c1111111-2222-3333-4444-555555555555\",", "")

        exec(json)

        assertTrue(CommandStore.queuedDocs(context).isEmpty())
        assertNull(CommandStore.record(context, ""))
    }

    @Test
    fun epochMsAndOffsetTimestampsParse() {
        val zone = ZoneId.of("America/Chicago")
        assertEquals(1768507200000L, CalendarCommands.parseEpochMs("1768507200000", zone))
        assertEquals(
            1768507200000L,
            CalendarCommands.parseEpochMs("2026-01-15T20:00:00Z", zone),
        )
        assertEquals(
            LocalDateTime.of(2026, 1, 15, 14, 0).atZone(zone).toInstant().toEpochMilli(),
            CalendarCommands.parseEpochMs("2026-01-15T14:00:00", zone),
        )
    }
}

/** A stand-in for com.android.calendar: calendars queryable by
 *  account_name, events and attendees insertable. Recording only —
 *  exactly what the command path needs from the provider. */
private class FakeCalendarProvider : ContentProvider() {

    data class Cal(
        val id: Long,
        val account: String,
        val owner: String,
        val visible: Boolean,
        val primary: Boolean,
        val access: Int,
    )

    companion object {
        fun cal(
            id: Long,
            account: String,
            owner: String = account,
            visible: Boolean = true,
            primary: Boolean = false,
            access: Int = 700,
        ) = Cal(id, account, owner, visible, primary, access)

        private val CALENDAR_COLUMNS = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.OWNER_ACCOUNT,
            CalendarContract.Calendars.VISIBLE,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Calendars.IS_PRIMARY,
        )
    }

    val calendars = mutableListOf<Cal>()
    val events = mutableListOf<ContentValues>()
    val attendees = mutableListOf<ContentValues>()
    var nextEventId = 101L
    var failAttendeeInserts = false

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val cols = projection ?: CALENDAR_COLUMNS
        val cursor = MatrixCursor(cols)
        val accountFilter = selectionArgs?.firstOrNull()
        for (cal in calendars) {
            if (accountFilter != null && cal.account != accountFilter) continue
            val values = arrayOf<Any?>(
                cal.id, cal.account, cal.owner,
                if (cal.visible) 1 else 0, cal.access, if (cal.primary) 1 else 0,
            )
            val row = cols.map { col ->
                val idx = CALENDAR_COLUMNS.indexOf(col)
                if (idx >= 0) values[idx] else null
            }.toTypedArray()
            cursor.addRow(row)
        }
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        values ?: return null
        return when (uri.lastPathSegment) {
            "events" -> {
                events.add(values)
                Uri.withAppendedPath(CalendarContract.Events.CONTENT_URI, nextEventId.toString())
                    .also { nextEventId++ }
            }
            "attendees" -> {
                if (failAttendeeInserts) throw IllegalStateException("attendee provider boom")
                attendees.add(values)
                Uri.withAppendedPath(CalendarContract.Attendees.CONTENT_URI, "1")
            }
            else -> null
        }
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun getType(uri: Uri): String? = null
}
