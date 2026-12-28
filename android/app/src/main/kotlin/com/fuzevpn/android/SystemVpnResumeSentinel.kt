package com.fuzevpn.android

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// ActivityManager restarts a crashed sticky service within about a minute (backoff).
private const val RESTART_HORIZON_MS = 120_000L

// An update ends the process while it installs, moments before or after the time Android gives it.
private const val UPDATE_HORIZON_MS = 60_000L

// Android 16 gives the update its time first, then compiles the app, and only then ends its process. No longer than
// this: after a clock set back, an old end would look recent.
private val COMPILED_UPDATE_HORIZON_MS = TimeUnit.MINUTES.toMillis(10)

private fun updateHorizonMs(sdk: Int): Long =
    if (sdk >= Build.VERSION_CODES.BAKLAVA) COMPILED_UPDATE_HORIZON_MS else UPDATE_HORIZON_MS

// What Android 11 to 16 write of a process the installer stops: « stop com.fuzevpn due to installPackageLI ».
private const val INSTALLER_STOP = "installPackage"

// What Android 13 and later write of one the user stops in the task manager: « fully stop com.fuzevpn/0 by user request ».
private const val TASK_MANAGER_STOP = "by user request"

// SystemUI binds a tile it still held again a second after its process ended, and lets it go 30 s after its last use.
private const val TILE_BOUND_AGAIN_MS = 1_000L
private const val TILE_BINDING_KEPT_MS = 35_000L

// A little time for that new binding to reach a process started before it.
private const val TILE_BINDING_WAIT_MS = 5_000L

// Deaths ActivityManager follows with a sticky restart. A force stop, a user stop, an update or an
// exit of the app's own are never followed by one (review vm31p); an update is announced to the
// app instead (SystemVpnUpdateReceiver). A revoked permission (on Android
// 13+, turning the app's notifications off) and a dead provider host are (review vm31r).
// Plain ints inlined at compile time, and only consulted on Android 11+.
@SuppressLint("InlinedApi")
private val UNINTENDED_EXITS = setOf(
    ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
    ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_LOW_MEMORY,
    ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
    ApplicationExitInfo.REASON_PERMISSION_CHANGE, ApplicationExitInfo.REASON_DEPENDENCY_DIED,
)

/**
 * A past exit of a process of this package, as ActivityManager records them: with what Android still counted the
 * process for as it ended ([importance]), and why it ended it ([description]).
 */
internal data class PastExit(
    val processName: String?, val reason: Int, val timestampMs: Long, val importance: Int = 0, val description: String? = null,
)

/**
 * Whether the main process died a moment ago in a way ActivityManager follows with a restart.
 * Other processes are filed under the package too (the WebView renderer of the Turnstile
 * challenge) and die right after the main one for their own reasons: they are skipped. The
 * newest is picked by time: Android 11 sorts the list with an int-cast comparator that puts a
 * record 25 to 50 days older first (review vm31r).
 */
internal fun mainProcessDiedUnintendedly(exits: List<PastExit>, mainProcess: String, nowMs: Long): Boolean {
    val exit = newestExit(exits, mainProcess) ?: return false
    return exit.reason in UNINTENDED_EXITS && nowMs - exit.timestampMs in 0..RESTART_HORIZON_MS
}

private fun newestExit(exits: List<PastExit>, mainProcess: String): PastExit? =
    exits.filter { it.processName == mainProcess }.maxByOrNull { it.timestampMs }

