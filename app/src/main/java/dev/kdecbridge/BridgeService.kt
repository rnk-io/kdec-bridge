package dev.kdecbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import tsbridge.Tsbridge

/**
 * Foreground service that runs the bridge.
 *
 * Forwards KDE Connect's ports from loopback to the computer and, while KDE
 * Connect is not connected, injects the computer's identity so that KDE
 * Connect connects to the bridge. Direct mode forwards here ([PortProxy]);
 * tsnet mode forwards in Go, and this class only injects. It reports network
 * changes to the tailnet node, which cannot observe them on Android. When
 * TCP ADB is on, it also tells [AdbKeeper] when to turn it back on.
 */
class BridgeService : Service() {

    companion object {
        const val ACTION_START = "dev.kdecbridge.START"
        const val ACTION_STOP = "dev.kdecbridge.STOP"
        /** Self-test: report a network change as if the phone had changed networks. */
        const val ACTION_SELFTEST_NET = "dev.kdecbridge.SELFTEST_NET"
        /** Restart the tailnet node inside the app (self-test). */
        const val ACTION_RESTART_TSNET = "dev.kdecbridge.RESTART_TSNET"
        /** What started the service, for the event log. */
        const val EXTRA_SOURCE = "source"
        /** Channel of the status notification; the app links to its settings
         *  so that it can be hidden. */
        const val CHANNEL_ID = "kdec_bridge_quiet"
        private const val NOTIF_ID = 1
        private const val LOG_LIMIT = 60

        /** Longest wait while connected. Link changes wake the injector
         *  sooner; this bounds the heartbeat interval. */
        private const val IDLE_WAIT_MS = 120_000L

        /** Interval between key expiry checks. */
        private const val EXPIRY_CHECK_MS = 6 * 3_600_000L

        /** Minimum interval between identity discovery attempts. */
        private const val DISCOVERY_RETRY_MS = 60_000L

        /** Network callbacks arrive in bursts; one report covers a burst. */
        private const val NET_SETTLE_MS = 500L

        @Volatile var isRunning = false
            private set

        /** Whether KDE Connect currently has a live link through the bridge. */
        @Volatile var linkUpNow = false
            private set

        /** Loopback port the control channel is bound to, or 0 when stopped.
         *  Differs from Config.bridgePort if that port was taken. */
        @Volatile var activePort = 0
            private set

        /** Why the last health check failed, or "" if it passed. */
        @Volatile var healthReason = ""
            private set

        private val logLines = ArrayDeque<String>()
        @Volatile var onLog: (() -> Unit)? = null

        fun log(msg: String) {
            android.util.Log.i("KdecBridge", msg)
            EventLog.add(msg)
            synchronized(logLines) {
                logLines.addLast(msg)
                while (logLines.size > LOG_LIMIT) logLines.removeFirst()
            }
            onLog?.invoke()
        }

        fun recentLog(): List<String> = synchronized(logLines) { logLines.toList() }

        /** [source] names what started the bridge, for the event log. */
        fun start(ctx: Context, source: String = "app") {
            ctx.startForegroundService(Intent(ctx, BridgeService::class.java)
                .setAction(ACTION_START).putExtra(EXTRA_SOURCE, source))
        }

        /** Opens or closes the status page to match the settings. */
        fun applyStatusPage(ctx: Context) {
            val cfg = Config(ctx)
            val on = cfg.statusPage && cfg.mode == Config.MODE_TSNET
            runCatching { Tsbridge.setStatusPage(on, if (on) StatusReport(ctx) else null) }
                .onFailure { log("status page: not available - ${it.message}") }
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, BridgeService::class.java).setAction(ACTION_STOP))
        }
    }

    private lateinit var cfg: Config
    private var transport: Transport? = null
    private val proxies = mutableListOf<PortProxy>()
    private var pool: ExecutorService? = null
    private var injectThread: Thread? = null
    private var controlProxy: PortProxy? = null
    @Volatile private var discovering = false
    @Volatile private var lastDiscovery = 0L
    @Volatile private var tsnetUp = false
    @Volatile private var alive = false
    private val netCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var adbObserver: ContentObserver? = null
    private var unlockReceiver: BroadcastReceiver? = null
    private val main = Handler(Looper.getMainLooper())
    private val linkLock = Object()

    /** Go teardown runs off the main thread. A following start waits for it;
     *  otherwise Tsbridge.start() would still see the old server and return. */
    @Volatile private var pendingStop: Thread? = null

    private val health = HealthPolicy()
    private val gaps = GapDetector()
    @Volatile private var lastExpiryCheck = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        EventLog.init(this)
    }

    /** Logged because some devices stop services when the app is swiped away. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        EventLog.add("app swiped out of recents (service continues)")
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (!::cfg.isInitialized) cfg = Config(this)
            stopBridge(requested = true)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_SELFTEST_NET -> {
                if (alive) onNetworkEvent(always = true)
                return START_STICKY
            }
            ACTION_RESTART_TSNET -> {
                if (alive) restartTsnet("self-test")
                return START_STICKY
            }
        }
        cfg = Config(this)
        startForegroundNotification("starting…")
        // A sticky restart after the process was killed comes without an intent.
        startBridge(intent?.getStringExtra(EXTRA_SOURCE) ?: if (intent == null) "Android (sticky restart)" else "app")
        return START_STICKY
    }

    // ---- bring-up -----------------------------------------------------------

    private fun startBridge(source: String) {
        if (alive) return
        val host = cfg.host
        if (host.isBlank()) {
            log("no computer address configured - open the app and set one")
            updateNotification("not configured")
            return
        }
        alive = true
        isRunning = true
        cfg.enabled = true
        cfg.cleanStop = false
        cfg.startedAt = System.currentTimeMillis()
        cfg.lastHeartbeat = System.currentTimeMillis()
        log("service started by $source (mode=${cfg.mode}, target=$host)")
        SelfTest.afterStart(cfg, source)
        Tiles.refresh(this)
        Watchdog.schedule(this)
        Attention.cancel(this, Attention.BRIDGE)
        registerNetworkCallback()
        AdbKeeper.attach(this)
        // Before the transport starts, so that tsnet opens the ADB listener
        // together with the others.
        AdbKeeper.applyForward(cfg)
        applyStatusPage(this)
        registerAdbWatchers()
        AdbKeeper.check(this, "service started")

        if (cfg.mode == Config.MODE_TSNET) startTsnet(host) else startDirect(host)
    }

    private fun startDirect(host: String) {
        val t = DirectTcpTransport(host)
        transport = t
        val ex = Executors.newCachedThreadPool()
        pool = ex

        val control = PortProxy(cfg.bridgePort, Config.CONTROL_LAST, cfg.remotePort, t, ex, ::log, ::wakeInjector)
        if (!control.bind()) {
            log("no free loopback port in ${cfg.bridgePort}-${Config.CONTROL_LAST} - bridge cannot start")
            updateNotification("failed: no free port")
            return
        }
        controlProxy = control
        proxies += control
        control.start()
        activePort = control.boundPort
        if (activePort != cfg.bridgePort) log("port ${cfg.bridgePort} busy, control channel on :$activePort")
        log("control :$activePort -> $host:${cfg.remotePort}")

        if (cfg.proxyPayload) {
            val off = cfg.payloadOffset
            var ok = 0
            for (p in Config.PAYLOAD_MIN..Config.PAYLOAD_MAX) {
                val pp = PortProxy(p, p, p + off, t, ex, ::log)
                if (pp.bind()) { proxies += pp; pp.start(); ok++ }
            }
            log("payload :${Config.PAYLOAD_MIN}-${Config.PAYLOAD_MAX} -> $host (+$off), $ok bound")
        }

        tryLearnIdentity(host, "none learned yet")
        updateNotification("bridging ${Injector.deviceName(cfg.identityJson)} via $host")
        startInjector()
    }

    /** tsnet owns its listeners, so this only starts it and then injects.
     *  Start-up is retried with backoff, so that a failure at boot (for
     *  example, no network yet) does not leave the service idle. */
    private fun startTsnet(target: String) {
        updateNotification("starting tailnet…")
        Thread({
            pendingStop?.let { runCatching { it.join(5_000) } }
            var backoff = 5_000L
            while (alive) {
                val stateDir = java.io.File(filesDir, "tsnet").apply { mkdirs() }.absolutePath
                try {
                    // Must precede start(): tsnet queries interfaces during bring-up.
                    Tsbridge.setNetInfo(AndroidNetInfo)
                    Tsbridge.setLinkWatcher(object : tsbridge.LinkWatcher {
                        override fun onLink(up: Boolean) = wakeInjector()
                    })
                    Tsbridge.setAdbWaker(object : tsbridge.AdbWaker {
                        override fun onAdbClosed(): Boolean = AdbKeeper.wake()
                    })
                    Tsbridge.networkChanged(defaultInterface())
                    Tsbridge.start(
                        stateDir, cfg.authKey, cfg.nodeName, target,
                        cfg.bridgePort.toLong(), cfg.remotePort.toLong(),
                        Config.PAYLOAD_MIN.toLong(), Config.FWD_LAST.toLong(),
                        Config.REV_FIRST.toLong(), Config.PAYLOAD_MAX.toLong(),
                        object : tsbridge.Logger {
                            override fun log(msg: String) {
                                Companion.log(msg)
                                // The node asks for a login at first start, and
                                // again if its key expires while it runs.
                                if (alive && "https://login.tailscale.com/" in msg) {
                                    Attention.show(this@BridgeService, Attention.BRIDGE,
                                        "Tailscale sign-in needed",
                                        "The bridge is offline until its tailnet node is signed in. " +
                                            "Tap, then tap Authenticate tailnet.")
                                }
                            }
                        }
                    )
                    if (!alive) { runCatching { Tsbridge.stop() }; return@Thread }
                    tsnetUp = true
                    health.restarted(System.currentTimeMillis())
                    healthReason = ""
                    lastExpiryCheck = 0L
                    Attention.cancel(this, Attention.BRIDGE)
                    activePort = Tsbridge.controlPort().toInt()
                    if (cfg.authKey.isNotBlank()) {
                        // The node state on disk now holds the identity; the
                        // key is no longer needed and is not kept.
                        cfg.authKey = ""
                        log("auth key cleared - node identity is now on disk")
                    }
                    cfg.lastHeartbeat = System.currentTimeMillis()
                    tryLearnIdentity(target, "none learned yet")
                    updateNotification("bridging ${Injector.deviceName(cfg.identityJson)} via tailnet")
                    startInjector()
                    return@Thread
                } catch (e: Throwable) {
                    if (!alive) return@Thread
                    log("tsnet start failed - ${e.message}; retrying in ${backoff / 1000}s")
                    updateNotification("tailnet failed, retrying: ${e.message?.take(50)}")
                    try { Thread.sleep(backoff) } catch (_: InterruptedException) { return@Thread }
                    backoff = (backoff * 2).coerceAtMost(60_000L)
                }
            }
        }, "tsnet-start").start()
    }

    /**
     * Learns the identity of the computer at [host] if none is stored yet.
     *
     * Called at start-up and again from the injector loop while disconnected:
     * right after tsnet starts, MagicDNS may not resolve yet, so a single
     * attempt is not enough. Attempts are at least DISCOVERY_RETRY_MS apart.
     */
    private fun tryLearnIdentity(host: String, why: String) {
        if (cfg.learnedIdentity(host) != null) return
        if (discovering) return
        val now = System.currentTimeMillis()
        if (now - lastDiscovery < DISCOVERY_RETRY_MS) return
        lastDiscovery = now
        discovering = true
        Thread({
            log("identity: $why - asking $host")
            runCatching { IdentityDiscovery.learnAndStore(cfg) }
                .onSuccess {
                    log("identity: learned from ${Injector.deviceName(it)} (${Injector.deviceId(it).take(8)}…)")
                    updateNotification("bridging ${Injector.deviceName(it)} via ${cfg.mode}")
                    wakeInjector()
                }
                .onFailure { log("identity: discovery failed (${it.message}) - will retry") }
            discovering = false
        }, "identity-learn").start()
    }

    /**
     * Stores the injected identity once a link is up. KDE Connect completes
     * the TLS handshake only against the certificate pinned for that
     * deviceId, so a live link confirms the identity. Storing it also ends
     * discovery retries.
     */
    private fun adoptWorkingIdentity(host: String) {
        if (cfg.learnedIdentity(host) != null) return
        val id = cfg.identityJson
        cfg.storeIdentity(host, id)
        log("identity: adopted ${Injector.deviceName(id)} (confirmed by live link)")
    }

    // ---- injection loop -----------------------------------------------------

    private fun startInjector() {
        if (injectThread != null) return
        injectThread = Thread({
            var wasConnected = false
            while (alive) {
                val connected = linkUp()
                linkUpNow = connected
                if (connected) {
                    if (!wasConnected) {
                        log("LINK UP - KDE Connect is connected")
                        adoptWorkingIdentity(cfg.host)
                    }
                } else {
                    if (wasConnected) log("LINK DOWN - reconnecting")
                    // The first discovery attempt may run before MagicDNS
                    // resolves, so retry while disconnected.
                    tryLearnIdentity(cfg.host, "still unlearned")
                    // Read the identity and port on every pass, so a newly
                    // learned identity or fallback port applies immediately.
                    val port = activePort
                    if (port > 0) {
                        runCatching { Injector.inject(cfg.identityJson, port) }
                            .onFailure { log("inject failed - ${it.message}") }
                    }
                }
                wasConnected = connected
                cfg.lastHeartbeat = System.currentTimeMillis()
                AdbKeeper.periodic(this)
                checkTailnet()

                // Connected: nothing to poll. PortProxy and the tsnet
                // LinkWatcher call wakeInjector() when the link drops; the
                // long wait only bounds the heartbeat. Disconnected: retry
                // every intervalSec.
                val waitMs = if (connected) IDLE_WAIT_MS else cfg.intervalSec * 1000L
                gaps.pass(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis(), waitMs)?.let { log(it) }
                synchronized(linkLock) { runCatching { linkLock.wait(waitMs) } }
            }
        }, "injector").also { it.start() }
    }

    /**
     * Health and key expiry checks of the tailnet node, on every pass of the
     * injection loop. A node that keeps failing is restarted; see [HealthPolicy].
     */
    private fun checkTailnet() {
        if (cfg.mode != Config.MODE_TSNET || !tsnetUp) return
        val now = System.currentTimeMillis()
        val reason = runCatching { Tsbridge.health() }.getOrElse { "health check failed: ${it.message}" }
        val restart = health.record(reason, now)
        // A single failed check is normal right after start, while the relay
        // connection is set up. Report a problem from the second one.
        val shown = if (reason.isNotEmpty() && (health.failures >= 2 || restart)) reason else ""
        if (shown != healthReason) {
            if (shown.isEmpty()) log("tailnet: healthy again") else log("tailnet: unhealthy - $shown")
        }
        healthReason = shown
        if (restart) {
            restartTsnet("unhealthy for several minutes: $reason")
            return
        }
        if (now - lastExpiryCheck >= EXPIRY_CHECK_MS) {
            lastExpiryCheck = now
            checkKeyExpiry(now)
        }
    }

    private fun checkKeyExpiry(now: Long) {
        val exp = runCatching { Tsbridge.keyExpiry() * 1000L }.getOrDefault(0L)
        if (exp != cfg.keyExpiry) {
            cfg.keyExpiry = exp
            log("tailnet: key expiry " + StatusReport.expiryText(exp, now))
        }
        if (cfg.expiryWarnedFor != exp) {
            // A new key, for example after re-authentication: warn afresh.
            cfg.expiryWarnedFor = exp
            cfg.expiryWarnedStage = KeyExpiryPolicy.NONE
            Attention.cancel(this, Attention.EXPIRY)
        }
        val stage = KeyExpiryPolicy.stage(exp, now)
        if (!KeyExpiryPolicy.shouldWarn(stage, cfg.expiryWarnedStage)) return
        cfg.expiryWarnedStage = stage
        val text = if (stage == KeyExpiryPolicy.EXPIRED) {
            "The bridge's tailnet key has expired. Re-authenticate it in the app, or disable key expiry " +
                "for this device in the Tailscale admin console."
        } else {
            "The bridge's tailnet key expires on ${EventLog.dateOf(exp)}, in " +
                "${KeyExpiryPolicy.daysLeft(exp, now)} days. Disable key expiry for this device in the " +
                "Tailscale admin console, or re-authenticate it in the app after it expires."
        }
        log("tailnet: key expiry warning shown")
        Attention.show(this, Attention.EXPIRY, "Tailnet key expires soon", text)
    }

    /**
     * Restarts the tailnet node inside the app. The node's state on disk is
     * kept, so it comes back as the same device without a login.
     */
    private fun restartTsnet(why: String) {
        if (!alive || cfg.mode != Config.MODE_TSNET) return
        log("tailnet: restarting node - $why")
        health.restarted(System.currentTimeMillis())
        tsnetUp = false
        activePort = 0
        pendingStop = Thread({ runCatching { Tsbridge.stop() } }, "tsnet-stop").also { it.start() }
        startTsnet(cfg.host)
    }

    /** True while KDE Connect has a live link through the bridge. */
    private fun linkUp(): Boolean =
        if (cfg.mode == Config.MODE_TSNET) tsnetUp && Tsbridge.controlActive() > 0
        else (controlProxy?.active?.get() ?: 0) > 0

    /** Wakes the injector after a link or network change. */
    private fun wakeInjector() {
        synchronized(linkLock) { linkLock.notifyAll() }
    }

    /**
     * Watches the default network and every network that carries traffic.
     * With a VPN app connected, the default network stays the same while
     * Wi-Fi and mobile data change underneath it, so both are needed.
     */
    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        fun callback() = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkEvent(always = true)
            override fun onLost(network: Network) = onNetworkEvent(always = true)
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = onNetworkEvent(always = false)
        }
        runCatching {
            val cb = callback()
            cm.registerDefaultNetworkCallback(cb)
            netCallbacks += cb
        }
        runCatching {
            val cb = callback()
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
            netCallbacks += cb
        }
    }

    private val networkSettled = Runnable {
        if (!alive) return@Runnable
        val ifName = defaultInterface()
        // Link properties also change for reasons that do not matter here,
        // such as new DNS servers. Those are reported only if an interface
        // or address changed.
        val state = ifName + AndroidNetInfo.interfaces()
        val always = netEventAlways
        netEventAlways = false
        if (!always && state == lastNetState) return@Runnable
        lastNetState = state
        log("network changed - re-checking link")
        if (cfg.mode == Config.MODE_TSNET) {
            // Not on the main thread: the call waits while the node starts.
            Thread({
                runCatching { Tsbridge.networkChanged(ifName) }
                wakeInjector()
            }, "net-change").start()
        } else {
            wakeInjector()
        }
    }

    @Volatile private var netEventAlways = false
    private var lastNetState = ""

    private fun onNetworkEvent(always: Boolean) {
        if (always) netEventAlways = true
        main.removeCallbacks(networkSettled)
        main.postDelayed(networkSettled, NET_SETTLE_MS)
    }

    /** Interface of the default network, or "" when there is none. */
    private fun defaultInterface(): String = runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm?.getLinkProperties(cm.activeNetwork)?.interfaceName
    }.getOrNull() ?: ""

    /**
     * Turns TCP ADB back on when it can: Wireless debugging needs Wi-Fi, and
     * adbd closes port 5555 when USB debugging is turned off.
     */
    private fun registerAdbWatchers() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val wifi = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = AdbKeeper.check(this@BridgeService, "Wi-Fi connected")
        }
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), wifi)
            wifiCallback = wifi
        }
        val obs = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                // adbd takes a moment to start after USB debugging is turned on.
                main.postDelayed({ AdbKeeper.check(this@BridgeService, "USB debugging changed") }, 3_000)
            }
        }
        contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ADB_ENABLED), false, obs)
        adbObserver = obs

        val unlock = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = AdbKeeper.onUnlock(this@BridgeService)
        }
        runCatching {
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(unlock, filter, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(unlock, filter)
            unlockReceiver = unlock
        }
    }

    // ---- teardown -----------------------------------------------------------

    /**
     * Stops the bridge. Only a [requested] stop is recorded as intentional.
     * After any other stop the settings still say the bridge should run, so
     * the watchdog, a reboot or opening the app starts it again.
     */
    private fun stopBridge(requested: Boolean) {
        if (requested) {
            cfg.enabled = false
            cfg.cleanStop = true
            main.post { Tiles.refresh(this) }
            Watchdog.cancel(this)
            Attention.cancel(this, Attention.BRIDGE)
        }
        if (!alive) return
        alive = false
        isRunning = false
        linkUpNow = false
        activePort = 0
        netCallbacks.forEach { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        netCallbacks.clear()
        wifiCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        wifiCallback = null
        adbObserver?.let { contentResolver.unregisterContentObserver(it) }
        adbObserver = null
        unlockReceiver?.let { runCatching { unregisterReceiver(it) } }
        unlockReceiver = null
        main.removeCallbacksAndMessages(null)
        wakeInjector()
        injectThread = null
        proxies.forEach { it.stop() }
        proxies.clear()
        controlProxy = null
        pool?.shutdownNow()
        pool = null
        transport?.shutdown()
        transport = null
        if (cfg.mode == Config.MODE_TSNET) {
            // Closing sockets and aborting a pending login is network work;
            // keep it off the main thread (onStartCommand/onDestroy).
            tsnetUp = false
            pendingStop = Thread({ runCatching { Tsbridge.stop() } }, "tsnet-stop").also { it.start() }
        }
        healthReason = ""
        log("bridge stopped")
        Tiles.refresh(this)
    }

    override fun onDestroy() {
        // cleanStop is set only by a requested stop. Otherwise the service
        // was ended from outside the app (Doze, memory pressure, a task killer).
        if (::cfg.isInitialized) {
            if (alive && !cfg.cleanStop) EventLog.add("SERVICE DESTROYED while running - killed by the system")
            stopBridge(requested = false)
        }
        super.onDestroy()
    }

    // ---- notification -------------------------------------------------------

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Android raises IMPORTANCE_MIN to LOW for foreground services.
            // The icon can only be hidden by denying notification permission.
            val ch = NotificationChannel(CHANNEL_ID, "Bridge status", NotificationManager.IMPORTANCE_MIN)
            ch.setShowBadge(false)
            ch.lockscreenVisibility = Notification.VISIBILITY_SECRET
            nm.createNotificationChannel(ch)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, BridgeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("KDEC Bridge")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun startForegroundNotification(text: String) {
        val n = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun updateNotification(text: String) {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text)) }
    }
}
