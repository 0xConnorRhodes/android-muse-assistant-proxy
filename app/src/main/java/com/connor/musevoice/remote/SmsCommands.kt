package com.connor.musevoice.remote

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.connor.musevoice.remote.CommandStore.PendingSend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Executes one remote SMS command (the `cmd` JSON string extra Muse
 * Launcher delivers to [SmsCommandReceiver]): parse, dedupe on
 * command_id, classify through the no-ask policy, then either send
 * immediately via SmsManager, hold for confirmation (notification +
 * review screen), or hand off to Google Messages (group recipients /
 * MMS requests are never sent from here — Part 6 of the approved
 * design).
 *
 * Every outcome ends in a result document (see [SmsResultDocs]); raw
 * SmsManager result codes and raw exceptions are recorded and shown
 * unsanitized — the standing rule for Connor's own apps. There is NO
 * automatic retry on any failure.
 *
 * Dedupe: the first delivery of a command_id consumes it. A redelivery
 * of a terminal command re-publishes its stored result document and
 * never sends again; a redelivery of an in-flight one (sending,
 * awaiting confirmation, handing off) does nothing.
 */
object SmsCommands {

    private const val TAG = "SmsCommands"

    /** The action recorded in every result document. */
    const val ACTION = "send_sms"

    /** Pending confirmation sends expire after one hour. */
    const val PENDING_TTL_MS = 60 * 60 * 1000L

    /** Command JSON fields. */
    const val FIELD_COMMAND_ID = "command_id"
    const val FIELD_TO = "to"
    const val FIELD_BODY = "body"
    const val FIELD_SUBSCRIPTION_ID = "subscription_id"

    data class Command(
        val commandId: String,
        val to: String,
        val body: String,
        val subscriptionId: Int?,
    )

