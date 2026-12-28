package com.fuzevpn.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Permanent VPN after a process death (campaign 74018, P2). ActivityManager restarts an
 * unbound sticky service, never the VPN host Android unbound first. The bridge-host suite
 * fakes that service and SharedVpnHost, so the Android wiring is pinned in the source here.
 */
class SystemVpnProcessRestartWiringTest {
    private fun source(path: String): String = listOf("src/main", "android/app/src/main")
        .map { File(it, path) }
        .first { it.isFile }
        .readText()

    private fun kotlin(name: String) = source("kotlin/com/fuzevpn/android/$name")
    private val bridge = kotlin("AndroidVpnBridge.kt")
    private val sentinel = kotlin("SystemVpnResumeSentinel.kt")
    private val host = kotlin("SharedVpnHost.kt")

    @Test fun theSentinelIsAPrivateUnboundBackgroundService() {
        val manifest = source("AndroidManifest.xml")
        val at = manifest.indexOf("android:name=\"com.fuzevpn.android.SystemVpnResumeSentinel\"")
        assertTrue(manifest, at >= 0)
        val entry = manifest.substring(manifest.lastIndexOf("<service", at), manifest.indexOf("/>", at) + 2)
        assertTrue(entry, entry.contains("android:exported=\"false\""))
        assertTrue(entry, entry.contains("android:stopWithTask=\"false\""))
        assertFalse(entry, entry.contains("foregroundServiceType"))
        assertFalse(entry, entry.contains("permission"))
        assertFalse(entry, entry.contains("intent-filter"))
    }

    // SystemUI saves the tile when the device stops: the app must hear of it, and Android wait for the answer.
    @Test fun theApplicationClearsTheTileBeforeTheDeviceStops() {
        val application = block(host, "    override fun onCreate() {")
        assertTrue(application, application.contains("IntentFilter(Intent.ACTION_SHUTDOWN)"))
        // A process that starts draws the tile again: an abrupt end left what it said before.
        assertTrue(application, application.indexOf("VpnQuickTileService.requestUpdate(this)") > application.indexOf("AndroidVpnBridge.obtain(this)"))
        val received = block(application, "override fun onReceive(context: Context, intent: Intent)")
        val held = received.indexOf("val answer = goAsync()")
        assertTrue(received, held >= 0 && received.indexOf("VpnQuickTileService.onDeviceStopping(") > held &&
            received.contains("{ main.postDelayed(finish, TILE_SAVE_MS) }") &&
            received.contains("main.postDelayed(finish, if (VpnQuickTileService.tileDrawn) TILE_DRAW_MS else TILE_SAVE_MS)") &&
            received.contains("val finish = Runnable { if (!answered) { answered = true; answer.finish() } }"))
        // The bridge-host suite only knows a process started long after the device.
        assertTrue(kotlin("VpnQuickTileService.kt").contains("settledAt = systemUiSettledAt(Process.getStartElapsedRealtime())"))
    }

    @Test fun onlyARestartThisProcessDidNotRequestRestores() {
        val start = block(sentinel, "override fun onStartCommand(")
        assertTrue(start, start.contains("return START_STICKY"))
        assertTrue(start, start.contains("if (intent == null) requestRestore(applicationContext)"))
        // Android 10-13 may drop the null start of a restarted service; onCreate still runs.
        assertTrue(block(sentinel, "override fun onCreate()").contains("if (desired == null) requestRestore(applicationContext)"))
        val request = block(sentinel, "private fun requestRestore(context: Context)")
        val once = request.indexOf("restoreRequested.compareAndSet(false, true)")
        assertTrue(request, once >= 0 && once < request.indexOf(".onProcessRestart()"))
        assertFalse(sentinel, sentinel.contains("startForeground"))
    }

    // Campaign vm31o, Android 12: after a death, ActivityManager restarted the quick settings tile
    // first, then dropped the idle uid's pending restart of the sentinel ("Stopping service due to
    // app idle"), which was never created: no restore in 2 deaths of 3. Any process start of a
    // process that died armed restores, through the same once-per-process request.
    @Test fun aProcessThatDiedArmedRestoresWhicheverComponentStartsIt() {
        val application = block(host, "    override fun onCreate() {")
        val obtain = application.indexOf("AndroidVpnBridge.obtain(this)")
        assertTrue(application, obtain >= 0 && application.indexOf("SystemVpnResumeSentinel.restoreAfterDeath(this)") > obtain)
        val after = block(sentinel, "fun restoreAfterDeath(context: Context)")
        val consumed = after.indexOf("forgetArmed(context)")
        val decided = after.indexOf("val restore = diedUnintendedlyMomentsAgo(context)")
        assertTrue(after, after.indexOf("if (!wasArmed(context)) return") in 0 until consumed && decided > consumed &&
            after.indexOf("if (restore) requestRestore(context)") > decided)
        // Review vm31p: a force stop, a user stop or an update is never followed by a restart:
        // only an unintended death of the main process a moment ago (ProcessRestartExitTest).
        // Review vm31r: the WebView renderer's exit is filed under the package too, so every
        // record is read and the main process's newest one decides.
        val exits = block(sentinel, "private fun pastExits(context: Context): List<PastExit>?")
        assertTrue(exits, exits.contains("if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null") &&
            exits.contains("getHistoricalProcessExitReasons(context.packageName, 0, 0)"))
        val died = block(sentinel, "private fun diedUnintendedlyMomentsAgo(context: Context): Boolean")
        assertTrue(died, died.contains("val exits = pastExits(context) ?: return false") &&
            died.contains("mainProcessDiedUnintendedly(exits, context.applicationInfo.processName, System.currentTimeMillis())"))
        // The marker follows exactly what the worker applied, armed or disarmed.
        val sync = block(sentinel, "fun sync(context: Context, armed: Boolean)")
        val applied = sync.indexOf("applied = target")
        assertTrue(sync, applied >= 0 && sync.indexOf("rememberArmed(app, target)") > applied)
        assertTrue(block(sentinel, "fun renewArmed(context: Context)").contains("worker.execute { if (applied == true) rememberArmed(app, true) }"))
        assertTrue(sentinel, sentinel.split("rememberArmed(").size == 4)
        // Unreadable: not armed, never a crash in Application.onCreate.
        assertTrue(exits, exits.contains("} catch (_: Exception) {"))
        val read = sentinel.substring(sentinel.indexOf("private fun wasArmed(context: Context)"), sentinel.indexOf("private fun rememberArmed("))
        assertTrue(read, read.contains("} catch (_: Exception) {") && read.contains("false"))
    }

