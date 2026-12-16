package dev.kdecbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GapDetectorTest {

    private val min = 60_000L

    @Test fun firstPassReportsNothing() {
        assertNull(GapDetector().pass(1_000, 1_000, 120_000))
    }

    @Test fun onTimePassReportsNothing() {
        val g = GapDetector()
        g.pass(0, 0, 120_000)
        // Within the expected wait plus three minutes of slack.
        assertNull(g.pass(120_000 + 3 * min, 120_000 + 3 * min, 120_000))
    }

    @Test fun deepSleepIsReportedAsAsleep() {
        val g = GapDetector()
        g.pass(0, 0, 120_000)
        // 2 h 14 m elapsed, of which uptime advanced only 4 m: asleep 2 h 10 m.
        val msg = g.pass(134 * min, 4 * min, 120_000)
        assertEquals("loop paused 2h14m (phone asleep 2h10m)", msg)
    }

    @Test fun frozenWhileAwakeIsReported() {
        val g = GapDetector()
        g.pass(0, 0, 10_000)
        // 30 minutes elapsed, all awake: the process was paused.
        val msg = g.pass(30 * min, 30 * min, 10_000)!!
        assertTrue(msg, msg.startsWith("loop paused 30m00s (phone asleep 0s, app paused while awake 29m50s"))
    }

    @Test fun expectedWaitComesFromPreviousPass() {
        val g = GapDetector()
        g.pass(0, 0, 10 * min)   // the loop asked to wait 10 minutes
        assertNull(g.pass(12 * min, 12 * min, 10_000))
    }

    @Test fun durationFormat() {
        assertEquals("42s", GapDetector.duration(42_000))
        assertEquals("6m05s", GapDetector.duration(365_000))
        assertEquals("2h14m", GapDetector.duration(134 * min))
    }
}

class KeyExpiryPolicyTest {

    private val day = KeyExpiryPolicy.DAY_MS
    private val now = 1_800_000_000_000L

    @Test fun stages() {
        assertEquals(KeyExpiryPolicy.NONE, KeyExpiryPolicy.stage(0, now))
        assertEquals(KeyExpiryPolicy.NONE, KeyExpiryPolicy.stage(now + 30 * day, now))
        assertEquals(KeyExpiryPolicy.DAYS_14, KeyExpiryPolicy.stage(now + 14 * day, now))
        assertEquals(KeyExpiryPolicy.DAYS_14, KeyExpiryPolicy.stage(now + 4 * day, now))
        assertEquals(KeyExpiryPolicy.DAYS_3, KeyExpiryPolicy.stage(now + 3 * day, now))
        assertEquals(KeyExpiryPolicy.DAYS_3, KeyExpiryPolicy.stage(now + 1, now))
        assertEquals(KeyExpiryPolicy.EXPIRED, KeyExpiryPolicy.stage(now, now))
    }

    @Test fun eachStageWarnsOnce() {
        assertTrue(KeyExpiryPolicy.shouldWarn(KeyExpiryPolicy.DAYS_14, KeyExpiryPolicy.NONE))
        assertFalse(KeyExpiryPolicy.shouldWarn(KeyExpiryPolicy.DAYS_14, KeyExpiryPolicy.DAYS_14))
        assertTrue(KeyExpiryPolicy.shouldWarn(KeyExpiryPolicy.DAYS_3, KeyExpiryPolicy.DAYS_14))
        assertTrue(KeyExpiryPolicy.shouldWarn(KeyExpiryPolicy.EXPIRED, KeyExpiryPolicy.DAYS_3))
        assertFalse(KeyExpiryPolicy.shouldWarn(KeyExpiryPolicy.NONE, KeyExpiryPolicy.NONE))
    }

    @Test fun daysLeftRoundsUp() {
        assertEquals(1, KeyExpiryPolicy.daysLeft(now + 3_600_000, now))
        assertEquals(14, KeyExpiryPolicy.daysLeft(now + 14 * day, now))
        assertEquals(0, KeyExpiryPolicy.daysLeft(now - day, now))
    }
}

class HealthPolicyTest {

    private val min = 60_000L

    @Test fun healthyNeverRestarts() {
        val h = HealthPolicy()
        for (i in 0..100) assertFalse(h.record("", i * min))
    }

    @Test fun restartsAfterThreeMinutesAndThreeFailures() {
        val h = HealthPolicy()
        assertFalse(h.record("no home relay", 0))
        assertFalse(h.record("no home relay", 1 * min))
        assertFalse(h.record("no home relay", 2 * min))     // 3 failures, only 2 minutes
        assertTrue(h.record("no home relay", 3 * min))
    }

    @Test fun fastChecksNeedThreeMinutes() {
        val h = HealthPolicy()
        var t = 0L
        while (t < 3 * min) { assertFalse(h.record("x", t)); t += 10_000 }
        assertTrue(h.record("x", t))
    }

    @Test fun recoveryResetsTheCount() {
        val h = HealthPolicy()
        h.record("x", 0); h.record("x", 2 * min)
        h.record("", 3 * min)
        assertFalse(h.record("x", 4 * min))
        assertFalse(h.record("x", 6 * min))
        assertFalse(h.record("x", 6 * min + 1))             // 3 failures, 2 minutes
        assertTrue(h.record("x", 7 * min))
    }

    @Test fun restartsAreTenMinutesApart() {
        val h = HealthPolicy()
        for (i in 0..3) h.record("x", i * min)               // restart at 3 min
        var t = 4 * min
        while (t < 13 * min) { assertFalse("at ${t / min} min", h.record("x", t)); t += min }
        assertTrue(h.record("x", 16 * min))
    }

    @Test fun externalRestartCounts() {
        val h = HealthPolicy()
        h.restarted(0)
        for (i in 1..9) assertFalse(h.record("x", i * min))
        assertTrue(h.record("x", 12 * min))
        assertEquals("x", h.lastReason)
    }
}
