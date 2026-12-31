package com.fuzevpn.android

import android.app.ActivityManager
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One Android TUN owner for both engines. No engine work runs in its callbacks. */
internal object SharedVpnHost {
    private const val BACKEND = "com.wireguard.android.backend.GoBackend"
    private const val LISTENER = "$BACKEND\$HostLifecycleListener"
    @Volatile private var initialized = false
    private var listener: Any? = null
    private val callbackHandler = Handler(Looper.getMainLooper())
    // The host this app last asked to stop, until its onDestroy() ends (see start).
    @Volatile private var stopping: CountDownLatch? = null
    // Android's own starts of a host (onSystemStart, from onStartCommand), counted before anything
    // is posted: a start that reaches a host the app is stopping is posted for a host already gone,
    // and the bridge reads this count once its stop has ended (systemStartCount).
    private val systemStarts = AtomicLong()

    @Synchronized fun initialize(context: Context) {
        if (initialized) return
        if (!BuildConfig.USE_PATCHED_WIREGUARD_AAR) return
        WireGuardForegroundNotifier.initialize()
        val callbackType = Class.forName(LISTENER)
        listener = Proxy.newProxyInstance(callbackType.classLoader, arrayOf(callbackType)) { proxy, method, args ->
            when (method.name) {
                // VpnService invokes these on an Android callback thread. Posting makes the
                // notification non-blocking even if constructing the retained bridge registers
                // system observers for the first time.
                "onSystemStart" -> {
                    systemStarts.incrementAndGet()
                    val eventHost = current()
                    callbackHandler.post {
                        if (current() === eventHost) AndroidVpnBridge.obtain(context).onSystemVpnStart()
                    }
                    null
                }
                "onHostRevoked" -> {
                    // Android has reset the interface: before anything is posted, a recovery
                    // under way must no longer find a retained TUN to hand to Core.
                    OpenVpnService.releaseRetainedTun()
                    val runtime = AndroidVpnBridge.obtain(context)
                    // A revoked VPN is never restored after a process death: disarm now.
                    val release = runtime.holdProcessRestart()
                    val event = runtime.captureHostLoss(revoked = true)
                    callbackHandler.post { runtime.onVpnHostLost("tun_permission_revoked", event, release) }
                    null
                }
                "onHostDestroyed" -> {
                    // Fence the engine request when the loss is signalled. A newly created
                    // Android service does not prove that the old engine has been stopped.
                    OpenVpnService.releaseRetainedTun()
                    val runtime = AndroidVpnBridge.obtain(context)
                    val release = runtime.holdProcessRestart()
                    val event = runtime.captureHostLoss(revoked = false)
                    callbackHandler.post {
                        if (event != null) runtime.onVpnHostLost("vpn_host_destroyed", event, release)
                        else {
                            release()
                            // No tunnel or restore lost: an ERROR that said this host was kept says so no more.
                            runtime.onVpnHostGoneWithoutTunnel()
                        }
                    }
                    // Called at the end of onDestroy(), the readiness already reset: a stop waiting
                    // for it resumes only once this host's loss is captured for its own session.
                    stopping?.countDown()
                    null
                }
                "toString" -> "FuzeVPN shared VPN host listener"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> null
            }
        }
        Class.forName(BACKEND).getMethod("setHostLifecycleListener", callbackType).invoke(null, listener)
        initialized = true
    }

    fun current(): VpnService? = if (!initialized) null else
        Class.forName(BACKEND).getMethod("getActiveHost").invoke(null) as? VpnService

    /** A host of this app runs in this process (GoBackend publishes it from onCreate() to onDestroy()). */
    fun running(): Boolean = current() != null