    // Audit of 24/12/2026: an update ends the process, the tunnel and the sentinel, and nothing brought
    // the VPN back without the permanent VPN. The process start runs before the receiver and consumes the mark:
    // it remembers that it was armed, and the update restores through the same once-per-process request.
    @Test fun anUpdateOfAnArmedAppRestoresItsTunnel() {
        val manifest = source("AndroidManifest.xml")
        val at = manifest.indexOf("android:name=\"com.fuzevpn.android.SystemVpnUpdateReceiver\"")
        assertTrue(manifest, at >= 0)
        val entry = manifest.substring(manifest.lastIndexOf("<receiver", at), manifest.indexOf("</receiver>", at))
        // Android itself reaches a receiver that is not exported; no other app can.
        assertTrue(entry, entry.contains("android:exported=\"false\""))
        assertEquals(entry, listOf("android.intent.action.MY_PACKAGE_REPLACED"),
            Regex("<action android:name=\"([^\"]+)\"").findAll(entry).map { it.groupValues[1] }.toList())
        val receiver = block(sentinel, "class SystemVpnUpdateReceiver : BroadcastReceiver()")
        assertTrue(receiver, receiver.contains(
            "if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return"))
        // A restore the start of the process asked for is waited for too, and nothing else.
        val asked = receiver.indexOf("if (!bridge.restartAwaitsHost()) return")
        assertTrue(receiver, asked > receiver.indexOf("SystemVpnResumeSentinel.restoreAfterUpdate(context)"))
        // Android 15 VM, 26/12/2026: once it had answered, Android ended the process for memory, 88 ms later, before
        // the host of the restore ran. The answer now waits for that host, looked at from the main thread, 8 s at most.
        val held = receiver.indexOf("val answer = goAsync()")
        assertTrue(receiver, held > asked && receiver.contains("Handler(Looper.getMainLooper())"))
        val look = block(receiver, "override fun run()")
        assertTrue(look, look.contains(
            "if (bridge.restartAwaitsHost() && SystemClock.uptimeMillis() < end) {"))
        assertTrue(look, look.indexOf("main.postDelayed(this, RESTORE_LOOK_MS)") in 0 until look.indexOf("answer.finish()"))
        assertEquals("answered once", 1, receiver.split("answer.finish()").size - 1)
        assertTrue(receiver, receiver.contains("}.run()") && receiver.contains("RESTORE_ANSWER_MS = 8_000L"))
        assertTrue(bridge, bridge.contains(
            "internal fun restartAwaitsHost(): Boolean = systemStartJob?.isActive == true && !SharedVpnHost.running()"))
        val start = block(sentinel, "fun restoreAfterDeath(context: Context)")
        assertTrue(start, start.indexOf("startedArmed = true") > start.indexOf("if (!wasArmed(context)) return"))
        assertEquals("only what the process start found", 1, sentinel.split("startedArmed = true").size - 1)
        val update = block(sentinel, "fun restoreAfterUpdate(context: Context)")
        val armed = update.indexOf("val marked = startedArmed || awaitsUpdate(context)")
        val ended = update.indexOf("val restore = !marked || endedByUpdate(context)")
        assertTrue(update, armed >= 0 && ended > armed && update.indexOf("if (restore) requestRestore(context)") > ended)
        // Without a mark, only what a version up to 1.4.0 leaves, and nothing once a command or the announcement came.
        val unmarked = update.indexOf("if (!marked && (updateSettled || !endedTunnelWithoutMark(context))) return")
        assertTrue(update, unmarked in armed until update.indexOf("forgetUpdate(context)"))
        val without = block(sentinel, "private fun endedTunnelWithoutMark(context: Context): Boolean")
        // Where a version that marks has left one, no mark means a stop, or nothing to restore.
        assertTrue(without, without.indexOf("if (UpdateNotes.marksLeft(context)) return false") in 0 until without.indexOf("pastExits(context)"))
        assertTrue(block(sentinel, "private fun rememberArmed(context: Context, armed: Boolean)")
            .contains("Log.w(LOG_TAG, \"Permanent VPN restart mark refused\")\n                    } else {\n                        UpdateNotes.markLeft(context)"))
        assertTrue(without, without.contains("val exits = pastExits(context) ?: return false") &&
            without.contains("updateEndedForegroundService(exits, context.applicationInfo.processName, updatedAt(context))"))
        assertEquals("never after a death", 2, sentinel.split("endedTunnelWithoutMark(").size - 1)
        assertTrue(sentinel, sentinel.contains("PastExit(it.processName, it.reason, it.timestamp, it.importance, it.description)"))
        // The restore reads the record before anything else, and leaves without a word unless it is READY.
        val eligible = block(bridge, "private fun checkProcessRestartEligible(")
        assertTrue(eligible, eligible.contains("isResumable"))
        val byUpdate = block(sentinel, "private fun endedByUpdate(context: Context): Boolean")
        assertTrue(byUpdate, byUpdate.contains("if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true") &&
            byUpdate.contains("mainProcessEndedByUpdate(exits, context.applicationInfo.processName, updatedAt(context), Build.VERSION.SDK_INT)"))
        // Read as every process starts (Application.onCreate): a failure means no recent update, never a crash.
        assertTrue(sentinel, sentinel.contains("""
            |        private fun updatedAt(context: Context): Long = try {
            |            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            |        } catch (_: Exception) {
            |            0L
            |        }""".trimMargin()))
    }

    // Android 14 VM, 25/12/2026: a process SystemUI starts for the tile while the app is updated is stopped as the update
    // ends, before the announcement. Its start had consumed the mark, or a session renewal disarmed (« Permanent VPN
    // restart disarmed » without a tunnel, 23:02:19): the process of the announcement no longer knew it was armed.
    @Test fun theMarkOutlivesAProcessTheUpdateStopsBeforeItIsAnnounced() {
        val start = block(sentinel, "fun restoreAfterDeath(context: Context)")
        val left = start.indexOf("schedule(context, UPDATE_JOB, UPDATE_HORIZON_MS, updatedAt(context))")
        // Left before the first mark goes: the process may be stopped at any point.
        assertTrue(start, left > start.indexOf("if (!wasArmed(context)) return") && left < start.indexOf("forgetArmed(context)"))
        assertTrue(start, start.substring(0, left).trimEnd().endsWith(
            "if (updatedMomentsAgo(updatedAt(context), System.currentTimeMillis(), updateHorizonMs(Build.VERSION.SDK_INT)) && endedByUpdate(context)) {"))
        assertFalse("no death reads it", start.contains("awaitsUpdate("))
        assertEquals("read by the announcement alone", 3, sentinel.split("awaitsUpdate(").size)
        val awaits = block(sentinel, "private fun awaitsUpdate(context: Context): Boolean")
        assertTrue(awaits, awaits.contains("getPendingJob(UPDATE_JOB)"))
        // For the update it was left for, and no other: two updates within a minute, the app stopped from the task manager in between.
        assertTrue(awaits, awaits.contains(
            "job?.service?.className == SystemVpnRestartMark::class.java.name && job.extras.getLong(MOMENT) == updatedAt(context)"))
        // The announcement and every command take it back; a state without a tunnel (sync) does not.
        val update = block(sentinel, "fun restoreAfterUpdate(context: Context)")
        assertTrue(update, update.indexOf("forgetUpdate(context)") in 0 until update.indexOf("val restore = !marked || endedByUpdate(context)"))
        val forget = block(sentinel, "fun forgetUpdate(context: Context)")
        assertTrue(forget, forget.contains("startedArmed = false") && forget.contains("updateSettled = true") && forget.contains(".cancel(UPDATE_JOB)"))
        val hold = block(bridge, "internal fun holdProcessRestart(): () -> Unit")
        assertTrue(hold, hold.contains("SystemVpnResumeSentinel.forgetUpdate(appContext)"))
        val sync = block(sentinel, "fun sync(context: Context, armed: Boolean)")
        assertFalse(sync, sync.contains("forgetUpdate") || sync.contains("UPDATE_JOB"))
        // A job like the first mark, for a moment: a force stop or a boot forgets it.
        val schedule = block(sentinel, "private fun schedule(context: Context, job: Int, delayMs: Long, moment: Long)")
        assertTrue(schedule, schedule.contains("JobInfo.Builder(job, ComponentName(context, SystemVpnRestartMark::class.java)).setMinimumLatency(delayMs)"))
        assertTrue(schedule, schedule.contains(".setExtras(PersistableBundle().apply { putLong(MOMENT, moment) })"))
    }

    // Same VM: the tile kept « Connected » without a VPN, because this process asked SystemUI for it too soon.
    @Test fun afterAnUpdateTheTileWaitsUntilSystemUiCanBindItAgain() {
        val application = block(host, "    override fun onCreate() {")
        val held = application.indexOf("VpnQuickTileService.holdRequests(SystemVpnResumeSentinel.tileBindingLost(this))")
        // The bridge, built next, may ask for the tile by itself.
        assertTrue(application, held in 0 until application.indexOf("AndroidVpnBridge.obtain(this)"))
        val lost = block(sentinel, "fun tileBindingLost(context: Context): Long")
        // Android freezes an app without a tunnel within seconds: a job wakes it.
        assertTrue(lost, lost.contains("if (!updatedMomentsAgo(updated, now)) null") && lost.contains("if (lost > maxOf(left ?: 0, 0)) awaitTile(context, lost)"))
        // Android 10 records no exit: that is no reason not to wait.
        assertTrue(lost, lost.contains("pastExits(context) ?: if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) emptyList() else null"))
        // The job says when the wait ends, in time awake: a process started before that takes over what is left of it.
        assertTrue(sentinel, sentinel.contains("schedule(context, TILE_JOB, delayMs, SystemClock.uptimeMillis() + millis)"))
        assertTrue(lost, lost.contains("val left = tileWaitLeft(context)") && lost.contains("return tileWaitMillis(lost, left)"))
        val left = block(sentinel, "private fun tileWaitLeft(context: Context): Long?")
        assertTrue(left, left.contains("getPendingJob(TILE_JOB)") && left.contains("?.takeIf { it.service.className == SystemVpnRestartMark::class.java.name }") &&
            left.contains("it.extras.getLong(MOMENT) - SystemClock.uptimeMillis()"))
        assertTrue(block(sentinel, "fun tileBound(context: Context)").contains(".cancel(TILE_JOB)"))
        // SystemUI counts the time awake, the job all of it: after a sleep, another job takes what is left of the wait.
        val job = block(sentinel, "override fun onStartJob(params: JobParameters?): Boolean")
        assertTrue(job, job.contains("if (params?.jobId == SystemVpnResumeSentinel.TILE_JOB) {") &&
            job.contains("val left = VpnQuickTileService.bindingWaitMillis()") && job.contains("if (left > VpnQuickTileService.KEPT_CLICK_MS) {") &&
            job.contains("SystemVpnResumeSentinel.awaitTile(applicationContext, left, maxOf(left, TimeUnit.MINUTES.toMillis(1)))") &&
            job.indexOf("VpnQuickTileService.endBindingWait()") in 0 until job.indexOf("VpnQuickTileService.requestUpdate(applicationContext)"))
        val service = kotlin("VpnQuickTileService.kt")
        assertTrue(service, service.contains("internal fun bindingWaitMillis(): Long = bindingLostUntil - SystemClock.uptimeMillis()"))
        assertTrue(service, service.contains(
            "if (systemUiSettled) bindingWaitMillis() else maxOf(settledAt - SystemClock.elapsedRealtime(), bindingWaitMillis())"))
        val request = block(service, "private fun requestListening(context: Context)")
        val wait = request.indexOf("val wait = quietMillis()")
        assertTrue(request, wait >= 0 && request.indexOf("if (quietMillis() > 0) return") > wait)
    }

