package dev.kdecbridge

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tiles: one starts and stops the bridge, one turns TCP ADB on
 * and off. They replace the Stop button of the status notification when that
 * notification is hidden. Long-pressing a tile opens the app.
 */
object Tiles {

    /** Asks the system to redraw both tiles after a state change. */
    fun refresh(ctx: Context) {
        for (c in listOf(BridgeTileService::class.java, AdbTileService::class.java)) {
            runCatching { TileService.requestListeningState(ctx, ComponentName(ctx, c)) }
        }
    }

    /** Opens the app from a tile and closes the Quick Settings panel. */
    fun openApp(svc: TileService, extras: Intent.() -> Unit = {}) {
        val i = Intent(svc, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply(extras)
        if (Build.VERSION.SDK_INT >= 34) {
            svc.startActivityAndCollapse(PendingIntent.getActivity(
                svc, 7, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            svc.startActivityAndCollapse(i)
        }
    }
}

class BridgeTileService : TileService() {

    override fun onStartListening() = update()

    override fun onClick() {
        val cfg = Config(this)
        if (BridgeService.isRunning) {
            BridgeService.stop(this)
        } else if (cfg.host.isBlank()) {
            Tiles.openApp(this)
            return
        } else {
            // Android allows a foreground service start from a tile when the
            // app is exempt from battery optimization. Otherwise the app
            // opens and starts the bridge itself.
            val started = runCatching { BridgeService.start(this, "tile") }.isSuccess
            if (!started) {
                Tiles.openApp(this) { putExtra("autostart", true) }
                return
            }
        }
        // isRunning changes once the service has handled the request.
        qsTile?.apply { state = Tile.STATE_UNAVAILABLE; updateTile() }
        android.os.Handler(mainLooper).postDelayed({ update() }, 700)
    }

    private fun update() {
        val t = qsTile ?: return
        val running = BridgeService.isRunning
        t.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            t.subtitle = when {
                running && BridgeService.linkUpNow -> "Connected"
                running -> "Connecting"
                else -> "Off"
            }
        }
        t.updateTile()
    }
}

class AdbTileService : TileService() {

    override fun onStartListening() = update()

    override fun onClick() {
        val cfg = Config(this)
        if (cfg.adbTcp) {
            AdbKeeper.turnOff(this)
        } else if (cfg.adbAuthorized && AdbKeeper.canWriteSecureSettings(this)) {
            AdbKeeper.turnOn(this)
        } else {
            // The key must be allowed first, which needs the app's dialog.
            Tiles.openApp(this) { putExtra(Attention.EXTRA_ACTION, Attention.ACTION_ADB_ON) }
            return
        }
        update()
    }

    private fun update() {
        val t = qsTile ?: return
        val cfg = Config(this)
        t.state = if (cfg.adbTcp) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = if (cfg.adbTcp) "Port 5555" else "Off"
        t.updateTile()
    }
}