/**
 * Whether the update made at [updatedMs] is what ended the main process, or a death just before it
 * that nothing had followed yet. A process the user had stopped earlier (the task manager of
 * Android 13+, which leaves the mark) had no tunnel left to bring back. Android 14 names an update;
 * before, Android files it with the stops the user asks for, and only the time tells them apart.
 * Once the new version is in place, the update also stops whatever was started meanwhile (the tile,
 * which SystemUI binds again), a stop filed as the user's: after an update that has a name, it hides
 * nothing (Android 14 VM, 25/12/2026), unless its words are the task manager's: Android 16 may still be compiling the
 * app then, its process not ended yet. A start still under way as the update takes hold of the app or lets
 * it go (its icon, the tile) is given up, and filed over the newest end, whatever that was, as a kill of the
 * system's own (« INVALID START », 26/12/2026): next to an update, it counts as the update's. Known limit:
 * it hides a stop from the task manager of Android 13+ too, when nothing has started the app since.
 */
@SuppressLint("InlinedApi")
internal fun mainProcessEndedByUpdate(exits: List<PastExit>, mainProcess: String, updatedMs: Long, sdk: Int): Boolean {
    val named = sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    val stoppedLast = { it: PastExit ->
        it.reason == ApplicationExitInfo.REASON_USER_REQUESTED && it.timestampMs >= updatedMs &&
            it.description?.contains(TASK_MANAGER_STOP) != true
    }
    val exit = newestExit(if (named) exits.filterNot(stoppedLast) else exits, mainProcess) ?: return false
    val then = exit.timestampMs - updatedMs in -UPDATE_HORIZON_MS..updateHorizonMs(sdk)
    return when (exit.reason) {
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> true
        ApplicationExitInfo.REASON_USER_REQUESTED -> then && !named
        else -> then && (exit.reason in UNINTENDED_EXITS || exit.reason == ApplicationExitInfo.REASON_OTHER)
    }
}

/**
 * Whether the update made at [updatedMs] ended the main process while its foreground service ran in the background.
 * Up to 1.4.0, the mark was left with Android's permanent VPN only, but every proven connection already wrote the
 * resume record, which a stop erases. This alone proves no tunnel: that service also stays with an error, or while a
 * network is awaited. The record, still READY, is what tells that the update cut one, and is always read next. Each
 * condition is needed, and what Android does not tell restores nothing: the time, since older updates are kept too;
 * the importance, 400 without that service (Android 12 to 15 VMs, 26/12/2026); the installer's words where Android
 * files an update with the stops the user asks for (11 to 13). Android 14 names it, and the words then change:
 * « killDueToPackageUpdate » on Android 17 (VM, 26/12/2026). The app on the screen (100) is left as it is: the user
 * sees what it shows. So is an end filed over by a start given up (mainProcessEndedByUpdate), which no longer tells
 * who asked for it. Any of the exits: the update may stop a second process it had let start.
 */
@SuppressLint("InlinedApi")
internal fun updateEndedForegroundService(exits: List<PastExit>, mainProcess: String, updatedMs: Long): Boolean = exits.any {
    it.processName == mainProcess && it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE &&
        when (it.reason) {
            ApplicationExitInfo.REASON_PACKAGE_UPDATED ->
                it.timestampMs - updatedMs in -UPDATE_HORIZON_MS..COMPILED_UPDATE_HORIZON_MS
            ApplicationExitInfo.REASON_USER_REQUESTED -> it.description?.contains(INSTALLER_STOP) == true &&
                it.timestampMs - updatedMs in -UPDATE_HORIZON_MS..UPDATE_HORIZON_MS
            else -> false
        }
}

/**
 * Whether no tunnel can have been up when the update made at [updatedMs] came: the main process was not running, or ended
 * then without a foreground service and off the screen. An end filed over by a start given up (« INVALID START ») tells
 * nothing.
 */
@SuppressLint("InlinedApi")
internal fun updateEndedNoTunnel(exits: List<PastExit>, mainProcess: String, updatedMs: Long): Boolean = updatedMs > 0 && exits.none {
    it.processName == mainProcess && it.timestampMs - updatedMs in -UPDATE_HORIZON_MS..COMPILED_UPDATE_HORIZON_MS &&
        (it.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE || it.reason == ApplicationExitInfo.REASON_OTHER)
}