    // Review vm31r: a force stop made while the process is already dead records no exit, and a
    // file marker survived it. The mark is a pending job instead: a force stop cancels every job
    // of the package, so no later start restores.
    @Test fun theMarkIsAJobThatAForceStopCancels() {
        val read = block(sentinel, "private fun wasArmed(context: Context): Boolean")
        assertTrue(read, read.contains("getPendingJob(ARMED_JOB)") && read.contains("?.service?.className == SystemVpnRestartMark::class.java.name"))
        assertTrue(block(sentinel, "private fun forgetArmed(context: Context)").contains(".cancel(ARMED_JOB)"))
        val remember = block(sentinel, "private fun rememberArmed(context: Context, armed: Boolean)")
        assertTrue(remember, remember.contains("jobs.cancel(ARMED_JOB)") && remember.contains(".setMinimumLatency(ARMED_JOB_DELAY_MS)"))
        // Never persisted: a boot forgets it, as Android's own permanent VPN start covers the boot.
        assertFalse(sentinel, sentinel.contains("setPersisted") || sentinel.contains("getSharedPreferences"))
        val job = block(sentinel, "override fun onStartJob(params: JobParameters?): Boolean")
        assertTrue(job, job.contains("SystemVpnResumeSentinel.renewArmed(applicationContext)") && job.contains("return false"))
        val manifest = source("AndroidManifest.xml")
        val at = manifest.indexOf("android:name=\"com.fuzevpn.android.SystemVpnRestartMark\"")
        assertTrue(manifest, at >= 0)
        val entry = manifest.substring(manifest.lastIndexOf("<service", at), manifest.indexOf("/>", at) + 2)
        assertTrue(entry, entry.contains("android:exported=\"false\"") && entry.contains("android:permission=\"android.permission.BIND_JOB_SERVICE\""))
        assertFalse(entry, entry.contains("intent-filter"))
    }

    @Test fun activityManagerIsCalledOnlyFromTheWorker() {
        val sync = block(sentinel, "fun sync(context: Context, armed: Boolean)")
        val worker = sync.indexOf("worker.execute {")
        assertTrue(sync, worker >= 0)
        assertTrue(sync, sync.indexOf("startService(") > worker && sync.indexOf("stopService(") > worker)
        assertTrue(sentinel, sentinel.split("startService(").size == 2 && sentinel.split("stopService(").size == 2)
    }

    @Test fun everyDurableResumeWriteUpdatesTheArming() {
        assertTrue(bridge.contains("writeRaw = { writeSlot(SecureStorageKeyPolicy.systemVpnResume(), it); noteDurableResume(it) }"))
        // A guest's new session writes the record it moves and the one it renews in the same way.
        val renewal = block(bridge, "private fun replaceStoredGuestSession(")
        val commit = block(renewal, "fun commit(encodedResume: String)")
        assertTrue(commit, commit.contains("noteDurableResume(encodedResume)"))
        assertTrue(renewal, renewal.split("updateSlotsAtomically(").size == 2 && commit.contains("updateSlotsAtomically("))
        assertTrue(renewal, Regex("""resumeRegistry\.(moveSession|renewSession)\(.*::commit\)""").findAll(renewal).count() == 2)
    }

    @Test fun aHostLossDisarmsBeforeAnythingIsPosted() {
        for (event in listOf("\"onHostRevoked\" -> {", "\"onHostDestroyed\" -> {")) {
            val body = block(host, event)
            val hold = body.indexOf("holdProcessRestart()")
            assertTrue(body, hold >= 0 && hold < body.indexOf("callbackHandler.post"))
            // Without a tunnel or a restore lost, the hold is released first (onHostDestroyed then tells the
            // bridge that host is gone, campaign 28/11, E2).
            assertTrue(body, Regex("""else(\s*\{)?\s*release\(\)""").containsMatchIn(body))
        }
    }

    @Test fun commandsDisarmAtReceiptAndTheRestoreChecksBeforeActing() {
        val call = block(bridge, "override fun onMethodCall(call: MethodCall, result: MethodChannel.Result)")
        val hold = call.indexOf("ReleasingResult(result, holdProcessRestart())")
        assertTrue(call, hold >= 0 && hold < call.indexOf("cancelSystemStart()"))
        val byUser = call.substring(call.indexOf("\"disconnectByUser\" ->"))
        assertTrue(byUser, byUser.indexOf("holdProcessRestart()") in 0 until byUser.indexOf("cancelSystemStart()"))
        val tile = block(bridge, "internal fun toggleFromQuickTile(")
        assertTrue(tile, tile.indexOf("holdProcessRestart()") in 0 until tile.indexOf("cancelSystemStart()"))
        assertTrue(tile, tile.contains(".invokeOnCompletion { release() }"))
        val restore = block(bridge, "private fun startSystemRestore(selfStarted: Boolean)")
        val reserve = restore.indexOf("resumeRegistry.reserve(")
        // The host that runs the engine starts once the record is reserved.
        assertTrue(restore, reserve >= 0 && reserve < restore.lastIndexOf("SharedVpnHost.start(appContext)"))
        val prepare = restore.indexOf("ensureVpnAuthorized(publishFailure = !selfStarted)")
        // Even Android's first attempt may have waited for unlock or for the mutex.
        assertTrue(restore, prepare >= 0 && restore.substring(0, prepare).trimEnd().lines().last().trim() == "checkPermanentVpnStillOurs()")
        // The supersede check and the end of "unreserved" are one step, right before reserving (the
        // wait for a network, earlier, checks it too before it shows anything).
        val handOver = restore.indexOf("if (systemStartJob !== job) throw CancellationException", prepare)
        assertTrue(restore, handOver in prepare until reserve)
        for (shown in listOf("fun showRestoreStep(waiting: Boolean)", "suspend fun holdWaitingHost(forNetwork: Boolean)")) {
            val step = block(restore, shown)
            assertTrue(step, step.indexOf("if (systemStartJob !== job) throw CancellationException") in
                0 until step.indexOf("\"system_vpn_restoring\", restore = true,"))
        }
        assertTrue(restore, restore.indexOf("processRestartUnreserved = false", handOver) in handOver until reserve)
        val eligible = restore.indexOf("checkProcessRestartEligible(")
        assertTrue(restore, eligible >= 0 && eligible < reserve)
        // A VPN of another profile is listed by allNetworks but never revoked by prepare().
        val owner = block(bridge, "private fun activeVpn()")
        assertTrue(owner, owner.contains("connectivity.activeNetwork"))
        assertTrue(bridge.contains("private fun syncProcessRestart() = synchronized(processRestartSyncLock)"))
        // NetworkCapabilities.getOwnerUid exists only from Android 11; the restart runs from 10.
        assertEquals(1, Regex("ownerUid").findAll(bridge).count())
        assertTrue(owner, owner.indexOf("Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> ActiveVpn.UNKNOWN") in
            0 until owner.indexOf("ownerUid"))
    }

