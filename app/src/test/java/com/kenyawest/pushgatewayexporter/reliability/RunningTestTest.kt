package com.kenyawest.pushgatewayexporter.reliability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A self-test baseline is persisted so the REBOOT_PERSISTENCE test survives the reboot it
 * observes. These tests pin down the expiry rule that keeps a stale baseline (from a test
 * the user forgot about) from resurfacing as "running" days later.
 */
class RunningTestTest {

    private fun test(startedMillis: Long) = ReliabilityPreferences.RunningTest(
        mode = "REBOOT_PERSISTENCE",
        startedMillis = startedMillis,
        expectedRuns = 1,
        attemptsAtStart = 42L
    )

    @Test
    fun `fresh baseline is not expired`() {
        val started = 1_000_000L
        assertFalse(test(started).isExpired(started))
        assertFalse(test(started).isExpired(started + 60_000L))
    }

    @Test
    fun `baseline just inside the window is still valid`() {
        val started = 5_000_000L
        val almost = started + ReliabilityPreferences.MAX_RUNNING_TEST_AGE_MILLIS
        assertFalse(test(started).isExpired(almost))
    }

    @Test
    fun `baseline past the window is expired`() {
        val started = 5_000_000L
        val late = started + ReliabilityPreferences.MAX_RUNNING_TEST_AGE_MILLIS + 1
        assertTrue(test(started).isExpired(late))
    }

    @Test
    fun `window matches the reboot-persistence observation window`() {
        assertEquals(24L * 60L * 60L * 1000L, ReliabilityPreferences.MAX_RUNNING_TEST_AGE_MILLIS)
    }
}