    // The host's onCreate() and onDestroy() run on the main thread and each updates two things in
    // turn: the host it publishes and startForeground() (Android 8 to 11 kill the app when a host
    // is stopped in between), then the host and its readiness, which GoBackend.startHost() reads to
    // start nothing (a start in between is lost). Campaign vm31n met both. So the host is started
    // and stopped on the main thread, where neither runs half-way.
    fun start(context: Context) {
        initialize(context.applicationContext)
        if (!initialized) throw VpnNativeException("vpn_host_unavailable")
        // A running host that this app is not stopping needs no start, as before.
        if (current() != null && stopping.let { it == null || it.count == 0L }) return
        val started = onMainThread(HOST_START_WAIT_MS) {
            Class.forName(BACKEND).getMethod("startHost", Context::class.java).invoke(null, context.applicationContext) == true
        } == true
        if (!started) throw VpnNativeException("vpn_host_unavailable")
    }

    /**
     * Waits, at most [timeoutMillis], until the host this app started runs: published by its
     * onCreate(), whose startForeground() is over once the main thread has moved on. On the main
     * thread, where that onCreate() itself runs, it only looks. False when none came up in time.
     */
    fun awaitRunning(timeoutMillis: Long): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return current() != null
        val end = SystemClock.elapsedRealtime() + timeoutMillis
        while (current() == null) {
            if (SystemClock.elapsedRealtime() >= end) return false
            Thread.sleep(10)
        }
        return onMainThread(timeoutMillis) { current() != null } == true
    }

    /**
     * [start], then [awaitRunning]: false when that host is late. One that already runs is not awaited. The
     * unpatched development AAR starts its own.
     */
    fun startAndAwait(context: Context, timeoutMillis: Long): Boolean {
        if (!BuildConfig.USE_PATCHED_WIREGUARD_AAR) return true
        start(context)
        return running() || awaitRunning(timeoutMillis)
    }

    /** Android's own starts of a host so far (onSystemStart). */
    fun systemStartCount(): Long = systemStarts.get()

    /**
     * Stops the VPN host record a dead process left (vpnHostsToRelease): ActivityManager brings it
     * down and removes its notification. ActivityManager never lists such a record to the app, so
     * each host class that no process of this app runs is stopped by its component; nothing while
     * a host runs here, never one listed with a process (this one's, or one Android is creating in
     * it). Off the main thread, under the bridge's tunnel mutex, as every host start of this app.
     * True when ActivityManager had a record to stop.
     *
     * Android does not let the listing and the stop be one step: a record Android creates in this
     * process for its own start in between (the permanent VPN chosen again in the settings) is
     * stopped too. ActivityManager sent this process that record's creation and start before it
     * handled the stop: once a stop found a record, the main thread runs what it has queued, and a
     * host created meanwhile is waited for to its onDestroy(). That start is then counted
     * (systemStartCount), and the bridge starts it again (AndroidVpnBridge.endHostRelease).
     */
    @Suppress("DEPRECATION")
    fun releaseOrphanedHost(context: Context): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        // Since Android 8 this lists only the caller's own services, and of those only the ones
        // with a process: which is what must never be stopped.
        val listed = try {
            manager.getRunningServices(Int.MAX_VALUE).mapNotNull { info ->
                info.service?.takeIf { it.packageName == context.packageName }?.let { ListedService(it.className, info.pid) }
            }
        } catch (_: Exception) {
            return false
        }
        var released = false
        for (name in vpnHostsToRelease(listed, current() != null, HOST_SERVICES)) {
            // stopService answers true only when a record existed: the one a dead process left.
            val stopped = try { context.stopService(Intent().setClassName(context, name)) }
                catch (_: Exception) { false /* Left as it is: the next process start tries again. */ }
            if (stopped) released = true
        }
        if (released && Looper.myLooper() != Looper.getMainLooper()) {
            onMainThread(HOST_STOP_WAIT_MS) { }
            val end = SystemClock.elapsedRealtime() + HOST_STOP_WAIT_MS
            while (current() != null && SystemClock.elapsedRealtime() < end) Thread.sleep(10)
        }
        // Fixed text only: the device proof of this path.
        if (released) Log.i("FuzeVpnBridge", "VPN host left by a dead process released")
        return released
    }

    // The shared host, and the companion of the unpatched development AAR: both post notification 10101.
    private val HOST_SERVICES = setOf("$BACKEND\$VpnService", VpnForegroundService::class.java.name)

    fun stopIfNotPermanent() {
        val destroyed = onMainThread(HOST_STOP_WAIT_MS) { stopIfNotPermanentNow() }
        // A start must not reach the stopping host either: wait for its onDestroy() to end, which
        // then notifies onHostDestroyed. The main thread itself could not see it end.
        if (Looper.myLooper() != Looper.getMainLooper()) destroyed?.await(HOST_STOP_WAIT_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopIfNotPermanentNow(): CountDownLatch? {
        val service = current() ?: return null
        // On Android 8–9 an active system policy cannot be read reliably.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || service.isAlwaysOn) return null
        return CountDownLatch(1).also {
            stopping = it
            Class.forName(BACKEND).getMethod("stopHost").invoke(null)
        }
    }

    /**
     * [block] on the main thread; `null` when it threw, or when it had not begun within
     * [timeoutMillis]: it is then cancelled and never runs, so no host is started or stopped after
     * the caller gave up. A block already running is waited for to its end.
     */
    private fun <T> onMainThread(timeoutMillis: Long, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val state = AtomicInteger(PENDING)
        val result = AtomicReference<Result<T>>()
        val done = CountDownLatch(1)
        callbackHandler.post {
            if (state.compareAndSet(PENDING, RUNNING)) {
                try { result.set(runCatching(block)) } finally { done.countDown() }
            }
        }
        if (!done.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
            if (state.compareAndSet(PENDING, CANCELLED)) return null
            done.await()
        }
        return result.get()?.getOrNull()
    }

    private const val PENDING = 0
    private const val RUNNING = 1
    private const val CANCELLED = 2

    private const val HOST_START_WAIT_MS = 5_000L
    private const val HOST_STOP_WAIT_MS = 2_000L

    /**
     * Android's answers for the running host (unknown without one, and below Android 10): false for an
     * app whose VPN is not established, whatever its settings. A user stop reads them through the
     * bridge (AndroidVpnBridge.userStopPermanentVpn), after what a system start shows without a tunnel
     * (AndroidVpnBridge.userStopEndsSystemRestore).
     */
    fun systemFlags(): Pair<Boolean?, Boolean?> {
        val service = current()
        return if (service != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            service.isAlwaysOn to service.isLockdownEnabled
        } else null to null
    }

    fun settingsIntent() = Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** Installed before Android creates a VPN service; never starts Flutter. */
class FuzeVpnApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SharedVpnHost.initialize(this)
        // First: the bridge itself may ask for the tile.
        VpnQuickTileService.holdRequests(SystemVpnResumeSentinel.tileBindingLost(this))
        // Build the process-retained controller before Android can start the
        // permanent VPN service. Its constructor registers observers only.
        AndroidVpnBridge.obtain(this).onSystemLanguages(resources.configuration.locales.toLanguageTags())
        // A process that a death while armed left to another component (the tile) restores too.
        SystemVpnResumeSentinel.restoreAfterDeath(this)
        // The tile may still show the tunnel of a process that died, or of a device that stopped at once.
        VpnQuickTileService.requestUpdate(this)
        // Android sends it to registered receivers only, before the device stops or restarts, and waits 10 s at
        // most for the answer: SystemUI binds the tile and saves it meanwhile, slowly on a busy device.
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                AndroidVpnBridge.obtain(applicationContext).onDeviceStopping()
                val answer = goAsync()
                val main = Handler(Looper.getMainLooper())
                var answered = false
                val finish = Runnable { if (!answered) { answered = true; answer.finish() } }
                VpnQuickTileService.onDeviceStopping(applicationContext) { main.postDelayed(finish, TILE_SAVE_MS) }
                main.postDelayed(finish, if (VpnQuickTileService.tileDrawn) TILE_DRAW_MS else TILE_SAVE_MS)
            }
        }, IntentFilter(Intent.ACTION_SHUTDOWN))
    }

    /** Also without any activity: a tunnel runs in the background, and its notification stays shown. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AndroidVpnBridge.obtain(this).onSystemLanguages(newConfig.locales.toLanguageTags())
    }

    private companion object {
        const val TILE_SAVE_MS = 1_000L
        const val TILE_DRAW_MS = 5_000L
    }
}
