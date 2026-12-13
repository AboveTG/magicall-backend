package com.gts.magicall

import com.gts.magicall.network.PendingReport
import org.junit.Assert.*
import org.junit.Test

class ReportRecoveryTest {

    @Test
    fun testPendingReportProperties() {
        val sessionId = "cs_test_12345"
        val parentEmail = "idkmitchy@gmail.com"
        val childName = "Emma"
        val childAge = 6
        val transcriptsJson = "[{\"role\":\"child\",\"text\":\"Hello Santa!\"}]"

        val pending = PendingReport(sessionId, parentEmail, childName, childAge, transcriptsJson)

        assertEquals(sessionId, pending.sessionId)
        assertEquals(parentEmail, pending.parentEmail)
        assertEquals(childName, pending.childName)
        assertEquals(childAge, pending.childAge)
        assertEquals(transcriptsJson, pending.transcriptsJson)
    }
}
