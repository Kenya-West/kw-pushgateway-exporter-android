package com.kenyawest.pushgatewayexporter.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushIntervalPolicyTest {

    @Test fun `pre-N accepts one minute`() {
        assertEquals(1, PushIntervalPolicy.minimumMinutes(21))
        assertEquals(1, PushIntervalPolicy.normalize(1, 21))
        assertEquals(1, PushIntervalPolicy.normalize(0, 22))
    }

    @Test fun `N+ requires fifteen minutes`() {
        assertEquals(15, PushIntervalPolicy.minimumMinutes(24))
        assertEquals(15, PushIntervalPolicy.normalize(1, 24))
        assertEquals(15, PushIntervalPolicy.normalize(10, 34))
        assertEquals(15, PushIntervalPolicy.normalize(14, 34))
    }

    @Test fun `valid intervals are preserved`() {
        assertEquals(15, PushIntervalPolicy.normalize(15, 34))
        assertEquals(60, PushIntervalPolicy.normalize(60, 34))
        assertEquals(5, PushIntervalPolicy.normalize(5, 21))
    }

    @Test fun `interval is capped at 24 hours`() {
        assertEquals(PushIntervalPolicy.MAX_MINUTES, PushIntervalPolicy.normalize(10_000, 34))
    }

    @Test fun `intervalMillis matches normalized minutes`() {
        assertEquals(15 * 60_000L, PushIntervalPolicy.intervalMillis(1, 34))
        assertEquals(60_000L, PushIntervalPolicy.intervalMillis(1, 21))
    }

    @Test fun `options respect the platform minimum`() {
        assertTrue(PushIntervalPolicy.optionsFor(21).contains(1))
        assertFalse(PushIntervalPolicy.optionsFor(34).contains(1))
        assertTrue(PushIntervalPolicy.optionsFor(34).contains(15))
        assertTrue(PushIntervalPolicy.optionsFor(34).all { it >= 15 })
    }

    @Test fun `runsIn uses the effective interval`() {
        // 15 minutes at a requested 1-minute interval is one run on API 24+.
        assertEquals(1, PushIntervalPolicy.runsIn(15, 1, 34))
        // A 60-minute test at the enforced 15-minute interval is four runs.
        assertEquals(4, PushIntervalPolicy.runsIn(60, 5, 34))
        // A test shorter than the minimum still gets one observable run.
        assertEquals(1, PushIntervalPolicy.runsIn(10, 1, 34))
        assertEquals(0, PushIntervalPolicy.runsIn(0, 15, 34))
    }
}
