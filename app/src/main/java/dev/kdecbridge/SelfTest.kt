package dev.kdecbridge

import android.content.Context
import android.os.Process
import tsbridge.Tsbridge

/**
 * Exercises the bridge's recovery paths on demand and logs how long each
 * took, so they can be checked without waiting for them to happen.
 *
 * - Network change: reports a network change to the tailnet node, as when the
 *   phone moves between Wi-Fi and mobile data.
 * - Tailnet restart: restarts the tailnet node inside the app, as the health
 *   check does.
 * - Kill: ends the app's process without a stop request, as Android does under
 *   memory pressure. The next start logs how long the bridge was down.
 */
object SelfTest {

    private const val TIMEOUT_MS = 120_000L

    @Volatile var running: String? = null
        private set

    fun networkChange(ctx: Context) = run(ctx, "network change", BridgeService.ACTION_SELFTEST_NET)

    fun tailnetRestart(ctx: Context) = run(ctx, "tailnet restart", BridgeService.ACTION_RESTART_TSNET)

    /** Ends the process. The service is sticky, so Android starts it again. */
    fun kill(ctx: Context) {
        val cfg = Config(ctx)
        BridgeService.log("self-test: kill - ending the app's process now")
        cfg.selfTestKillAt = System.currentTimeMillis()
        Process.killProcess(Process.myPid())
    }

    /** Called when the service starts. Reports a self-test kill once. */
    fun afterStart(cfg: Config, source: String) {
        val at = cfg.selfTestKillAt
        if (at <= 0) return
        cfg.selfTestKillAt = 0L
        val s = (System.currentTimeMillis() - at) / 1000.0
        BridgeService.log("self-test: kill - PASS, bridge running again after %.1f s (started by %s)".format(s, source))
    }

    private fun run(ctx: Context, name: String, action: String) {
        if (!BridgeService.isRunning) {
            BridgeService.log("self-test: $name - start the bridge first")
            return
        }
        if (running != null) {
            BridgeService.log("self-test: $running is still running")
            return
        }
        running = name
        val app = ctx.applicationContext
        val tsnet = Config(app).mode == Config.MODE_TSNET
        Thread({
            try {
                val linkedBefore = BridgeService.linkUpNow
                BridgeService.log("self-test: $name - started (KDE Connect ${if (linkedBefore) "connected" else "not connected"})")
                val t0 = System.currentTimeMillis()
                app.startService(android.content.Intent(app, BridgeService::class.java).setAction(action))
                // Give the service a moment to act before checking.
                Thread.sleep(2_000)
                var healthyAt = 0L
                while (System.currentTimeMillis() - t0 < TIMEOUT_MS) {
                    val healthy = !tsnet || runCatching { Tsbridge.health() }.getOrDefault("?") == ""
                    if (healthy && healthyAt == 0L) healthyAt = System.currentTimeMillis()
                    // A link that was up must be up again; one that was down
                    // only needs a healthy node.
                    if (healthy && (!linkedBefore || BridgeService.linkUpNow)) {
                        val now = System.currentTimeMillis()
                        BridgeService.log("self-test: $name - PASS, tailnet healthy after %.1f s%s".format(
                            (healthyAt - t0) / 1000.0,
                            if (linkedBefore) ", KDE Connect connected after %.1f s".format((now - t0) / 1000.0) else ""))
                        return@Thread
                    }
                    Thread.sleep(500)
                }
                BridgeService.log("self-test: $name - FAIL, not recovered after ${TIMEOUT_MS / 1000} s (health: " +
                    runCatching { Tsbridge.health() }.getOrDefault("?").ifEmpty { "ok" } +
                    ", KDE Connect ${if (BridgeService.linkUpNow) "connected" else "not connected"})")
            } finally {
                running = null
            }
        }, "self-test").start()
    }
}