    // Campaign 26/11 (N4, D1): offline, the restart waited 30 s for a network, then gave up for good.
    // It now waits with no deadline, its host in the foreground (Android neither idles nor freezes
    // the process), the record READY and the restart armed; it reserves only once a network is there
    // and everything has been checked again.
    @Test fun aRestartWithoutNetworkWaitsInTheForegroundBeforeReservingAnything() {
        val restore = block(bridge, "private fun startSystemRestore(selfStarted: Boolean)")
        // One function holds that host, for a missing network as for a storage that refused one access (24/12/2026).
        val hold = block(restore, "suspend fun holdWaitingHost(forNetwork: Boolean): Boolean")
        assertTrue(hold, hold.indexOf("SharedVpnHost.start(appContext)") in 0 until hold.indexOf("processRestartWaiting = true"))
        assertFalse(hold, hold.contains("resumeRegistry."))
        val eligible = restore.indexOf("checkProcessRestartEligible(")
        // The profile's network: validated, or only present where the stealth engine may carry it.
        val offline = restore.indexOf("if (!restoreHasNetwork(saved.profile)) {")
        val waitingHost = restore.indexOf("lateHost = holdWaitingHost(forNetwork = true)")
        val wait = restore.indexOf("awaitSystemVpnNetwork(")
        // The reservation checks again what the wait may have outlived: record, session, identity,
        // consent, another VPN and the permanent VPN, before prepare() (review of D1, 27/11).
        val again = restore.indexOf("if (selfStarted && !vpnDisclosureAccepted()) throw VpnNativeException(\"vpn_disclosure_required\")", wait)
        val ours = restore.indexOf("checkPermanentVpnStillOurs()", wait)
        val prepare = restore.indexOf("ensureVpnAuthorized(publishFailure = !selfStarted)", wait)
        val unarmed = restore.indexOf("processRestartWaiting = false")
        val reserve = restore.indexOf("resumeRegistry.reserve(")
        assertTrue(restore, eligible in 0 until offline && offline < waitingHost && waitingHost < wait)
        assertTrue(restore, restore.indexOf("resumeRegistry.snapshot()", wait) in wait until again)
        assertTrue(restore, wait < again && again < ours && ours < prepare && prepare < unarmed && unarmed < reserve)
        assertEquals(restore, 1, restore.split("checkProcessRestartEligible(").size - 1)
        // Between the waiting host and the reservation: no write of the record, no engine, no deadline.
        val waiting = restore.substring(waitingHost, reserve)
        for (forbidden in listOf("resumeRegistry.arm(", "resumeRegistry.block(", "resumeRegistry.complete(",
            "resumeRegistry.invalidate(", "connectWireGuard(", "reconnectOpenVpn(", "timeoutMillis", "withTimeout")) {
            assertFalse(forbidden, waiting.contains(forbidden))
        }
        assertTrue(hold, hold.contains("syncProcessRestart()") &&
            hold.contains("lateHost = !SharedVpnHost.awaitRunning(HOST_RUNNING_WAIT_MS)"))
        // A host late in the foreground: the sentinel's start may have been refused, armed again once it
        // runs, by a job that is not the restore's child and ends with the wait (review of D1, 27/11).
        val rearm = restore.indexOf("val rearm = if (lateHost) armOnceHostRuns() else null", waitingHost)
        assertTrue(restore, rearm in waitingHost until wait && restore.indexOf("rearm?.cancel()", wait) > wait)
        val late = block(bridge, "private fun armOnceHostRuns(): Job = operationScope.launch")
        assertTrue(late, late.contains("SharedVpnHost.awaitRunning(HOST_RUNNING_WAIT_MS)") && late.contains("syncProcessRestart()"))
        // Its notification says the wait, and that the traffic is not protected unless Android blocks it
        // (VM campaign of 28/11, E1).
        assertTrue(hold, hold.contains("requiresAction = trafficUnprotected(), isWaitingForNetwork = forNetwork, amnezia = amnezia)"))
        // Unused, that host stops at the end, whatever ended the wait first (a plain disconnect shows
        // IDLE and keeps the host); a newer system start keeps it, and a dead process's host is released.
        val end = restore.substring(restore.indexOf("} finally {"))
        assertTrue(end, end.contains("val stop = (waitingHost && !hostStarted || relinquished) && activeProtocol == null && !systemStartInFlight &&"))
        assertTrue(end, end.contains("synchronized(stateLock) { currentState }.status == VpnStatus.IDLE)"))
        assertTrue(end, end.contains("val endsShown = orphan != null && activeProtocol == null && (shown === orphan ||"))
        assertTrue(end, end.contains("if (selfStarted && !restored) withContext(NonCancellable) { releaseOrphanedHost() }"))
        // Third review (27/11): the waiting host stops before the cleanup's IDLE (Android's false for a
        // host with no established VPN would stay published), and that IDLE is decided and shown in one
        // step with Android's own start, under systemStartLock, never from a decision read earlier.
        val stopped = end.indexOf("try { SharedVpnHost.stopIfNotPermanent() } finally { endHostRelease(release) }")
        val idle = end.indexOf("if (endsShown && synchronized(stateLock) { currentState } === shown) showIdleWithoutTunnelLocked()")
        assertTrue(end, stopped >= 0 && idle > stopped)
        val step = end.lastIndexOf("synchronized(systemStartLock) {", idle)
        assertTrue(end, step > stopped && end.indexOf("if (systemStartJob !== job && systemStartJob?.isActive == true || activeProtocol != null)", step) in step until idle)
        assertTrue(end, end.indexOf("else if (release != null) republishIdleAfterHostStop()", idle) > idle)
        val ending = restore.substring(restore.indexOf("val orphan = synchronized(systemStartLock)"))
        assertFalse(ending, ending.contains("disconnectLocked("))
        assertTrue(bridge, bridge.contains("private fun showIdleWithoutTunnelLocked() {"))
        val stopByUser = block(bridge, "private suspend fun disconnect(userInitiated: Boolean")
        val hostStop = stopByUser.indexOf("SharedVpnHost.stopIfNotPermanent()")
        assertTrue(stopByUser, hostStop >= 0 &&
            stopByUser.indexOf("synchronized(systemStartLock) { republishIdleAfterHostStop() }", hostStop) > hostStop)
        // Second pass (27/11): the network the restart's first look found is looked at again under the
        // mutex just before reserving; only a restart that found none waits, and only with its host.
        assertTrue(restore, restore.contains("if (waitingHost) try {"))
        // The same network as that first look: the profile it read decides which (restoreHasNetwork).
        val recheck = restore.indexOf(
            "if (selfStarted && !waitingHost && !(lookedAt?.let(::restoreHasNetwork) ?: openVpn.hasUsableNetwork())) {")
        assertTrue(restore, restore.indexOf("return@withTunnelOperation null", recheck) in recheck until recheck + 200)
        assertTrue(restore, restore.indexOf("lookedAt = saved.profile") in eligible until offline)
        assertTrue(restore, recheck in wait until restore.indexOf("resumeRegistry.snapshot()", wait))
        assertTrue(restore, restore.contains("while (reserved == null) {") && restore.contains("if (selfStarted && !waitingHost) {"))
        // The wait over, what it showed of the record is read again before the cleanup publishes.
        val cleanup = restore.substring(restore.indexOf("val orphan = synchronized(systemStartLock)"))
        val refresh = cleanup.indexOf("systemProtectionSnapshot(refresh = true)")
        assertTrue(cleanup, refresh in 0 until cleanup.indexOf("showIdleWithoutTunnelLocked()"))
    }

