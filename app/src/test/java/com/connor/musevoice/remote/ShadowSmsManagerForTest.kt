package com.connor.musevoice.remote

import android.telephony.SmsManager
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSmsManager

/**
 * SmsManager shadow for the unit tests. Robolectric 4.14 does not
 * implement [SmsManager.divideMessage], and the real implementation
 * needs telephony internals the JVM does not have — so the pipeline's
 * divide step fails on every test. This shadow stands in with the
 * behavior that matters here: a short message is one part, a long one
 * splits at [MAX_PART_LEN] chars (the tests only need a real part
 * count, not GSM encoding tables).
 */
@Implements(SmsManager::class)
class ShadowSmsManagerForTest : ShadowSmsManager() {

    @Implementation
    fun divideMessage(messageText: String?): ArrayList<String> {
        val text = messageText ?: return ArrayList()
        if (text.length <= MAX_PART_LEN) return arrayListOf(text)
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            out.add(text.substring(i, minOf(i + MAX_PART_LEN, text.length)))
            i += MAX_PART_LEN
        }
        return out
    }

    companion object {
        const val MAX_PART_LEN = 160
    }
}
