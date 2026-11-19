package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Upload decision policy: 2xx done, 4xx permanent (notify), 5xx and
 * network errors retry with backoff up to MAX_ATTEMPTS total, then
 * give up (notify). The failed-clip notification posts exactly once,
 * at the terminal decision.
 */
class UploadPolicyTest {

    private fun decide(code: Int?, attempt: Int) = UploadWorker.terminalResult(code, attempt)

    @Test
    fun successDeletesAndStaysSilent() {
        assertEquals(UploadWorker.terminalResult(200, 1), decide(200, 1))
        assertEquals("SUCCESS", UploadWorker.terminalResult(200, 1).name)
        assertEquals("SUCCESS", UploadWorker.terminalResult(201, 3).name)
    }

    @Test
    fun clientErrorIsPermanent() {
        assertEquals("FAILED", decide(400, 1).name)
        assertEquals("FAILED", decide(401, 1).name) // bad token
        assertEquals("FAILED", decide(413, 1).name) // oversized
    }

    @Test
    fun serverErrorsRetryUntilCap() {
        assertEquals("RETRY", decide(500, 1).name)
        assertEquals("RETRY", decide(502, 3).name) // transcription failed
        assertEquals("RETRY", decide(null, 1).name) // network/IO
    }

    @Test
    fun retryCapGivesUp() {
        assertEquals("RETRY", decide(null, UploadWorker.MAX_ATTEMPTS - 1).name)
        assertEquals("FAILED", decide(null, UploadWorker.MAX_ATTEMPTS).name)
        assertEquals("FAILED", decide(503, UploadWorker.MAX_ATTEMPTS).name)
    }

    @Test
    fun successWinsEvenAtHighAttemptCounts() {
        assertEquals("SUCCESS", decide(200, UploadWorker.MAX_ATTEMPTS).name)
    }
}