    // Audit 9/12, A3: Android's own start of the permanent VPN reserved its record at once, then
    // waited for a network: a shutdown or a death during that wait left RESERVED, which the next start
    // refuses for good. It now waits before the reservation, the record READY and the restart armed,
    // and reserves once the network is back and everything has been checked again. The bridge-host
    // suite pins that behaviour; the place of each step in the source is pinned here.
    @Test fun androidsStartWithoutANetworkWaitsBeforeReservingAnything() {
        val restore = block(bridge, "private fun startSystemRestore(selfStarted: Boolean)")
        val snapshot = restore.indexOf("val saved = resumeRegistry.snapshot() ?: throw VpnNativeException(\"system_vpn_resume_unavailable\")")
        val resumable = restore.indexOf("if (!saved.isResumable) throw VpnNativeException(saved.errorCode ?: \"system_vpn_resume_blocked\")")
        val prepare = restore.indexOf("ensureVpnAuthorized(publishFailure = !selfStarted)")
        // A process restart that already waited on its own host waits the same way (24/12/2026).
        val offline = restore.indexOf("if ((!selfStarted || waitingHost) && !restoreHasNetwork(saved.profile)) {")
        val reserve = restore.indexOf("resumeRegistry.reserve(")
        // The look comes after every check that precedes the reservation, and before it: an absent,
        // blocked or RESERVED record, a session, an identity or a consent that fails still fails at once.
        assertTrue(restore, snapshot >= 0 && snapshot < resumable && resumable < prepare && prepare < offline && offline < reserve)
        val waits = restore.indexOf("return@withTunnelOperation null", offline)
        assertTrue(restore, waits in offline until reserve)
        // On the way to that wait: no write of the record, no admission, no engine, no host.
        val unreserved = restore.substring(offline, waits)
        for (forbidden in listOf("resumeRegistry.", "systemStartPublicationEpoch.incrementAndGet()", "connectWireGuard(",
            "reconnectOpenVpn(", "SharedVpnHost.start(", "processRestartUnreserved")) {
            assertFalse(forbidden, unreserved.contains(forbidden))
        }
        // The wait is shown once, then the restart is armed for it: the record just read is READY.
        val once = unreserved.indexOf("if (waitShown != true) {")
        val shown = unreserved.indexOf("showRestoreStep(waiting = true)")
        val armed = unreserved.indexOf("armReadyWait()")
        assertTrue(unreserved, once >= 0 && once < shown && shown < armed)
        assertTrue(unreserved, unreserved.indexOf("readyWait = saved.profile") > armed)
        val arming = block(restore, "fun armReadyWait()")
        val current = arming.indexOf("if (systemStartJob !== job) throw CancellationException")
        val waiting = arming.indexOf("if (selfStarted) processRestartWaiting = true else systemStartReadyWait = job")
        val stored = arming.indexOf("resumeArmedInStorage = true")
        assertTrue(arming, current >= 0 && current < waiting && waiting < stored && stored < arming.indexOf("syncProcessRestart()"))
        // What it shows is the step a reserved restore shows, declared before the reservation loop; the
        // flag its cleanup reads, before the job's try.
        val loop = restore.indexOf("while (reserved == null) {")
        assertTrue(restore, restore.indexOf("fun showRestoreStep(waiting: Boolean) {") in 0 until loop)
        assertEquals(restore, 1, restore.split("fun showRestoreStep(").size - 1)
        assertTrue(restore, restore.indexOf("var readyWaitShown = false") in 0 until restore.indexOf("awaitUserUnlock(epoch)"))
        // Reserving ends that wait's arming: the write of RESERVED disarms (everyDurableResumeWriteUpdatesTheArming).
        val cleared = restore.indexOf("if (systemStartReadyWait === job) systemStartReadyWait = null", waits)
        assertTrue(restore, cleared in waits until reserve)
        // Three waits for a network, none with a deadline: the restart's with its host, this one, and
        // the wait of a restore that has reserved. This one is in the reservation loop, outside the
        // tunnel mutex hold that looked at the network, before the reserved record is used.
        assertEquals(restore, 3, restore.split("awaitSystemVpnNetwork(").size - 1)
        val first = restore.indexOf("awaitSystemVpnNetwork(")
        val second = restore.indexOf("awaitSystemVpnNetwork(", first + 1)
        val third = restore.indexOf("awaitSystemVpnNetwork(", second + 1)
        val target = restore.indexOf("val target = reserved.profile")
        assertTrue(restore, first < offline && second in reserve until target && third > target)
        val held = block(restore.substring(restore.indexOf("reserved = try { StoragePatience.afterRefusal(storageRefusals > 0) { withTunnelOperation {")), "withTunnelOperation {")
        assertTrue(held, held.contains("if ((!selfStarted || waitingHost) && !restoreHasNetwork(saved.profile)) {") &&
            held.contains("resumeRegistry.reserve(") && !held.contains("awaitSystemVpnNetwork("))
        assertTrue(restore, restore.indexOf("if (reserved == null && awaited != null) {") in reserve until second)
        val wait = restore.substring(second, target)
        assertTrue(wait, wait.contains("hasNetwork = { restoreHasNetwork(awaited) },"))
        for (forbidden in listOf("withTimeout", "timeoutMillis", "resumeRegistry.", "systemStartPublicationEpoch")) {
            assertFalse(forbidden, wait.contains(forbidden))
        }
        // The restart stays armed while either wait runs.
        val sync = block(bridge, "private fun syncProcessRestart() = synchronized(processRestartSyncLock)")
        assertTrue(sync, sync.contains("processRestartWaiting || systemStartReadyWait != null))"))
        // Without a wait, only a tunnel still in place arms it (review of 23/12/2026).
        assertTrue(sync, sync.contains("resumeArmedInStorage, alwaysOnWhileEstablished.takeIf { activeProtocol != null },"))
        // The cleanup ends that arming by its job, reads the record again before its IDLE when nothing
        // was reserved, then follows what is left.
        val cleanup = restore.substring(restore.indexOf("val orphan = synchronized(systemStartLock)"))
        assertTrue(cleanup, block(cleanup, "val orphan = synchronized(systemStartLock)")
            .contains("if (systemStartReadyWait === job) systemStartReadyWait = null"))
        val reread = cleanup.indexOf("if ((relinquished || (selfStarted && waitingHost || readyWaitShown && admitted == null) &&")
        assertTrue(cleanup, reread >= 0 && cleanup.indexOf("systemProtectionSnapshot(refresh = true)", reread) in
            reread until cleanup.indexOf("showIdleWithoutTunnelLocked()"))
        assertTrue(cleanup, cleanup.contains("if (!selfStarted && readyWaitShown && !restored) syncProcessRestart()"))
        // The guard against a crash loop is untouched: only READY is resumable, and both engines start
        // a restore only from RESERVED.
        assertTrue(kotlin("SystemVpnResume.kt").contains("val isResumable: Boolean get() = status == SystemVpnResumeStatus.READY"))
        assertEquals(2, bridge.split("if (!heldByRestore(saved) ||").size - 1)
        // Unless Android said meanwhile that the device stops: then alone, a restore gives its record back.
        assertTrue(block(bridge, "fun onDeviceStopping()").contains("deviceStopping = true"))
        assertEquals(1, bridge.split("deviceStopping = true").size - 1)
        val heldBy = bridge.substringAfter("private fun heldByRestore(record: SystemVpnResumeRecord) =").trimStart()
        assertTrue(heldBy.startsWith("record.status == SystemVpnResumeStatus.RESERVED || deviceStopping && record.isResumable"))
        assertTrue(block(bridge, "private fun giveBackAsDeviceStops()").contains("if (!deviceStopping || reservedBy?.isActive != true ||"))
    }

