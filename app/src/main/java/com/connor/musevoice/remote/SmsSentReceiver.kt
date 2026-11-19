package com.connor.musevoice.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import android.util.Log
import com.connor.musevoice.remote.CommandStore.PartsRecord

/**
 * Per-part sent-intent results from SmsManager. [SmsCommands.startSend]
 * hands the telephony stack one PendingIntent per message part; the
 * system broadcasts each back with the part's raw result code. The send
 * counts as `sent` only when EVERY part reports RESULT_OK; any other
 * code is a `failed` result carrying the raw codes verbatim (the
 * standing rule: no friendly wrapping, no retry).
 */
class SmsSentReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val seq = intent.getIntExtra(EXTRA_SEQ, -1)
        val part = intent.getIntExtra(EXTRA_PART, -1)
        if (seq < 0 || part < 0) return
        val code = resultCode
        // SmsManager attaches "errorCode" (an errno-style int) to
        // RESULT_ERROR_GENERIC_FAILURE broadcasts when it knows more.
        val errorCode = if (code == SmsManager.RESULT_ERROR_GENERIC_FAILURE) {
            intent.getIntExtra(EXTRA_ERROR_CODE, Int.MIN_VALUE)
        } else {
            null
        }
        val finished = CommandStore.recordPart(context, seq, part, code, errorCode)
        if (finished != null) {
            val (commandId, record) = finished
            finishSend(context, commandId, record)
        }
    }

    private fun finishSend(context: Context, commandId: String, record: PartsRecord) {
        val ctx = context.applicationContext
        if (record.allOk()) {
            Log.i(TAG, "send complete: id=$commandId parts=${record.total} all RESULT_OK")
            SmsCommands.finalizeTerminal(
                ctx,
                commandId,
                SmsStatus.SENT,
                reason = null,
                to = record.to,
                body = record.body,
                parts = record.total,
                partResults = record.codes,
                subscriptionId = record.subscriptionId,
            )
        } else {
            val reason = record.failureReason()
            Log.w(TAG, "send failed: id=$commandId $reason")
            CommandStore.saveFailure(ctx, CommandStore.FailureRecord(commandId, record.to, record.body, reason))
            SmsNotifier.notifyFailed(ctx, commandId, record.to, reason)
            SmsCommands.finalizeTerminal(
                ctx,
                commandId,
                SmsStatus.FAILED,
                reason = reason,
                to = record.to,
                body = record.body,
                parts = record.total,
                partResults = record.codes,
                subscriptionId = record.subscriptionId,
            )
        }
    }

    companion object {
        private const val TAG = "SmsSent"

        /** Raw SmsManager "errorCode" extra on generic failures. */
        const val EXTRA_ERROR_CODE = "errorCode"
        const val EXTRA_SEQ = "seq"
        const val EXTRA_PART = "part"

        /** The per-part request code layout (must match startSend). */
        fun requestCode(seq: Int, part: Int): Int = seq * 1024 + part
    }
}
