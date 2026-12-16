package dev.kdecbridge

import android.content.Context
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import tsbridge.Tsbridge

/**
 * The bridge's state for the status page on the tailnet. Read-only: nothing
 * here changes the bridge.
 */
class StatusReport(ctx: Context) : tsbridge.StatusProvider {

    private val app = ctx.applicationContext

    private data class Item(val key: String, val label: String, val value: String)

    private fun items(): List<Item> {
        val cfg = Config(app)
        val now = System.currentTimeMillis()
        val running = BridgeService.isRunning
        val exempt = runCatching {
            app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName)
        }.getOrDefault(false)
        val version = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        }.getOrNull() ?: "?"
        return listOf(
            Item("version", "version", version),
            Item("bridge", "bridge", when {
                running && BridgeService.linkUpNow -> "connected"
                running -> "running, KDE Connect not connected"
                else -> "stopped"
            }),
            Item("mode", "mode", cfg.mode),
            Item("target", "target", cfg.host),
            Item("tailnet", "tailnet", runCatching { Tsbridge.status() }.getOrDefault("?")),
            Item("health", "health", BridgeService.healthReason.ifEmpty { "ok" }),
            Item("keyExpiry", "key expiry", expiryText(cfg.keyExpiry, now)),
            Item("adb", "adb", AdbKeeper.statusLine(cfg)),
            Item("started", "started", EventLog.clockOf(cfg.startedAt)),
            Item("heartbeat", "last beat", EventLog.clockOf(cfg.lastHeartbeat) + " (" + EventLog.ago(cfg.lastHeartbeat) + ")"),
            Item("battery", "battery", if (exempt) "exempt" else "not exempt"),
        )
    }

    private fun log(): List<EventLog.Entry> = EventLog.recent(LOG_LINES)

    override fun statusText(): String = buildString {
        append("KDEC Bridge\n\n")
        for (i in items()) append(i.label.padEnd(11)).append(": ").append(i.value).append('\n')
        append("\nEvent log (newest last)\n")
        for (e in log()) append(e.stamp()).append("  ").append(e.msg).append('\n')
    }

    override fun statusJSON(): String {
        val o = JSONObject()
        for (i in items()) o.put(i.key, i.value)
        val l = JSONArray()
        for (e in log()) l.put(JSONObject().put("at", e.at).put("msg", e.msg))
        o.put("log", l)
        return o.toString()
    }

    companion object {
        const val LOG_LINES = 100

        fun expiryText(expiryMs: Long, nowMs: Long): String = when {
            expiryMs <= 0 -> "does not expire (or not known yet)"
            expiryMs <= nowMs -> "EXPIRED " + EventLog.dateOf(expiryMs)
            else -> EventLog.dateOf(expiryMs) + " (" + KeyExpiryPolicy.daysLeft(expiryMs, nowMs) + " days)"
        }
    }
}