/**
 * Whether an update before the one made at [updatedMs] may have ended a tunnel since the device started ([startedMs]), and
 * nothing answered the app after it ([keptSinceMs]: UpdateNotes.keptSince): what it cost the app then, it still lacks.
 */
@SuppressLint("InlinedApi")
internal fun earlierUpdateMayHaveCut(exits: List<PastExit>, mainProcess: String, updatedMs: Long, startedMs: Long, keptSinceMs: Long): Boolean =
    exits.any {
        it.processName == mainProcess && it.timestampMs >= startedMs && it.timestampMs < updatedMs - UPDATE_HORIZON_MS &&
            it.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE &&
            (it.reason == ApplicationExitInfo.REASON_PACKAGE_UPDATED ||
                it.reason == ApplicationExitInfo.REASON_USER_REQUESTED && it.description?.contains(INSTALLER_STOP) == true) &&
            keptSinceMs < it.timestampMs - COMPILED_UPDATE_HORIZON_MS
    }

/** Whether the app was updated so recently that the update may still have to be announced to it. */
internal fun updatedMomentsAgo(updatedMs: Long, nowMs: Long, horizonMs: Long = UPDATE_HORIZON_MS): Boolean = nowMs - updatedMs in 0..horizonMs

/**
 * How long a process started just after the update must ask SystemUI for no tile (0: ask now). SystemUI binds a
 * tile it still held again a second after the update ended its process. Up to Android 14, it never tries again when
 * that fails, the app being still frozen by the update, or when the update then stops the process it had started: the
 * tile is lost until it lets that binding go. A request made before then keeps it (Android 14 VM, 25 and 26/12/2026:
 * « Connected » for good, without a VPN). Nothing tells whether SystemUI held the tile.
 * Android 10 does not tell when the previous process ended either: before this one started, and any request it made
 * that SystemUI may still hold came within the second and the short wait below, the update stopping it afterwards.
 * A click on the lost tile during a long installation may still make SystemUI hold it longer.
 * Android 8 and 9 are left as they were: no tunnel comes back there, and the tile would say « Connected » all along.
 */