    // Review of D1 and D2, second pass (27/11): Android's own start of the permanent VPN may reach a
    // host the app is stopping on its own (the waiting restart's host, a record a dead process left):
    // it was refused during the restart's cleanup, ended with that host, or posted for a host already
    // gone and dropped, and Android never sends it again. Host-side suites fake SharedVpnHost, so the
    // wiring of that start's count is pinned in the source.
    @Test fun androidStartDuringAStopOfTheAppIsDeferredThenStartedAgain() {
        val system = block(host, "\"onSystemStart\" -> {")
        assertTrue(system, system.indexOf("systemStarts.incrementAndGet()") in 0 until system.indexOf("callbackHandler.post {"))
        assertTrue(host.contains("fun systemStartCount(): Long = systemStarts.get()"))
        // A stop that found a record lets the main thread run what Android queued, and waits for a
        // host created meanwhile to its onDestroy(), before the bridge reads that count.
        val release = block(host, "fun releaseOrphanedHost(context: Context): Boolean")
        val settle = release.indexOf("if (released && Looper.myLooper() != Looper.getMainLooper()) {")
        assertTrue(release, settle > release.indexOf("if (stopped) released = true") &&
            release.indexOf("onMainThread(HOST_STOP_WAIT_MS) { }", settle) > settle &&
            release.indexOf("while (current() != null && SystemClock.elapsedRealtime() < end) Thread.sleep(10)", settle) > settle)
        val restore = block(bridge, "private fun startSystemRestore(selfStarted: Boolean)")
        val deferred = restore.indexOf("if (!selfStarted && hostReleaseInProgress) {")
        assertTrue(restore, deferred in 0 until restore.indexOf("val running = systemStartJob") &&
            restore.indexOf("deferredSystemStart = true", deferred) > deferred)
        // The unreserved restart gives way up to the end of its cleanup, then leaves the place to a new
        // start while its job still runs its last lines (third review, 27/11).
        val end = restore.substring(restore.indexOf("} finally {"))
        val last = block(end.substring(end.indexOf("if (selfStarted && !restored) withContext(NonCancellable) { releaseOrphanedHost() }")),
            "synchronized(systemStartLock) {")
        assertTrue(last, last.contains("if (systemStartJob === job) {") && last.contains("processRestartUnreserved = false") &&
            last.contains("if (!restored) systemStartJob = null"))
        val first = block(end, "val orphan = synchronized(systemStartLock)")
        assertFalse(first, first.contains("processRestartUnreserved = false"))
        // Nothing reserved after all (a reservation refused or unwritten, a record given back): the
        // restart gives way again, before its cleanup.
        val reserve = restore.indexOf("resumeRegistry.reserve(session, identity)")
        val ways = restore.indexOf("if (selfStarted) giveWayToSystemStart(job)", reserve)
        assertTrue(restore, ways > reserve && restore.indexOf("if (selfStarted) giveWayToSystemStart(job)", ways + 1) > ways)
        // What the storage refuses to take back is given back before the next start reads it, or after this one
        // (24/12/2026): the restart gives way either way.
        val unhosted = block(restore.substring(ways), "catch (error: Exception) {")
        assertTrue(unhosted, unhosted.indexOf("dropReservation(reservation)") in
            0 until unhosted.indexOf("giveWayToSystemStart(job)"))
        assertTrue(restore, restore.indexOf("if (!returnReservation()) throw") in 0 until restore.indexOf("resumeRegistry.snapshot()"))
        assertTrue(last, last.contains("systemStartJob?.isActive != true) giveReservationBackLater()"))
        val ended = block(bridge, "private fun invalidateResumeRecord()")
        assertTrue(ended, ended.indexOf("unreturnedReservation = null") in 0 until ended.indexOf("resumeRegistry.invalidate()"))
        assertTrue(block(bridge, "private fun giveWayToSystemStart(job: Job?)").contains("if (systemStartJob === job) processRestartUnreserved = true"))
        // The decision to stop and the deferral are one step under systemStartLock.
        assertTrue(end, end.contains("if (stop) beginHostRelease() else null") &&
            end.contains("try { SharedVpnHost.stopIfNotPermanent() } finally { endHostRelease(release) }"))
        val begin = block(bridge, "private fun beginHostRelease(): HostRelease")
        assertTrue(begin, begin.contains("hostReleaseInProgress = true") && begin.contains("SharedVpnHost.systemStartCount()"))
        val again = block(bridge, "private fun endHostRelease(release: HostRelease)")
        assertTrue(again, again.contains("SharedVpnHost.systemStartCount() != release.systemStarts") &&
            again.contains("tunnelRequestEpoch.get() == release.epoch") && again.contains("foreignVpnPresent()"))
        assertTrue(again, again.indexOf("SharedVpnHost.start(appContext)") in 0 until again.indexOf("startSystemRestore(selfStarted = false)"))
        // Admitted as startSystemRestore admits it before a host is started for it, and a host started
        // for a start refused all the same is stopped (third review, 27/11).
        assertTrue(again, again.indexOf("(systemStartJob?.isActive != true || processRestartUnreserved)") in
            0 until again.indexOf("SharedVpnHost.start(appContext)"))
        assertTrue(again, again.indexOf("SharedVpnHost.stopIfNotPermanent()") > again.indexOf("startSystemRestore(selfStarted = false)"))
        assertTrue(block(bridge, "private fun cancelSystemStart()").contains("deferredSystemStart = false"))
        // Android's own start that supersedes the wait ends what it showed if it ends first.
        val head = restore.substring(0, restore.indexOf("systemStartJob = operationScope.launch"))
        // Also the wait of a restart a command ended, whose cleanup still runs (third review, 27/11).
        assertTrue(head, head.indexOf("val inherited: VpnState? = if (selfStarted) null else processRestartShown") > head.indexOf("running.cancel()"))
        assertTrue(restore, restore.contains("var restoring: VpnState? = inherited"))
        // Every admitted start runs its cleanup, also one cancelled before it began (third review, 27/11).
        assertTrue(restore, restore.contains("systemStartJob = operationScope.launch(start = CoroutineStart.ATOMIC) {"))
        assertFalse(bridge, bridge.contains("SYSTEM_VPN_NETWORK_WAIT_TIMEOUT_MS"))
        assertTrue(source("kotlin/com/fuzevpn/android/SystemVpnResume.kt")
            .contains("resumable && (alwaysOn != null || restoreWaiting)"))
    }