    /** The receiver entry. Never throws: every failure lands in a result
     *  document (when a command_id exists) and/or a raw notification. */
    suspend fun execute(context: Context, cmdJson: String) = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        // Anything queued while offline ships first, so its order in the
        // database stays ahead of this command's docs.
        runCatching { RemoteResults.flushPending(ctx) }
        runCatching { sweepExpired(ctx) }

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
            // No id: nothing to key a result document with. The raw
            // notification is the only report.
            val reason = "cmd missing $FIELD_COMMAND_ID"
            Log.w(TAG, reason)
            SmsNotifier.notifyRaw(ctx, reason)
            return@withContext
        }

        // Dedupe on command_id: a redelivered command returns its stored
        // result and never sends twice.
        val prior = CommandStore.record(ctx, commandId)
        if (prior != null) {
            val priorStatus = prior.optString("status")
            if (priorStatus in SmsStatus.TERMINAL) {
                prior.optJSONObject("doc")?.let {
                    runCatching { RemoteResults.publishDoc(ctx, it) }
                    Log.i(TAG, "duplicate command $commandId ($priorStatus): stored result re-published")
                } ?: Log.i(TAG, "duplicate command $commandId ($priorStatus) ignored")
            } else {
                Log.i(TAG, "duplicate command $commandId still in flight ($priorStatus) — ignored")
            }
            return@withContext
        }

        val to = cmd.optString(FIELD_TO, "").trim()
        val body = cmd.optString(FIELD_BODY, "")
        val subscriptionId = if (cmd.has(FIELD_SUBSCRIPTION_ID) && !cmd.isNull(FIELD_SUBSCRIPTION_ID)) {
            cmd.optInt(FIELD_SUBSCRIPTION_ID, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
        } else {
            null
        }
        if (to.isEmpty()) {
            finalize(ctx, commandId, SmsStatus.FAILED, reason = "$FIELD_TO missing")
            return@withContext
        }
        if (body.isBlank()) {
            finalize(ctx, commandId, SmsStatus.FAILED, reason = "$FIELD_BODY missing", to = to)
            return@withContext
        }

        CommandStore.setRecord(ctx, commandId, SmsStatus.RECEIVED, null)
        runCatching {
            RemoteResults.publish(ctx, commandId, SmsStatus.RECEIVED, to = to, body = body, subscriptionId = subscriptionId)
        }

        // Group recipients or an MMS/attachment request are never sent
        // through SmsManager: hand off to Google Messages pre-filled.
        val recipients = splitRecipients(to)
        val mmsRequested = (cmd.has("attachments") && !cmd.isNull("attachments")) ||
            (cmd.has("mms") && cmd.optBoolean("mms", false))
        if (recipients.size > 1 || mmsRequested) {
            handoff(ctx, commandId, recipients, body)
            return@withContext
        }

        // Missing SEND_SMS permission: do not send, report failed with
        // the raw reason, and lead Connor to the re-grant flow.
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val reason = "android.permission.SEND_SMS not granted"
            CommandStore.saveFailure(
                ctx,
                CommandStore.FailureRecord(commandId, to, body, reason),
            )
            SmsNotifier.notifyFailed(ctx, commandId, to, reason)
            SmsNotifier.notifyRegrant(ctx)
            finalize(ctx, commandId, SmsStatus.FAILED, reason = reason, to = to, body = body)
            return@withContext
        }

        // Policy: numbers on the no-ask list send immediately (also from
        // a locked phone); everything else waits for approval.
        if (NoAskStore.contains(ctx, NoAskStore.normalize(to))) {
            startSend(ctx, commandId, to, body, subscriptionId)
        } else {
            holdForConfirmation(ctx, commandId, to, body, subscriptionId)
        }
    }

    /**
     * Sends now via SmsManager. The send is per-part tracked: it counts
     * as sent only when EVERY part's sent intent reports RESULT_OK
     * ([SmsSentReceiver] finalizes). A crash before the send call is a
     * `failed` result with the raw exception.
     */
    fun startSend(context: Context, commandId: String, to: String, body: String, subscriptionId: Int?) {
        val ctx = context.applicationContext
        CommandStore.setRecord(ctx, commandId, SmsStatus.SENDING, null)
        val sm = smsManagerFor(subscriptionId)
        try {
            val parts = sm.divideMessage(body)
            if (parts.isEmpty()) throw IllegalStateException("divideMessage produced no parts")
            val total = parts.size
            val seq = CommandStore.nextSendSeq(ctx)
            CommandStore.beginParts(ctx, seq, commandId, total, to, body, subscriptionId)
            val sentIntents = (0 until total).map { part ->
                android.app.PendingIntent.getBroadcast(
                    ctx,
                    SmsSentReceiver.requestCode(seq, part),
                    Intent(ctx, SmsSentReceiver::class.java)
                        .putExtra(SmsSentReceiver.EXTRA_SEQ, seq)
                        .putExtra(SmsSentReceiver.EXTRA_PART, part),
                    android.app.PendingIntent.FLAG_MUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
            sm.sendMultipartTextMessage(to, null, parts, ArrayList(sentIntents), null)
            Log.i(TAG, "send started: id=$commandId to=$to parts=$total")
        } catch (e: Exception) {
            val reason = "${e.javaClass.simpleName}: ${e.message ?: "no message"}"
            Log.w(TAG, "send failed: id=$commandId $reason")
            CommandStore.saveFailure(ctx, CommandStore.FailureRecord(commandId, to, body, reason))
            SmsNotifier.notifyFailed(ctx, commandId, to, reason)
            finalize(ctx, commandId, SmsStatus.FAILED, reason = reason, to = to, body = body)
        }
    }

    /**
     * Approve a pending send: unlocked phones only — this is the single
     * choke point both the notification Send action and the review
     * screen go through, so neither can complete a send while the
     * device is locked. Returns false (and sends nothing) when locked.
     */
    fun approve(context: Context, pending: PendingSend, bodyOverride: String?): Boolean {
        val ctx = context.applicationContext
        val keyguard = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguard.isKeyguardLocked) {
            Log.w(TAG, "approve refused for ${pending.commandId}: device locked")
            return false
        }
        CommandStore.removePending(ctx, pending.commandId)
        SmsNotifier.cancelPending(ctx, pending.commandId)
        startSend(ctx, pending.commandId, pending.to, bodyOverride ?: pending.body, pending.subscriptionId)
        return true
    }

    /** Decline a pending send: result `declined`, notification withdrawn. */
    suspend fun decline(context: Context, commandId: String) {
        val ctx = context.applicationContext
        val pending = CommandStore.getPending(ctx, commandId) ?: return
        decline(ctx, pending)
    }

    fun decline(context: Context, pending: PendingSend) {
        val ctx = context.applicationContext
        CommandStore.removePending(ctx, pending.commandId)
        SmsNotifier.cancelPending(ctx, pending.commandId)
        finalize(
            ctx,
            pending.commandId,
            SmsStatus.DECLINED,
            to = pending.to,
            body = pending.body,
            subscriptionId = pending.subscriptionId,
        )
    }

    /** Persist as a pending confirmation send, notify, and arm expiry. */
    fun holdForConfirmation(context: Context, commandId: String, to: String, body: String, subscriptionId: Int?) {
        val ctx = context.applicationContext
        val now = System.currentTimeMillis()
        val pending = PendingSend(commandId, to, body, subscriptionId, now, now + PENDING_TTL_MS)
        CommandStore.addPending(ctx, pending)
        SmsNotifier.notifyPending(ctx, pending)
        ExpiryWorker.schedule(ctx, commandId, PENDING_TTL_MS)
        finalize(
            ctx,
            commandId,
            SmsStatus.AWAITING_CONFIRMATION,
            to = to,
            body = body,
            subscriptionId = subscriptionId,
        )
    }

    /**
     * Group recipients / MMS: NOT sent from the app. Google Messages
     * opens pre-filled (smsto: with all recipients + sms_body) so
     * Connor previews and sends there himself; the result is
     * `handed_off` — no send was performed here and no outcome is
     * known. Starting an activity from a background broadcast is
     * BAL-restricted on modern Android, so the same intent is also the
     * notification's tap target (the Muse Launcher fallback pattern):
     * whichever path the system allows opens Messages.
     */
    private fun handoff(context: Context, commandId: String, recipients: List<String>, body: String) {
        val ctx = context.applicationContext
        CommandStore.setRecord(ctx, commandId, SmsStatus.HANDING_OFF, null)
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("smsto:" + recipients.joinToString(","))
            putExtra("sms_body", body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            ctx.startActivity(intent)
        } catch (e: Exception) {
            // Blocked from the background (expected on API 29+): the
            // notification tap is the delivery path.
            Log.i(TAG, "direct Messages start blocked, notification tap will deliver: ${e.javaClass.simpleName}")
        }
        SmsNotifier.notifyHandoff(ctx, commandId, recipients, body, intent)
        finalize(ctx, commandId, SmsStatus.HANDED_OFF, to = recipients.joinToString(","), body = body)
    }

    /** Terminal finalizer for the part-completion paths (public for
     *  [SmsSentReceiver]): status, raw reason, and the exact per-part
     *  codes go into the result document verbatim. */
    fun finalizeTerminal(
        context: Context,
        commandId: String,
        status: String,
        reason: String?,
        to: String,
        body: String,
        parts: Int,
        partResults: IntArray,
        subscriptionId: Int?,
    ) {
        finalize(
            context,
            commandId,
            status,
            reason = reason,
            to = to,
            body = body,
            parts = parts,
            partResults = partResults,
            subscriptionId = subscriptionId,
        )
    }

    /**
     * The single finalizer for every terminal status: builds the result
     * document, PUTs it (queued verbatim when the write cannot land),
     * and stores it as the command's record so a redelivery re-publishes
     * exactly what was reported.
     */
    private fun finalize(
        context: Context,
        commandId: String,
        status: String,
        reason: String? = null,
        to: String? = null,
        body: String? = null,
        parts: Int? = null,
        partResults: IntArray? = null,
        subscriptionId: Int? = null,
    ) {
        val ctx = context.applicationContext
        val doc = SmsResultDocs.doc(
            commandId = commandId,
            action = ACTION,
            status = status,
            reason = reason,
            to = to,
            body = body,
            parts = parts,
            partResults = partResults,
            subscriptionId = subscriptionId,
            updatedAtIso = RemoteResults.nowIso(),
        )
        CommandStore.setRecord(ctx, commandId, status, doc)
        // Queue FIRST, then flush: if the process dies mid-write the doc
        // is already durable and the next flush ships it — a result can
        // never be lost between "built" and "written".
        CommandStore.queueResult(ctx, doc.getString("_id"), doc.toString())
        CoroutineScope(Dispatchers.IO).launch {
            val landed = runCatching { CouchHttp.putDoc(ctx, doc) }.getOrDefault(false)
            if (landed) CommandStore.removeQueuedDoc(ctx, doc.getString("_id"))
        }
    }

    /** Expire every pending send past its TTL: result `expired`,
     *  notification withdrawn. Idempotent; cheap enough to run on every
     *  command and app open, in addition to the scheduled sweep. */
    suspend fun sweepExpired(context: Context) {
        val ctx = context.applicationContext
        val now = System.currentTimeMillis()
        for (pending in CommandStore.pendingSends(ctx)) {
            if (pending.expiresAt <= now) {
                CommandStore.removePending(ctx, pending.commandId)
                SmsNotifier.cancelPending(ctx, pending.commandId)
                finalize(
                    ctx,
                    pending.commandId,
                    SmsStatus.EXPIRED,
                    to = pending.to,
                    body = pending.body,
                    subscriptionId = pending.subscriptionId,
                )
            }
        }
    }

    /** The SmsManager for a command: the given subscription when present,
     *  else the default SMS subscription, else the device default. */
    fun smsManagerFor(subscriptionId: Int?): SmsManager {
        val id = subscriptionId ?: SmsManager.getDefaultSmsSubscriptionId()
        if (id != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            try {
                return SmsManager.getSmsManagerForSubscriptionId(id)
            } catch (_: Exception) {
                // fall through to the default manager
            }
        }
        return SmsManager.getDefault()
    }

    /** "a, b; c" -> [a, b, c]; a single E.164 number stays a one-element
     *  list (the handoff trigger is multiple recipients). */
    fun splitRecipients(to: String): List<String> =
        to.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
}