internal fun tileBindingLostMillis(exits: List<PastExit>, mainProcess: String, updatedMs: Long, nowMs: Long, sdk: Int): Long {
    if (sdk < Build.VERSION_CODES.Q || sdk > Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0
    val ends = if (sdk == Build.VERSION_CODES.Q) listOf(minOf(updatedMs + TILE_BOUND_AGAIN_MS + TILE_BINDING_WAIT_MS, nowMs))
        else exits.filter { it.processName == mainProcess && it.timestampMs >= updatedMs - UPDATE_HORIZON_MS }.map { it.timestampMs }
    if (ends.isEmpty()) return 0
    // Not tried yet: the tile, bound again in a moment, ends the wait (VpnQuickTileService.onCreate). Counted from
    // the update as well: a start given up since has put its own time on that end (mainProcessEndedByUpdate).
    if (nowMs - minOf(ends.min(), updatedMs) < TILE_BOUND_AGAIN_MS) return TILE_BINDING_WAIT_MS
    return (ends.max() + TILE_BINDING_KEPT_MS - nowMs).coerceIn(0, TILE_BINDING_KEPT_MS)
}

/**
 * The wait of a new process: [lost], or [left], what was left to one that ended before it asked (null: none was
 * waiting). Then never less than a moment: a click of now, which may be what starts this process, binds the tile
 * before any request, unlike one made during the wait (VpnQuickTileService.onCreate).
 */
internal fun tileWaitMillis(lost: Long, left: Long?): Long =
    if (left == null) lost else maxOf(lost, left, VpnQuickTileService.KEPT_CLICK_MS)

/**
 * Never does any work: its pending job is the durable mark that the process is armed. Unlike a
 * file, a force stop cancels it even when the process is already dead (review vm31r). Two short
 * jobs after an update do little more: one is the mark until the update is announced, the other
 * wakes the process for the tile.
 */
class SystemVpnRestartMark : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        // Ran after its long delay: renewed while this process is still armed.
        SystemVpnResumeSentinel.renewArmed(applicationContext)
        if (params?.jobId == SystemVpnResumeSentinel.TILE_JOB) {
            // The wait for the tile counts only the time the device is awake; this job, all of it: another takes what is
            // left, a minute away at least, as Android 10 wakes the device for it. Awake, this process asks by itself.
            val left = VpnQuickTileService.bindingWaitMillis()
            // Never for the moment left to a click of now alone: a process that ends each time would start again every minute.
            if (left > VpnQuickTileService.KEPT_CLICK_MS) {
                SystemVpnResumeSentinel.awaitTile(applicationContext, left, maxOf(left, TimeUnit.MINUTES.toMillis(1)))
            } else {
                VpnQuickTileService.endBindingWait()
                VpnQuickTileService.requestUpdate(applicationContext)
            }
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}

/**
 * Android ends the process, its tunnel and the sentinel to install an update, and restarts none of
 * them: only its permanent VPN comes back by itself. It announces the update to the new version,
 * which may start a foreground service from there (Android 12+), and the tunnel is restored as after
 * any other death, armed or not (restoreAfterUpdate).
 */
class SystemVpnUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        SystemVpnResumeSentinel.restoreAfterUpdate(context)
        val bridge = AndroidVpnBridge.obtain(context.applicationContext)
        // Whatever asked for the restore: the start of this process does so too, after a death of its own.
        if (!bridge.restartAwaitsHost()) return
        // Until its host runs, only this answer keeps the process: Android ends one left with nothing to do as soon as
        // memory runs low, and nothing would restore the tunnel then (Android 15 VM, 26/12/2026, 88 ms after the return).
        val answer = goAsync()
        val main = Handler(Looper.getMainLooper())
        // The time awake, which Android counts for its own limit and the restore needs: a sleep ends nothing.
        val end = SystemClock.uptimeMillis() + RESTORE_ANSWER_MS
        object : Runnable {
            override fun run() {
                if (bridge.restartAwaitsHost() && SystemClock.uptimeMillis() < end) {
                    main.postDelayed(this, RESTORE_LOOK_MS)
                } else {
                    answer.finish()
                }
            }
        }.run()
    }

    private companion object {
        // Android gives a receiver 10 s at least.
        const val RESTORE_ANSWER_MS = 8_000L
        const val RESTORE_LOOK_MS = 50L
    }
}

/**
 * ActivityManager restart point for the tunnel of a process that died, permanent VPN or not.
 * When the process dies, Android's Vpn unbinds the dead VPN host first and the host's
 * record is then not restarted, even when it is sticky. This unbound, never-foreground
 * START_STICKY service is restarted instead. It does no work itself and runs only while a
 * death would be followed by a restore.
 */