    // Fourth review of D1 and D2 (27/11): what a system start shows without a tunnel (its wait, the
    // ERROR of a restore that keeps its host) outlives that start's job up to the state that replaces
    // it. Every user stop follows it, not the host's presence nor systemStartInFlight, and so do the
    // published flags without a host; with one, a running host's false is never published without a
    // VPN Android established (publishedSystemFlags, fifth review; vpnEstablished, sixth review: from
    // the tunnel's CONNECTED until its engine is being stopped, its retained interface or its host is
    // gone, never during a handshake). Below Android 10 the ERROR of a restore that no longer runs
    // follows Android's answer, its VPN settings: the app cannot stop that host there (sixth review).
    // The bridge-host suite pins each of these by behaviour: the ERROR's view and the Â« shown Â» term
    // (sixth review); the established VPN from its CONNECTED to its end (a stop that begins, a step
    // failing after CONNECTED, a revoked identity's cleanup, a tunnel that ended on its own, a
    // recovery with or without its interface, replaced or ended, a host loss from its capture),
    // never set again by a republication; Android 8 and 9, their boundary at Android 10 and a stop
    // while the restore runs (seventh review: see its README). Second review of the seventh (28/11):
    // the unconfirmed stop that begins a recovery is pinned by behaviour too (a read while an operation
    // queued behind that stop holds the tunnel, before the recovery's end), and so is the place of each
    // end before its engine is stopped (reads during that stop); Android's false counts only for the
    // VPN established before Android was asked and once it answered (hostAnswers), also in the sample
    // of the permanent VPN; the user stop of an OpenVPN recovery with no VPN established reads the
    // permanent VPN the app knows (userStopPermanentVpn), from the app and the tile. Third review of
    // the seventh (28/11): a recovery without a copy of its interface marks its end before stopping
    // Core, and a failed restart that left no copy before the recovery pauses or ends, both pinned by
    // behaviour too. Their wiring is pinned here, except the place of each end before its engine stop
    // outside disconnectLocked and stopOld, which the bridge-host suite alone pins.
    @Test fun aSystemStartsStateWithoutATunnelDecidesTheFlagsAndTheUserStop() {
        val restore = block(bridge, "private fun startSystemRestore(selfStarted: Boolean)")
        val calls = restore.lines().joinToString(" ") { it.trim() }
        assertEquals(restore, 2, calls.split("\"system_vpn_restoring\", restore = true,").size - 1)
        assertTrue(restore, calls.contains("emitState(VpnStatus.CONNECTING, protocol, \"system_vpn_restoring\", restore = true, amnezia = amnezia)"))
        assertTrue(restore, calls.contains("emitState(VpnStatus.CONNECTING, shown?.protocol, \"system_vpn_restoring\", restore = true, amnezia = shown?.amnezia == true)"))
        assertTrue(restore, calls.contains("emitState(VpnStatus.ERROR, activeProtocol ?: profile?.protocol, code, restore = activeProtocol == null, amnezia = amnezia)"))
        val publish = block(bridge, "private fun publishState(")
        val assigned = publish.indexOf("currentState = state")
        assertTrue(publish, assigned >= 0 && publish.indexOf("restoreView = nextRestoreView(status, restore)", assigned) > assigned)
        assertTrue(publish, publish.indexOf("systemProtectionSnapshot(restoreShown = restoreShown)") in 0 until assigned)
        val next = block(bridge, "private fun nextRestoreView(status: VpnStatus, restore: Boolean): RestoreView")
        assertTrue(next, next.contains("restore -> RestoreView.SHOWN") &&
            next.contains("status == VpnStatus.IDLE -> if (restoreView == RestoreView.NONE) RestoreView.NONE else RestoreView.ENDED") &&
            next.contains("status != VpnStatus.CONNECTED && restoreView == RestoreView.SHOWN && systemStartInFlight -> RestoreView.SHOWN"))
        val snapshot = block(bridge, "private fun systemProtectionSnapshot(")
        assertTrue(snapshot, snapshot.contains("val (host, tunnel) = hostAnswers()") &&
            snapshot.contains("restoreWithoutTunnel = (systemStartInFlight || shown) && !tunnel"))
        assertFalse(snapshot, snapshot.contains("SharedVpnHost.systemFlags()") || snapshot.contains("vpnEstablished()"))
        // Android's false counts only for the same tunnel's VPN, established before Android was asked and
        // once it answered (second review of the seventh, 28/11), in every read and in the sample.
        val answers = block(bridge, "private fun hostAnswers(): Pair<Pair<Boolean?, Boolean?>, Boolean>")
        val asked = answers.indexOf("SharedVpnHost.systemFlags()")
        assertTrue(answers, answers.indexOf("val instance = establishedTunnel.get()") in 0 until asked &&
            answers.indexOf("val before = vpnEstablished()") in 0 until asked &&
            answers.indexOf("return host to (before && vpnEstablished() && establishedTunnel.get() == instance)") > asked)
        val sampler = block(bridge, "private fun startAlwaysOnSampler()")
        assertTrue(sampler, sampler.contains("val (host, established) = hostAnswers()") &&
            sampler.contains("if (established) noteAlwaysOn(host.first)"))
        assertEquals(2, bridge.split("SharedVpnHost.systemFlags()").size - 1)
        // The established VPN: set by the tunnel's CONNECTED before its flags are read, ended when its
        // engine is being stopped, its retained interface is gone or its host is lost (sixth review).
        assertTrue(bridge, bridge.contains("activeProtocol != null && establishedTunnel.get() == tunnelInstanceEpoch.get()"))
        val marked = publish.indexOf("establishedTunnel.set(tunnelInstanceEpoch.get())")
        assertTrue(publish, marked >= 0 && marked < publish.indexOf("systemProtectionSnapshot(restoreShown = restoreShown)"))
        // Only by the tunnel's own CONNECTED, never by a republication of it (seventh review).
        assertTrue(publish, publish.contains(
            "if (replacing == null && status == VpnStatus.CONNECTED && protocol != null && activeProtocol == protocol) {"))
        assertEquals(1, bridge.split("establishedTunnel.set(tunnelInstanceEpoch.get())").size - 1)
        // Its end, and the thirteen places where it ends: a step failing after a published CONNECTED (each
        // of the three connections), a stop, a revoked identity's cleanup, a tunnel that ended on its
        // own, and a recovery's stop of a Core without a copy of its interface, unconfirmed stop, missing
        // interface, failed restart without a copy, connected restart whose record the storage refused and whose
        // stop is unconfirmed, superseded restart and end.
        assertTrue(bridge, bridge.contains("private fun vpnNoLongerEstablished() = establishedTunnel.set(NO_ESTABLISHED_TUNNEL)"))
        assertEquals(14, bridge.split("vpnNoLongerEstablished()").size - 1)
        // The recovery of a WireGuard tunnel is no such place: it neither stops an engine nor starts one, since
        // Android lets packets out of the VPN while an interface replaces another.
        assertEquals(1, bridge.split("wireGuard.connect(").size - 1)
        assertTrue(block(bridge, "private fun tryWireGuardStages(").contains("wireGuard.connect("))
        for (step in listOf("continueFrozenConnectionLocked", "followRecoveryLocked", "tryOtherPathLocked", "moveToStealthLocked",
            "returnToNodeLocked", "restartStealthOutboundLocked", "refreshWireGuardRecoveryLocked")) {
            val body = block(bridge, "private fun $step(")
            assertFalse(body, body.contains("isconnect"))
        }
        assertTrue(block(bridge, "private suspend fun tunnelEndedUnexpectedly(").contains("vpnNoLongerEstablished()"))
        val stop = block(bridge, "private suspend fun disconnectLocked(")
        assertTrue(stop, stop.indexOf("vpnNoLongerEstablished()") in 0 until stop.indexOf("emitState(VpnStatus.DISCONNECTING, protocol, null)"))
        assertTrue(block(bridge, "internal fun captureHostLoss(").contains("establishedTunnel.compareAndSet(epoch, NO_ESTABLISHED_TUNNEL)"))
        val unheld = "if (!OpenVpnService.holdsInterface()) vpnNoLongerEstablished()"
        assertEquals(3, bridge.split(unheld).size - 1)
        // Before and after the stop of the interrupted engine, and on any failure of a restart (third
        // review of the seventh, 28/11).
        val stopOld = block(bridge, "stopOld = { withTunnelOperation {")
        val engineStop = stopOld.indexOf("if (!openVpn.disconnect())")
        assertTrue(stopOld, stopOld.indexOf(unheld) in 0 until engineStop && stopOld.lastIndexOf(unheld) > engineStop)
        val restart = block(bridge, "restartLocal = { StoragePatience.afterRefusal(refused) { withTunnelOperation {")
        val failed = restart.indexOf("} catch (failure: Throwable) {")
        assertTrue(restart, failed >= 0 && restart.indexOf(unheld, failed) in failed until restart.indexOf("throw failure", failed))
        assertTrue(block(bridge, "private suspend fun endOpenVpnRecoveryLocked(").contains("vpnNoLongerEstablished()"))
        val decision = block(bridge, "internal fun userStopEndsSystemRestore(): Boolean")
        assertTrue(decision, decision.contains("synchronized(stateLock)") &&
            decision.contains("currentState.status != VpnStatus.CONNECTED && (systemStartInFlight ||") &&
            decision.contains("restoreView != RestoreView.NONE && activeProtocol == null &&") &&
            decision.contains("(currentState.status != VpnStatus.ERROR || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q))"))
        val call = block(bridge, "override fun onMethodCall(call: MethodCall, result: MethodChannel.Result)")
        val byUser = call.substring(call.indexOf("\"disconnectByUser\" ->"))
        // Settings that cannot open leave that stop to the app (VM campaign of 11/12/2026).
        assertTrue(byUser, byUser.contains("if (!userStopEndsSystemRestore() && userStopOpensSettings() && sendToVpnSettings()) {"))
        // The user stop of an OpenVPN recovery with no VPN established never takes Android's false for an
        // answer: the settings the app may read decide (second review of the seventh, 28/11).
        assertTrue(bridge, bridge.contains("internal fun userStopOpensSettings(): Boolean = userStopRequiresSettings(userStopPermanentVpn())"))
        val permanent = block(bridge, "internal fun userStopPermanentVpn(): Boolean?")
        assertTrue(permanent, permanent.contains("val recovery = openVpnRecoveryShown()") &&
            permanent.contains("val (host, established) = hostAnswers()") &&
            permanent.contains("return if (host.first == false && recovery && !established) recoveryPermanentVpn() else host.first"))
        assertTrue(bridge, bridge.contains("private fun openVpnRecoveryShown(): Boolean = activeProtocol == VpnProtocol.OPENVPN &&") &&
            bridge.contains("it.status == VpnStatus.CONNECTING && it.protocol == VpnProtocol.OPENVPN && it.messageCode == OPENVPN_RECONNECTING"))
        val known = block(bridge, "private fun recoveryPermanentVpn(): Boolean? = when")
        assertTrue(known, known.contains("Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> alwaysOnSetting() != false") &&
            known.indexOf("lockdownSetting() == true -> true") in 0 until known.indexOf("else -> alwaysOnWhileEstablished"))
        assertFalse(host, host.contains("fun userStopOpensSettings()"))
        val tile = block(bridge, "internal fun toggleFromQuickTile(")
        assertTrue(tile, tile.contains("if (stopRestore && userStopEndsSystemRestore()) QuickTileAction.DISCONNECT") &&
            tile.contains("else quickTileAction(activeProtocol, userStopPermanentVpn())"))
        // A stop that finds nothing left to stop connects nothing (fifth review, 27/11), nor does a stop of a tunnel
        // that ended for good while the tile read the permanent VPN (review of E1-E3, 28/11).
        val guard = tile.indexOf("if ((stopRestore || stopping) && action == QuickTileAction.CONNECT) {")
        assertTrue(tile, guard >= 0 && tile.indexOf("onComplete(null)", guard) in guard until tile.indexOf("operationScope.launch"))
        val click = block(kotlin("VpnQuickTileService.kt"), "private fun runClick()")
        val ends = click.indexOf("val stopsRestore = stopping && runtime.userStopEndsSystemRestore()")
        assertTrue(click, ends >= 0 && click.indexOf("if (stopping && !stopsRestore && runtime.userStopOpensSettings()) {") > ends)
        assertTrue(click, click.contains("runtime.toggleFromQuickTile(stopRestore = stopsRestore, stopping = stopping)"))
    }

