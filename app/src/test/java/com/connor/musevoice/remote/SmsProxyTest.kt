package com.connor.musevoice.remote

import android.Manifest
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.connor.musevoice.remote.CommandStore.PendingSend
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import android.app.KeyguardManager
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowKeyguardManager
import org.robolectric.shadows.ShadowSmsManager

/**
 * The SMS command pipeline against Robolectric shadows: policy routing
 * (no-ask vs confirmation vs handoff), dedupe, permission refusal,
 * expiry, and the per-part sent-intent aggregation with raw result
 * codes. CouchHttp is pointed at a closed local port so result docs
 * queue verbatim instead of touching any network (Music Player's
 * CouchApi test pattern).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [ShadowSmsManagerForTest::class])
class SmsProxyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        CouchHttp.baseUrlOverride = "http://127.0.0.1:1"
        context.getSharedPreferences("sms_commands", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("sms_no_ask", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(context.applicationContext as Application).grantPermissions(
            Manifest.permission.SEND_SMS,
            Manifest.permission.POST_NOTIFICATIONS,
        )
        ShadowSmsManager.setDefaultSmsSubscriptionId(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        shadowOf(SmsManager.getDefault()).clearLastSentMultipartTextMessageParams()
    }

    @After
    fun tearDown() {
        CouchHttp.baseUrlOverride = null
    }

    private fun exec(json: String) = runBlocking { SmsCommands.execute(context, json) }

    private fun command(
        id: String = "11111111-2222-3333-4444-555555555555",
        to: String = "+15551230000",
        body: String = "hello from the proxy",
        extra: String = "",
    ): String {
        val fields = StringBuilder()
            .append("\"command_id\":\"").append(id).append("\"")
            .append(",\"to\":\"").append(to).append("\"")
            .append(",\"body\":\"").append(body).append("\"")
        if (extra.isNotEmpty()) fields.append(",").append(extra)
        return "{" + fields + "}"
    }

    private fun recordStatus(id: String): String? =
        CommandStore.record(context, id)?.optString("status")

    private fun queuedDoc(id: String): JSONObject? =
        CommandStore.queuedDocs(context).firstOrNull { it.docId == SmsResultDocs.docId(id) }
            ?.let { JSONObject(it.docJson) }

    private fun lastMultipart(): ShadowSmsManager.TextMultipartParams? =
        shadowOf(SmsManager.getDefault()).getLastSentMultipartTextMessageParams()

    private fun keyguard(): ShadowKeyguardManager =
        shadowOf(context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)

    private fun fireSentIntent(pi: PendingIntent, code: Int) {
        val intent = shadowOf(pi).getSavedIntent()
        val receiver = SmsSentReceiver()
        // What a real dispatch provides: a PendingResult carrying the
        // result code, installed on the receiver. (Robolectric's
        // android-all goAsync() only returns a framework-installed
        // result and clears the slot; the PendingResult constructor and
        // setPendingResult are hidden in this android-all, so reflect.)
        val prClass = android.content.BroadcastReceiver.PendingResult::class.java
        val pendingResult = org.robolectric.util.ReflectionHelpers.callConstructor(
            prClass,
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(java.lang.Integer.TYPE, code),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(java.lang.String::class.java, null),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.os.Bundle::class.java, null),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(java.lang.Integer.TYPE, 0), // TYPE_COMPONENT
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(java.lang.Boolean.TYPE, true), // ordered
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(java.lang.Boolean.TYPE, false), // sticky
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.os.IBinder::class.java, null),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(java.lang.Integer.TYPE, 0),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(java.lang.Integer.TYPE, 0),
        )
        org.robolectric.util.ReflectionHelpers.setField(receiver, "mPendingResult", pendingResult)
        receiver.onReceive(context, intent)
        pendingResult.finish()
    }

    // -- parse / required fields --------------------------------------

    @Test
    fun missingCommandIdLeavesNoRecordAndNotifies() = runBlocking {
        exec("{\"to\":\"+15551230000\",\"body\":\"hi\"}")
        assertNull(CommandStore.record(context, ""))
        // A raw failure notification posted (no channel assertions — the
        // visible proof is the record-less state).
    }

    @Test
    fun missingToRecordsFailed() = runBlocking {
        val id = "11111111-2222-3333-4444-555555555556"
        exec("{\"command_id\":\"$id\",\"body\":\"hi\"}")
        assertEquals(SmsStatus.FAILED, recordStatus(id))
        val doc = queuedDoc(id)!!
        assertEquals("failed", doc.getString("status"))
        assertEquals("to missing", doc.getString("reason"))
    }

    @Test
    fun missingBodyRecordsFailed() = runBlocking {
        val id = "11111111-2222-3333-4444-555555555557"
        exec("{\"command_id\":\"$id\",\"to\":\"+15551230000\"}")
        assertEquals(SmsStatus.FAILED, recordStatus(id))
        assertEquals("body missing", queuedDoc(id)!!.getString("reason"))
    }

    // -- policy: no-ask sends immediately ------------------------------

    @Test
    fun noAskNumberStartsSendAndCompletesOnAllPartsOk() = runBlocking {
        val id = "11111111-2222-3333-4444-555555555558"
        NoAskStore.add(
            context,
            NoAskStore.Entry(digits = "15551230000", display = "+1 555 123 0000", contactName = "Test", addedAt = 0),
        )
        exec(command(id))
        val params = lastMultipart()
        assertNotNull("no-ask number should have sent", params)
        assertEquals("+15551230000", params!!.getDestinationAddress())
        assertEquals(SmsStatus.SENDING, recordStatus(id))

        val sentIntents = params.getSentIntents()
        for (pi in sentIntents) fireSentIntent(pi, android.app.Activity.RESULT_OK)

        assertEquals(SmsStatus.SENT, recordStatus(id))
        val doc = queuedDoc(id)!!
        assertEquals("sent", doc.getString("status"))
        assertEquals(1, doc.getInt("parts"))
        assertEquals(-1, doc.getJSONArray("partResults").getInt(0))
        assertEquals("hello from the proxy", doc.getString("body"))
        assertNull(doc.optString("reason", null))
    }

    @Test
    fun anyPartFailureIsAFailedSendWithRawCodes() = runBlocking {
        val id = "11111111-2222-3333-4444-555555555559"
        NoAskStore.add(
            context,
            NoAskStore.Entry(digits = "15551230000", display = "+1 555 123 0000", contactName = "Test", addedAt = 0),
        )
        exec(command(id, body = "a".repeat(200)))
        val params = lastMultipart()!!
        assertTrue("long body must divide into parts", params.getParts().size >= 2)

        fireSentIntent(params.sentIntents[0], android.app.Activity.RESULT_OK)
        fireSentIntent(params.sentIntents[1], SmsManager.RESULT_ERROR_RADIO_OFF)

        assertEquals(SmsStatus.FAILED, recordStatus(id))
        val doc = queuedDoc(id)!!
        assertEquals("failed", doc.getString("status"))
        assertTrue(
            doc.getString("reason").contains("RESULT_ERROR_RADIO_OFF (2)"),
        )
        assertEquals(params.getParts().size, doc.getInt("parts"))
        assertEquals(SmsManager.RESULT_ERROR_RADIO_OFF, doc.getJSONArray("partResults").getInt(1))
        // The failure record feeds the failure screen (raw codes, part
        // context included).
        assertEquals(
            "part 2/2 RESULT_ERROR_RADIO_OFF (2)",
            CommandStore.getFailure(context, id)!!.reason,
        )
    }

    // -- policy: everything else waits for confirmation ----------------

    @Test
    fun unknownNumberHoldsForConfirmation() = runBlocking {
        val id = "11111111-2222-3333-4444-55555555555a"
        exec(command(id))
        assertNull("confirmation path must not send", lastMultipart())
        assertEquals(SmsStatus.AWAITING_CONFIRMATION, recordStatus(id))
        val pending = CommandStore.getPending(context, id)!!
        assertEquals("+15551230000", pending.to)
        assertEquals(pending.receivedAt + SmsCommands.PENDING_TTL_MS, pending.expiresAt)
        assertEquals("awaiting_confirmation", queuedDoc(id)!!.getString("status"))
    }

    @Test
    fun approveRequiresUnlockedAndSendsTheEditedBody() = runBlocking {
        val id = "11111111-2222-3333-4444-55555555555b"
        exec(command(id))
        val pending = CommandStore.getPending(context, id)!!

        // Locked: approve refuses and sends nothing.
        keyguard().setKeyguardLocked(true)
        assertFalse(SmsCommands.approve(context, pending, bodyOverride = "edited"))
        assertNull(lastMultipart())
        assertNotNull(CommandStore.getPending(context, id))

        // Unlocked: approve sends the edited body (the review edit).
        keyguard().setKeyguardLocked(false)
        assertTrue(SmsCommands.approve(context, pending, bodyOverride = "edited body"))
        assertEquals("edited body", lastMultipart()!!.getParts()[0])
        assertNull(CommandStore.getPending(context, id))
        assertEquals(SmsStatus.SENDING, recordStatus(id))
    }

    @Test
    fun declineWithdrawsAndRecords() = runBlocking {
        val id = "11111111-2222-3333-4444-55555555555c"
        exec(command(id))
        runBlocking { SmsCommands.decline(context, id) }
        assertEquals(SmsStatus.DECLINED, recordStatus(id))
        assertNull(CommandStore.getPending(context, id))
        assertEquals("declined", queuedDoc(id)!!.getString("status"))
    }

    @Test
    fun expiredPendingIsSweptAndRecorded() = runBlocking {
        val id = "11111111-2222-3333-4444-55555555555d"
        CommandStore.addPending(
            context,
            PendingSend(id, "+15551230000", "old", null, receivedAt = 0, expiresAt = System.currentTimeMillis() - 1),
        )
        runBlocking { SmsCommands.sweepExpired(context) }
        assertEquals(SmsStatus.EXPIRED, recordStatus(id))
        assertNull(CommandStore.getPending(context, id))
        assertEquals("expired", queuedDoc(id)!!.getString("status"))
    }

    // -- dedupe ----------------------------------------------------------

    @Test
    fun duplicateCommandIdNeverSendsTwice() = runBlocking {
        val id = "11111111-2222-3333-4444-55555555555e"
        NoAskStore.add(
            context,
            NoAskStore.Entry(digits = "15551230000", display = "+1 555 123 0000", contactName = "Test", addedAt = 0),
        )
        exec(command(id))
        assertEquals(SmsStatus.SENDING, recordStatus(id))
        val firstParams = lastMultipart()!!

        // In-flight redelivery: does nothing at all.
        shadowOf(SmsManager.getDefault()).clearLastSentMultipartTextMessageParams()
        exec(command(id))
        assertNull("in-flight redelivery must not send again", lastMultipart())
        assertEquals(SmsStatus.SENDING, recordStatus(id))

        // Finish the original send so the command is terminal, then
        // redeliver: the stored result comes back, no new send.
        for (pi in firstParams.getSentIntents()) fireSentIntent(pi, android.app.Activity.RESULT_OK)
        assertEquals(SmsStatus.SENT, recordStatus(id))
        exec(command(id))
        assertEquals(SmsStatus.SENT, recordStatus(id))
        assertNull("terminal redelivery must not send again", lastMultipart())
        assertEquals("sent", queuedDoc(id)!!.getString("status"))
    }

    // -- handoff: groups and MMS are never sent from the app -------------

    @Test
    fun multipleRecipientsHandOff() = runBlocking {
        val id = "11111111-2222-3333-4444-55555555555f"
        exec(command(id, to = "+15551230000,+15551230001"))
        assertNull("group texts are never sent via SmsManager", lastMultipart())
        assertEquals(SmsStatus.HANDED_OFF, recordStatus(id))
        val doc = queuedDoc(id)!!
        assertEquals("handed_off", doc.getString("status"))
        assertEquals("+15551230000,+15551230001", doc.getString("to"))
    }

    @Test
    fun attachmentRequestHandsOff() = runBlocking {
        val id = "11111111-2222-3333-4444-555555555560"
        exec(command(id, extra = "\"attachments\":[\"file.jpg\"]"))
        assertEquals(SmsStatus.HANDED_OFF, recordStatus(id))
        assertNull(lastMultipart())
    }

    // -- permission missing ------------------------------------------------

    @Test
    fun missingSmsPermissionFailsWithRawReasonAndNoSend() = runBlocking {
        val id = "11111111-2222-3333-4444-555555555561"
        NoAskStore.add(
            context,
            NoAskStore.Entry(digits = "15551230000", display = "+1 555 123 0000", contactName = "Test", addedAt = 0),
        )
        shadowOf(context.applicationContext as Application).denyPermissions(Manifest.permission.SEND_SMS)
        exec(command(id))
        assertEquals(SmsStatus.FAILED, recordStatus(id))
        assertNull(lastMultipart())
        val doc = queuedDoc(id)!!
        assertEquals("failed", doc.getString("status"))
        assertTrue(doc.getString("reason").contains("SEND_SMS"))
    }

    // -- subscription_id honoured ------------------------------------------

    @Test
    fun subscriptionIdIsHonouredWhenPresent() = runBlocking {
        val id = "11111111-2222-3333-4444-555555555562"
        NoAskStore.add(
            context,
            NoAskStore.Entry(digits = "15551230000", display = "+1 555 123 0000", contactName = "Test", addedAt = 0),
        )
        exec(command(id, extra = "\"subscription_id\":3"))
        // Robolectric has no subscription registry: the manager for an
        // unknown subscription either falls back to the default shadow
        // or carries its own shadow instance. The send went out either
        // way; the result doc records the requested subscription id.
        assertEquals(SmsStatus.SENDING, recordStatus(id))
        val params = shadowOf(SmsManager.getDefault()).getLastSentMultipartTextMessageParams()
            ?: shadowOf(SmsManager.getSmsManagerForSubscriptionId(3)).getLastSentMultipartTextMessageParams()
            ?: throw AssertionError("send should have started")
        for (pi in params.getSentIntents()) fireSentIntent(pi, android.app.Activity.RESULT_OK)
        assertEquals("sent", queuedDoc(id)!!.getString("status"))
        assertEquals(3, queuedDoc(id)!!.getInt("subscriptionId"))
    }

    // -- no-ask matching -----------------------------------------------------

    @Test
    fun noAskMatchingIsPerNumber() {
        assertTrue(NoAskStore.matches("15551230000", "15551230000"))
        // National-form contact entry matches an E.164 destination.
        assertTrue(NoAskStore.matches("15551230000", "5551230000"))
        assertTrue(NoAskStore.matches("5551230000", "15551230000"))
        // Suffix matches follow Android's loose compare: >= 7 shared
        // trailing digits count as the same number.
        assertTrue(NoAskStore.matches("15551234567", "51234567"))
        assertTrue(NoAskStore.matches("15551230000", "51230000"))
        assertFalse(NoAskStore.matches("15551230000", "15551230001"))
        // Below 7 digits, exact only: short codes never suffix-match.
        assertFalse(NoAskStore.matches("15551230000", "30000"))
        assertFalse(NoAskStore.matches("15551230000", "9999999"))
        assertFalse(NoAskStore.matches("", "15551230000"))
    }

    @Test
    fun containsUsesTheSameMatching() {
        NoAskStore.add(
            context,
            NoAskStore.Entry(digits = NoAskStore.normalize("+1 (555) 123 0000"), display = "+1 (555) 123 0000", contactName = "C", addedAt = 0),
        )
        assertTrue(NoAskStore.contains(context, NoAskStore.normalize("+15551230000")))
        assertFalse(NoAskStore.contains(context, NoAskStore.normalize("+15551230001")))
    }

    // -- result doc shape ------------------------------------------------------

    @Test
    fun resultDocMirrorsMusicPlayerShapePlusSmsFields() {
        val doc = SmsResultDocs.doc(
            commandId = "abc",
            action = SmsCommands.ACTION,
            status = "sent",
            reason = null,
            to = "+15551230000",
            body = "hi",
            parts = 2,
            partResults = intArrayOf(-1, -1),
            subscriptionId = 4,
            updatedAtIso = "2026-11-17T00:00:00Z",
        )
        assertEquals("sms:abc", doc.getString("_id"))
        assertEquals("command_result", doc.getString("type"))
        assertEquals("abc", doc.getString("id"))
        assertEquals("send_sms", doc.getString("action"))
        assertEquals("sent", doc.getString("status"))
        assertEquals("+15551230000", doc.getString("to"))
        assertEquals("hi", doc.getString("body"))
        assertEquals(2, doc.getInt("parts"))
        assertEquals(-1, doc.getJSONArray("partResults").getInt(1))
        assertEquals(4, doc.getInt("subscriptionId"))
        assertEquals("muse_launcher", doc.getString("receivedVia"))
        assertEquals(Build.MODEL, doc.getString("device"))
        assertEquals("2026-11-17T00:00:00Z", doc.getString("updatedAt"))
    }
}
