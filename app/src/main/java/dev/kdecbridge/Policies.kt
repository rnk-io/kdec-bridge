package dev.kdecbridge

/**
 * Decisions that depend only on time and state. They have no Android
 * dependencies, so they are unit-tested on the JVM.
 */

/**
 * Notices when the injection loop ran much later than it should have.
 *
 * Android stops the bridge's threads in two ways: the phone goes into deep
 * sleep (the CPU stops, and [uptime] stops with it), or the process is frozen
 * while the phone is awake. Comparing elapsed real time with uptime tells
 * them apart.
 */
class GapDetector(private val slackMs: Long = 3 * 60_000L) {

    private var lastElapsed = -1L
    private var lastUptime = -1L
    private var lastExpected = 0L

    /**
     * Records a pass of the loop. [expectedMs] is the longest wait the loop
     * asked for before this pass. Returns a log line when the pass came more
     * than the slack later than that, or null.
     */
    fun pass(elapsed: Long, uptime: Long, expectedMs: Long): String? {
        val prevElapsed = lastElapsed
        val prevUptime = lastUptime
        val expected = lastExpected
        lastElapsed = elapsed
        lastUptime = uptime
        lastExpected = expectedMs
        if (prevElapsed < 0) return null
        val gap = elapsed - prevElapsed
        if (gap <= expected + slackMs) return null
        val asleep = (gap - (uptime - prevUptime)).coerceAtLeast(0L)
        val frozen = (gap - asleep - expected).coerceAtLeast(0L)
        return buildString {
            append("loop paused ").append(duration(gap))
            append(" (phone asleep ").append(duration(asleep))
            if (frozen >= slackMs) append(", app paused while awake ").append(duration(frozen))
            append(")")
        }
    }

    companion object {
        /** "2h14m", "6m05s", "42s" */
        fun duration(ms: Long): String {
            val s = ms / 1000
            return when {
                s >= 3600 -> "%dh%02dm".format(s / 3600, (s % 3600) / 60)
                s >= 60 -> "%dm%02ds".format(s / 60, s % 60)
                else -> "${s}s"
            }
        }
    }
}

/** When to warn that the tailnet node's key is about to expire. */
object KeyExpiryPolicy {

    const val DAY_MS = 24 * 3_600_000L

    /** Warning stages, from least to most urgent. */
    const val NONE = 0
    const val DAYS_14 = 1
    const val DAYS_3 = 2
    const val EXPIRED = 3

    /** [expiryMs] is 0 when the key does not expire or is unknown. */
    fun stage(expiryMs: Long, nowMs: Long): Int = when {
        expiryMs <= 0 -> NONE
        expiryMs <= nowMs -> EXPIRED
        expiryMs - nowMs <= 3 * DAY_MS -> DAYS_3
        expiryMs - nowMs <= 14 * DAY_MS -> DAYS_14
        else -> NONE
    }

    /** Whole days left, rounded up, so that 1 h left reads as 1 day. */
    fun daysLeft(expiryMs: Long, nowMs: Long): Long =
        ((expiryMs - nowMs + DAY_MS - 1) / DAY_MS).coerceAtLeast(0L)

    /** Whether a warning for [stage] should be shown, given the most urgent
     *  stage already shown for this expiry date. */
    fun shouldWarn(stage: Int, warnedStage: Int): Boolean = stage != NONE && stage > warnedStage
}

/**
 * Decides when to restart a tailnet node that keeps failing its health
 * check. The node must have failed for [unhealthyMs] and at least
 * [minFailures] checks in a row, and restarts are at least [minGapMs] apart.
 */
class HealthPolicy(
    private val unhealthyMs: Long = 3 * 60_000L,
    private val minFailures: Int = 3,
    private val minGapMs: Long = 10 * 60_000L,
) {
    private var failingSince = 0L

    /** Failed checks in a row. */
    var failures = 0
        private set
    private var lastRestart = Long.MIN_VALUE / 2

    /** The reason given by the last failed check, or "" when healthy. */
    var lastReason = ""
        private set

    val failing: Boolean get() = failures > 0

    /** Records a check. [reason] is "" when healthy. Returns true when the
     *  node should be restarted now. */
    fun record(reason: String, nowMs: Long): Boolean {
        lastReason = reason
        if (reason.isEmpty()) {
            failures = 0
            failingSince = 0L
            return false
        }
        if (failures == 0) failingSince = nowMs
        failures++
        if (failures < minFailures || nowMs - failingSince < unhealthyMs) return false
        if (nowMs - lastRestart < minGapMs) return false
        lastRestart = nowMs
        failures = 0
        failingSince = 0L
        return true
    }

    /** Called after any restart, so that one started elsewhere also counts. */
    fun restarted(nowMs: Long) {
        lastRestart = nowMs
        failures = 0
        failingSince = 0L
    }
}