    // VM campaign of 28/11 (D1 and D2 fixes), E1 and E2. The bridge-host suite fakes the notification service,
    // the notifier and SharedVpnHost: their wiring is pinned in the source. The notification's words are
    // VpnNotificationText's (which that suite compiles and renders); a wait for a network reaches them through
    // the notifier's start, as the restore's own wait and its end do; and a host gone with no tunnel or restore
    // reaches the bridge, which publishes again an ERROR that said it was kept (host_without_tunnel).
    @Test fun theWaitForANetworkAndAHostKeptWithoutATunnelReachWhatAndroidShows() {
        val words = block(kotlin("VpnForegroundService.kt"), "internal fun notificationFor(")
        assertTrue(words, words.contains("val words = VpnNotificationText.of(") &&
            words.contains("protocol, status, reconnecting, actionRequired, waitingForNetwork, stealth, stealthStalled, openApp, amnezia,") &&
            words.contains("stealthLabel = localized.getString(R.string.vpn_protocol_stealth)"))
        assertTrue(words, words.contains(".setContentTitle(words.title(localized))") &&
            words.contains(".setContentText(words.text(localized))"))
        assertFalse(words, words.contains("R.string.vpn_notification_"))
        // VM campaign of 13/12, A1: every engine shows this notification, and Android 12+ would otherwise hold
        // it back for about ten seconds after the service starts.
        assertTrue(words, words.contains("if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {") &&
            words.contains("setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)"))
        val notifier = kotlin("WireGuardForegroundNotifier.kt")
        val start = block(notifier, "fun startProtocol(")
        assertTrue(start, start.contains("content.set(Content(newStatus, selected, isReconnecting, requiresAction, isWaitingForNetwork,") &&
            start.contains("openApp = openApp, amnezia = amnezia))"))
        assertTrue(notifier, notifier.contains("shown.actionRequired, shown.waitingForNetwork, shown.stealth, shown.stealthStalled, shown.openApp, shown.amnezia)"))
        // Â« Stealth Â» reaches the patched AAR's notification and the companion service alike. A stalled
        // stealth recovery is said by each update and reaches the patched AAR's notification only: the
        // companion service never carries a stealth tunnel (WireGuardRuntimePolicy).
        val update = block(notifier, "fun update(")
        assertTrue(update, update.contains("stealthStalled = isStealthStalled,") &&
            update.contains("stealth = isStealth ?: it.stealth)") &&
            update.contains("isReconnecting, isWaitingForNetwork, shown.stealth, shown.amnezia)"))
        val restore = block(bridge, "private fun startSystemRestore(selfStarted: Boolean)")
        assertTrue(restore, restore.contains("requiresAction = unprotected, isWaitingForNetwork = waiting, amnezia = shown?.amnezia == true)"))
        assertTrue(restore, restore.contains("onWaiting = { if (!waiting) { waiting = true; showRestoreStep(waiting = true) } },"))
        assertTrue(restore, restore.contains("if (waiting) showRestoreStep(waiting = false)"))
        val destroyed = block(host, "\"onHostDestroyed\" -> {")
        val lost = destroyed.indexOf("if (event.second) runtime.onVpnHostLost(\"vpn_host_destroyed\", event.first, release)")
        val gone = destroyed.indexOf("runtime.onVpnHostGoneWithoutTunnel()")
        assertTrue(destroyed, lost >= 0 && gone > lost && destroyed.indexOf("release()", lost + 1) in lost until gone)
        assertTrue(host, host.contains("fun running(): Boolean = current() != null"))
    }

    // A tunnel of the Stealth preference that recovers without any usable entry was taken down by the
    // bridge itself, which let its traffic leave outside the VPN without the user. The restart of its
    // outbound now takes nothing down: it raises a flag under the tunnel mutex, which the recovery
    // refresh publishes as a recovery of the tunnel that stays (the observer follows it:
    // VpnState.isWireGuardRecovery), which a proof or a tunnel off the engine clears, and which a new
    // connection never inherits. The engine's own down report is the only unexpected end left. The
    // bridge-host suite pins the behaviour.
    @Test fun aStealthRecoveryWithoutUsableEntriesNeverTakesItsTunnelDown() {
        val restart = block(bridge, "private fun restartStealthOutboundLocked(next: Boolean): Boolean")
        assertFalse(restart, restart.contains("tunnelEndedUnexpectedly(") || restart.contains("dispatchAsync") ||
            restart.contains("blockResume(") || restart.contains("wireGuard.disconnect("))
        val usable = restart.indexOf("if (usable.candidates.isNotEmpty()) {")
        assertTrue(restart, usable >= 0 && restart.indexOf("stealthStalled = false", usable) in
            usable until restart.indexOf("wireGuard.restartStealthOutbound("))
        val window = restart.indexOf("if (!next || wireGuardRecovery.state != WireGuardRecoveryPolicy.State.RECOVERING) return false")
        assertTrue(restart, window >= 0 && restart.indexOf("stealthStalled = true") > window)
        assertEquals(1, bridge.split("stealthStalled = true").size - 1)
        val refresh = block(bridge, "private fun refreshWireGuardRecoveryLocked(")
        val outbound = refresh.indexOf("refreshStealthOutboundLocked(after)")
        val cleared = refresh.indexOf(
            "if (!wireGuardStealth || wireGuardRecovery.state == WireGuardRecoveryPolicy.State.CONNECTED) stealthStalled = false")
        val stalled = refresh.indexOf(
            "val stalled = stealthStalled && wireGuardRecovery.state == WireGuardRecoveryPolicy.State.RECOVERING")
        assertTrue(refresh, outbound >= 0 && cleared > outbound && stalled > cleared)
        assertTrue(refresh, refresh.contains("val code = if (stalled) STEALTH_RECOVERY_STALLED else wireGuardRecovery.state.messageCode") &&
            refresh.contains("isStealth = wireGuardStealth, isStealthStalled = stalled)"))
        val connect = bridge.indexOf("stealthCandidateCount = stealthPlan?.candidates?.size ?: 0")
        assertTrue(connect >= 0 && bridge.indexOf("stealthStalled = false", connect) in
            connect until bridge.indexOf("stealthRequest = request.takeIf { candidate != null }", connect))
        assertEquals(1, bridge.split("tunnelEndedUnexpectedly(VpnProtocol.").size - 1)
        assertTrue(bridge, bridge.contains("tunnelEndedUnexpectedly(VpnProtocol.WIREGUARD, ticket = ticket)"))
        assertTrue(kotlin("VpnState.kt").contains(
            "messageCode in setOf(\"wireguard_waiting_network\", \"wireguard_recovering\", \"stealth_recovery_stalled\")"))
        // What the notification says of it: the tunnel's Â« trafic bloquÃ© Â», never Â« non protÃ©gÃ© Â».
        assertTrue(kotlin("VpnNotificationText.kt").contains(
            "stealthStalled && status == VpnStatus.CONNECTING && reconnecting -> VpnNotificationText("))
    }

    // Campaign 26/11 (N4, D2): the dead process's host record stayed foreground without a process,
    // with its Â« trafic bloquÃ© Â» notification. A process releases such a record at its start (after
    // the main thread's queued work, without a tunnel or restore). Review of D2 (27/11):
    // ActivityManager never lists that record to the app, so the first rule, which looked for it in
    // getRunningServices, released nothing on a device. Each host class that no process of the app
    // runs is stopped by its component, never one listed with a process nor while a host runs here.
    @Test fun aHostLeftByADeadProcessIsReleasedWithoutTouchingALiveOne() {
        val release = block(host, "fun releaseOrphanedHost(context: Context): Boolean")
        assertTrue(release, release.contains("getRunningServices(") &&
            release.contains("vpnHostsToRelease(listed, current() != null, HOST_SERVICES)"))
        assertTrue(release, release.contains("ListedService(it.className, info.pid)"))
        assertFalse(release, release.contains("info.foreground") || release.contains("info.restarting"))
        // Released only when ActivityManager had a record: the device proof is logged then only.
        val stop = release.indexOf("context.stopService(Intent().setClassName(context, name))")
        assertTrue(release, stop >= 0 && release.indexOf("if (stopped) released = true") > stop)
        assertTrue(release, release.contains("if (released) Log.i(\"FuzeVpnBridge\", \"VPN host left by a dead process released\")"))
        assertFalse(release, release.contains("stopSelf") || release.contains("stopHost"))
        val atStart = block(bridge, "private fun releaseOrphanedHostAtStart()")
        assertTrue(atStart, atStart.indexOf("withContext(Dispatchers.Main)") in 0 until atStart.indexOf("releaseOrphanedHost()"))
        val guarded = block(bridge, "private suspend fun releaseOrphanedHost() = withTunnelOperation")
        assertTrue(guarded, guarded.contains("if (activeProtocol == null && !systemStartInFlight && !hostReleaseInProgress) beginHostRelease() else null"))
        assertTrue(guarded, guarded.contains("finally { endHostRelease(release) }"))
        val obtain = block(bridge, "fun obtain(context: Context): AndroidVpnBridge")
        assertTrue(obtain, obtain.contains("it.releaseOrphanedHostAtStart()"))
    }

    /** The braces-balanced body that follows [start]; these bodies hold no brace in a string. */
    private fun block(source: String, start: String): String {
        val at = source.indexOf(start)
        assertTrue("missing: $start", at >= 0)
        val open = source.indexOf('{', at)
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '{' -> depth += 1
                '}' -> if (--depth == 0) return source.substring(at, index + 1)
            }
        }
        throw AssertionError("unbalanced: $start")
    }
}