class SystemVpnResumeSentinel : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        // Android 10 to 13 can stop the sticky restart of a just-started (idle) uid before its
        // null start command; onCreate still runs. A creation this process never asked for is
        // ActivityManager's restart after a death.
        if (desired == null) requestRestore(applicationContext)
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent is ActivityManager's sticky restart after a process death. The arming
        // start carries an intent and does nothing.
        if (intent == null) requestRestore(applicationContext)
        return START_STICKY
    }

    companion object {
        private const val LOG_TAG = "FuzeVpnBridge"
        private const val ACTION_ARM = "com.fuzevpn.android.action.ARM_PROCESS_RESTART"
        // The mark's job; its service is checked too, as a library may draw any job id.
        internal const val ARMED_JOB = 0x46555a45
        private const val UPDATE_JOB = ARMED_JOB + 1
        internal const val TILE_JOB = ARMED_JOB + 2
        // The time of the update that UPDATE_JOB is left for; the end of the wait of TILE_JOB (uptime).
        private const val MOMENT = "moment"
        private val ARMED_JOB_DELAY_MS = TimeUnit.DAYS.toMillis(30)
        // One worker: ActivityManager is never called on a caller's thread or under a bridge
        // lock, and a later decision can never be overtaken by an earlier one.
        private val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "fuzevpn-restart-anchor").apply { isDaemon = true }
        }
        private val restoreRequested = AtomicBoolean()
        // The process before this one ended armed. Set as this one starts, read by its receivers.
        @Volatile private var startedArmed = false
        // A command, or the announcement itself, since this process started: what the update ended is no longer to restore.
        @Volatile private var updateSettled = false
        @Volatile private var desired: Boolean? = null
        @Volatile private var applied: Boolean? = null
        @Volatile private var running = false

        /**
         * Called when the process starts, for whichever component. After a death, Android 10 to
         * 13 restart this service and the quick settings tile 10 s apart; when the tile comes
         * first, the idle uid's pending restart of this service is dropped ("Stopping service
         * due to app idle") and it is never created (campaign vm31o, Android 12, 2 deaths of 3).
         * Armed when the previous process died, the restore starts from here instead, but only
         * after an unintended death a moment ago: never after a force stop or a user stop, which
         * ActivityManager itself never follows with a restart (review vm31p), nor yet after an
         * update, which Android announces next (restoreAfterUpdate). A force stop made after the
         * death leaves no exit record, but cancels the mark (vm31r).
         */
        fun restoreAfterDeath(context: Context) {
            if (!wasArmed(context)) return
            // The update that has just ended the tunnel may stop this process as well, and be announced to another:
            // a second mark is left to that announcement alone, before the first goes. No later death reads it.
            if (updatedMomentsAgo(updatedAt(context), System.currentTimeMillis(), updateHorizonMs(Build.VERSION.SDK_INT)) && endedByUpdate(context)) {
                schedule(context, UPDATE_JOB, UPDATE_HORIZON_MS, updatedAt(context))
            }
            // Consumed once: a later process start never acts on this death again.
            forgetArmed(context)
            startedArmed = true
            val restore = diedUnintendedlyMomentsAgo(context)
            Log.i(LOG_TAG, if (restore) "Permanent VPN restart mark: unintended exit" else "Permanent VPN restart mark: not after this exit")
            if (restore) requestRestore(context)
        }

        /**
         * The app was updated (SystemVpnUpdateReceiver). The process start, which comes first, has consumed
         * the mark: what it found decides here, even if the update then stopped that process and started another.
         * A stop asked for before the update had cancelled the mark and erased the record; a command since cancels
         * what was found. Without a mark, the update may come from a version that left none
         * (updateEndedForegroundService): the restore still reads the record first, and does nothing, without a
         * word, unless it is READY. Once 1.4.3 or a later version has left one here, no mark means that nothing was
         * to restore (UpdateNotes).
         */
        fun restoreAfterUpdate(context: Context) {
            val marked = startedArmed || awaitsUpdate(context)
            if (!marked && !updateSettled && updateFoundNoTunnel(context)) UpdateNotes.networkKept(context)
            if (!marked && (updateSettled || !endedTunnelWithoutMark(context))) return
            forgetUpdate(context)
            val restore = !marked || endedByUpdate(context)
            Log.i(LOG_TAG, if (restore) "Permanent VPN restart mark: app updated" else "Permanent VPN restart mark: ended before the update")
            if (restore) requestRestore(context)
        }

        /** The update is announced, or a command comes first: no later announcement restores that tunnel. */
        fun forgetUpdate(context: Context) {
            startedArmed = false
            updateSettled = true
            val app = context.applicationContext
            worker.execute {
                try {
                    app.getSystemService(JobScheduler::class.java)?.cancel(UPDATE_JOB)
                } catch (_: Exception) {
                    // Nothing awaits an update either.
                }
            }
        }

        /**
         * How long the tile must ask for nothing (tileBindingLostMillis). Android may freeze or end this process
         * before then: the job wakes it, or starts another, and either one asks for the tile. Another started before
         * that takes over what is left (tileWaitMillis).
         */
        fun tileBindingLost(context: Context): Long {
            val left = tileWaitLeft(context)
            val now = System.currentTimeMillis()
            val updated = updatedAt(context)
            val exits = if (!updatedMomentsAgo(updated, now)) null
                else pastExits(context) ?: if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) emptyList() else null
            val lost = exits?.let { tileBindingLostMillis(it, context.applicationInfo.processName, updated, now, Build.VERSION.SDK_INT) } ?: 0
            if (lost > maxOf(left ?: 0, 0)) awaitTile(context, lost)
            return tileWaitMillis(lost, left)
        }

        internal fun awaitTile(context: Context, millis: Long, delayMs: Long = millis) =
            schedule(context, TILE_JOB, delayMs, SystemClock.uptimeMillis() + millis)

        /** SystemUI has bound the tile again: nothing is awaited any more. */
        fun tileBound(context: Context) {
            try {
                context.getSystemService(JobScheduler::class.java)?.cancel(TILE_JOB)
            } catch (_: Exception) {
                // The job then only asks for the tile once more.
            }
        }

        // What is left of the wait of a process before this one, 0 or less once it is over: null when none waits any more.
        private fun tileWaitLeft(context: Context): Long? = try {
            context.getSystemService(JobScheduler::class.java)?.getPendingJob(TILE_JOB)
                ?.takeIf { it.service.className == SystemVpnRestartMark::class.java.name }
                ?.let { it.extras.getLong(MOMENT) - SystemClock.uptimeMillis() }
        } catch (_: Exception) {
            null
        }

        // Android 11 records why the previous process ended. Android 10 does not: there, only the
        // sentinel's own restart restores, as before.
        private fun diedUnintendedlyMomentsAgo(context: Context): Boolean {
            val exits = pastExits(context) ?: return false
            return mainProcessDiedUnintendedly(exits, context.applicationInfo.processName, System.currentTimeMillis())
        }

        // Android 10 has no task manager, whose stop leaves the mark: the mark is enough there.
        private fun endedByUpdate(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
            val exits = pastExits(context) ?: return false
            return mainProcessEndedByUpdate(exits, context.applicationInfo.processName, updatedAt(context), Build.VERSION.SDK_INT)
        }

        // Android 10 does not tell how the previous process ended: such an update leaves the VPN off there.
        private fun endedTunnelWithoutMark(context: Context): Boolean {
            if (UpdateNotes.marksLeft(context)) return false
            val exits = pastExits(context) ?: return false
            return updateEndedForegroundService(exits, context.applicationInfo.processName, updatedAt(context))
        }

        // Android 10 does not tell it, nor whether an update before this one found a tunnel up: the doubt lasts there
        // until something answers.
        private fun updateFoundNoTunnel(context: Context): Boolean {
            val exits = pastExits(context) ?: return false
            val main = context.applicationInfo.processName
            val updated = updatedAt(context)
            return updateEndedNoTunnel(exits, main, updated) &&
                !earlierUpdateMayHaveCut(exits, main, updated, UpdateNotes.deviceStartedMs(), UpdateNotes.keptSince(context))
        }

        /** 0, long ago, when Android does not say: read as the process starts, it must never stop the app. */
        private fun updatedAt(context: Context): Long = try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        } catch (_: Exception) {
            0L
        }

        private fun pastExits(context: Context): List<PastExit>? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            return try {
                context.getSystemService(ActivityManager::class.java)
                    ?.getHistoricalProcessExitReasons(context.packageName, 0, 0)
                    ?.map { PastExit(it.processName, it.reason, it.timestamp, it.importance, it.description) }
            } catch (_: Exception) {
                null
            }
        }

        /** At most once per process: the process start, onCreate, the null start and an update may all report it. */
        private fun requestRestore(context: Context) {
            if (!restoreRequested.compareAndSet(false, true)) return
            Log.i(LOG_TAG, "Permanent VPN process restart")
            AndroidVpnBridge.obtain(context.applicationContext).onProcessRestart()
        }

        // The mark is a pending job: a force stop cancels every job of the package, and a boot
        // forgets it: only Android's own start of its permanent VPN restores a tunnel then.
        private fun wasArmed(context: Context): Boolean = try {
            context.getSystemService(JobScheduler::class.java)?.getPendingJob(ARMED_JOB)
                ?.service?.className == SystemVpnRestartMark::class.java.name
        } catch (_: Exception) {
            false
        }

        // Left for one update: another, a moment later, is announced to a process the user may have stopped in between.
        private fun awaitsUpdate(context: Context): Boolean = try {
            val job = context.getSystemService(JobScheduler::class.java)?.getPendingJob(UPDATE_JOB)
            job?.service?.className == SystemVpnRestartMark::class.java.name && job.extras.getLong(MOMENT) == updatedAt(context)
        } catch (_: Exception) {
            false
        }

        private fun schedule(context: Context, job: Int, delayMs: Long, moment: Long) {
            try {
                context.getSystemService(JobScheduler::class.java)?.schedule(
                    JobInfo.Builder(job, ComponentName(context, SystemVpnRestartMark::class.java)).setMinimumLatency(delayMs)
                        .setExtras(PersistableBundle().apply { putLong(MOMENT, moment) }).build(),
                )
            } catch (_: Exception) {
                // Only a process that ends or sleeps too soon misses it.
            }
        }

        private fun forgetArmed(context: Context) {
            try {
                context.getSystemService(JobScheduler::class.java)?.cancel(ARMED_JOB)
            } catch (_: Exception) {
                // Nothing was armed either.
            }
        }

        private fun rememberArmed(context: Context, armed: Boolean) {
            try {
                val jobs = context.getSystemService(JobScheduler::class.java) ?: return
                if (!armed) {
                    jobs.cancel(ARMED_JOB)
                } else {
                    val mark = JobInfo.Builder(ARMED_JOB, ComponentName(context, SystemVpnRestartMark::class.java))
                        .setMinimumLatency(ARMED_JOB_DELAY_MS).build()
                    if (jobs.schedule(mark) != JobScheduler.RESULT_SUCCESS) {
                        Log.w(LOG_TAG, "Permanent VPN restart mark refused")
                    } else {
                        UpdateNotes.markLeft(context)
                    }
                }
            } catch (_: Exception) {
                // The sentinel still covers a restart that does create it.
                Log.w(LOG_TAG, "Permanent VPN restart mark refused")
            }
        }

        /** The mark's job ran after its long delay: renewed while this process is still armed. */
        fun renewArmed(context: Context) {
            val app = context.applicationContext
            worker.execute { if (applied == true) rememberArmed(app, true) }
        }

        /** Records the wanted state; the worker applies the latest one. */
        fun sync(context: Context, armed: Boolean) {
            val app = context.applicationContext
            desired = armed
            worker.execute {
                val target = desired ?: return@execute
                // Running is checked too: ActivityManager may have stopped the service itself.
                if (target == applied && target == running) return@execute
                val intent = Intent(app, SystemVpnResumeSentinel::class.java)
                try {
                    if (target) app.startService(intent.setAction(ACTION_ARM)) else app.stopService(intent)
                    applied = target
                    rememberArmed(app, target)
                    Log.i(LOG_TAG, if (target) "Permanent VPN restart armed" else "Permanent VPN restart disarmed")
                } catch (_: IllegalStateException) {
                    applied = null
                    Log.w(LOG_TAG, "Permanent VPN restart anchor refused")
                } catch (_: SecurityException) {
                    applied = null
                    Log.w(LOG_TAG, "Permanent VPN restart anchor refused")
                }
            }
        }
    }
}
