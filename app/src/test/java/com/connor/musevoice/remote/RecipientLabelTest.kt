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
import android.provider.ContactsContract
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/**
 * The pre-send recipient label: the contact name resolved on the
 * phone from the number, shown next to the number in the pending
 * confirmation prompt. A fake contacts provider stands in for the
 * Contacts provider; the no-contact and no-permission fallbacks
 * must show the number alone and never fail.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RecipientLabelTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Serves one display name (or none) for any phone lookup. */
    private class FakeContactsProvider(var displayName: String?) : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?, 
            selectionArgs: Array<out String>?, sortOrder: String?, 
        ): Cursor {
            val cursor = MatrixCursor(arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME))
            displayName?.let { cursor.addRow(arrayOf(it)) }
            return cursor
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private val provider = FakeContactsProvider("Alex Example")

    @Before
    fun setUp() {
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, provider)
        provider.displayName = "Alex Example"
    }

    private fun grantContacts() {
        shadowOf(context.applicationContext as Application)
            .grantPermissions(Manifest.permission.READ_CONTACTS)
    }

    @Test
    fun formatShowsNameAndNumber() {
        assertEquals("Alex Example (15555550100)", RecipientLabel.format("Alex Example", "15555550100"))
    }

    @Test
    fun formatFallsBackToNumberAlone() {
        assertEquals("15555550100", RecipientLabel.format(null, "15555550100"))
        assertEquals("15555550100", RecipientLabel.format("", "15555550100"))
        assertEquals("15555550100", RecipientLabel.format("  ", "15555550100"))
        assertEquals("15555550100", RecipientLabel.format("15555550100", "15555550100"))
    }

    @Test
    fun lookupResolvesContactName() {
        grantContacts()
        assertEquals("Alex Example", ContactNames.lookup(context, "15555550100"))
        assertEquals("Alex Example (15555550100)", RecipientLabel.of(context, "15555550100"))
    }

    @Test
    fun lookupWithoutContactShowsNumberAlone() {
        grantContacts()
        provider.displayName = null
        assertNull(ContactNames.lookup(context, "15555550100"))
        assertEquals("15555550100", RecipientLabel.of(context, "15555550100"))
    }

    @Test
    fun lookupWithoutPermissionShowsNumberAlone() {
        // READ_CONTACTS not granted in this test.
        assertNull(ContactNames.lookup(context, "15555550100"))
        assertEquals("15555550100", RecipientLabel.of(context, "15555550100"))
    }

    @Test
    fun pendingNotificationShowsNameAndNumber() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        CouchHttp.baseUrlOverride = "http://127.0.0.1:1"
        try {
            context.getSharedPreferences("sms_commands", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("sms_no_ask", Context.MODE_PRIVATE).edit().clear().commit()
            grantContacts()
            shadowOf(context.applicationContext as Application).grantPermissions(
                Manifest.permission.SEND_SMS,
                Manifest.permission.POST_NOTIFICATIONS,
            )
            val cmd = """{"command_id":"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee","to":"15555550100","body":"hi seth"}"""
            runBlocking { SmsCommands.execute(context, cmd) }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val texts = shadowOf(nm).allNotifications.mapNotNull {
                it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            }
            assertTrue(
                "pending notification texts were: " + texts,
                texts.any { it.startsWith("Alex Example (15555550100): ") },
            )
        } finally {
            CouchHttp.baseUrlOverride = null
        }
    }
}
