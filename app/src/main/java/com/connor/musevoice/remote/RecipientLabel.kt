package com.connor.musevoice.remote

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

/**
 * How a pre-send recipient is shown: the contact name plus the
 * number, "Alex Example (15555550100)", so Connor can tell at a glance
 * whether a confirmation prompt is addressed to the right person
 * (he does not have numbers memorized). The name is resolved on
 * the phone at display time from the Contacts provider phone
 * lookup; the command JSON contract is unchanged. No contact (or
 * no READ_CONTACTS) shows the number alone: a missing name never
 * blocks or fails the send flow.
 */
object RecipientLabel {

    /** "Name (number)", or the number alone when [name] is blank
     *  or just repeats the number. */
    fun format(name: String?, number: String): String {
        val n = name?.trim().orEmpty()
        return if (n.isEmpty() || n == number) number else "$n ($number)"
    }

    /** The label for [number] with its contact name resolved now. */
    fun of(context: Context, number: String): String =
        format(ContactNames.lookup(context, number), number)
}

/** Number to contact display name via the Contacts provider phone
 *  lookup. Every failure is a null: permission missing, provider
 *  error, or simply no contact for the number. */
object ContactNames {

    fun lookup(context: Context, number: String): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) return null
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(number),
        )
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            }
        }.getOrNull()
    }
}
