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
    private val protection = kotlin("AndroidVpnProtection.kt")
    private val sentinel = kotlin("SystemVpnResumeSentinel.kt")
    private val host = kotlin("SharedVpnHost.kt")
    private val restoreHost = kotlin("SystemRestoreHost.kt")
    private val attempts = kotlin("SystemRestoreAttempt.kt")
    private val startRestore by lazy { block(bridge, "private fun startSystemRestore(selfStarted: Boolean)") }
    private val restoreJob by lazy { block(bridge, "private inner class RestoreJob(") }
    private val reserve by lazy { block(restoreJob, "private fun reserveLocked()") }
    private val finish by lazy { block(restoreJob, "private suspend fun finish(") }
    private val finishWait by lazy { block(restoreJob, "private fun finishWaitLocked(") }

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
            "internal fun restartAwaitsHost(): Boolean = systemStart?.job?.isActive == true && !SharedVpnHost.running()"))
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
        val eligible = block(restoreJob, "private fun checkProcessRestartEligible(")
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
        val storage = kotlin("SessionStorage.kt")
        assertTrue(bridge.contains("private val resume: ResumeDisplay = ResumeDisplay(::syncProcessRestart)"))
        assertTrue(bridge.contains("SessionStorage(store, sessionLifecycle, resume)"))
        val display = kotlin("ResumeDisplay.kt")
        assertInOrder(block(display, "fun noteDurable("), "armed = systemVpnResumeKeepsProcessRestart(raw)", "it.copy(armed = armed,", "syncProcessRestart()")
        assertTrue(block(display, "fun waitingOnReady()").contains("armed = true"))
        assertTrue(bridge.contains("private val resumeRegistry = sessionStorage.resumeRegistry"))
        assertTrue(storage.contains("writeRaw = { store.writeSlot(SecureStorageKeyPolicy.systemVpnResume(), it); resume.noteDurable(it) }"))
        // A rotation and a guest replacement arm only after committing the record with the access.
        val rotation = block(storage, "fun commitSessionRotation(")
        val update = rotation.indexOf("store.updateSlotsAtomically(")
        assertTrue(rotation, update >= 0 && rotation.indexOf("if (encodedResume != null) resume.noteDurable(encodedResume)") > update)
        val renewal = block(storage, "fun replaceStoredGuestSession(")
        val commit = block(renewal, "fun commit(encodedResume: String)")
        assertTrue(commit, commit.indexOf("resume.noteDurable(encodedResume)") > commit.indexOf("store.updateSlotsAtomically("))
        assertTrue(renewal, renewal.split("updateSlotsAtomically(").size == 2 && commit.contains("updateSlotsAtomically("))
        assertTrue(renewal, Regex("""resumeRegistry\.(moveSession|renewSession)\(.*::commit\)""").findAll(renewal).count() == 2)
    }

    @Test fun aHostLossDisarmsBeforeAnythingIsPosted() {
        val revoked = block(host, "\"onHostRevoked\" -> {")
        val destroyed = block(host, "\"onHostDestroyed\" -> {")
        for (body in listOf(revoked, destroyed)) {
            assertInOrder(body, "holdProcessRestart()", "captureHostLoss(", "callbackHandler.post")
        }
        // A callback must never couple one job to another job's service.
        assertTrue(bridge.contains("@Volatile private var systemStart: SystemStart? = null"))
        assertTrue(bridge.contains("private class SystemStart(val job: Job, val host: SystemRestoreHost)"))
        assertTrue(bridge.contains("private val systemStartInFlight get() = systemStart?.host?.inFlight == true"))
        val capture = block(bridge, "internal fun captureHostLoss(")
        assertTrue(capture, capture.contains("systemStart?.takeIf { it.host.acceptsLoss(revoked) }?.job"))
        assertTrue(restoreHost.contains("val inFlight get() = phase != Phase.FINISHED"))
        assertInOrder(block(restoreHost, "fun acceptsLoss(revoked: Boolean)"), "when (phase)",
            "Phase.ABSENT -> revoked", "Phase.FINISHED -> false", "else -> true")
        // No tunnel or restore lost: release first, even when the bridge handles the null event.
        assertInOrder(revoked, "callbackHandler.post", "runtime.onVpnHostLost(\"tun_permission_revoked\", event, release)")
        val handler = block(bridge.substringAfter("internal fun onVpnHostLost("), ") {")
        assertInOrder(handler, "if (loss == null) { release(); return }", "cancelSystemStart()")
        assertInOrder(destroyed, "if (event != null) runtime.onVpnHostLost(", "else {", "release()", "onVpnHostGoneWithoutTunnel()")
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
        assertRestoreLifecycle()
        // The checks under the start lock straddle the storage write. No IPC or storage under that lock.
        assertInOrder(block(restoreJob, "private fun checkOwner()"),
            "if (systemStart?.job !== job) throw CancellationException", "checkAuthority()")
        assertInOrder(block(restoreJob, "private fun checkAuthority("), "checkRequest(epoch)", "sessionLifecycle.check(ticket)",
            "explicitAdmissionEpoch.get() != access.authority", "throw CancellationException")
        val handOver = block(reserve, "synchronized(systemStartLock)")
        assertInOrder(handOver, "checkOwner()", "host.replaceable = false",
            "if (systemStartReadyWait === job) systemStartReadyWait = null")
        val write = "resumeRegistry.reserve(session, identity)"
        val afterWrite = reserve.substringAfter(write)
        val admission = block(afterWrite.substringAfter("startForegroundHost(waiting = false,"), "synchronized(systemStartLock)")
        assertInOrder(admission, "checkOwner()", "if (selfStarted) processRestartShown = null", "host.admit()",
            "admitted = systemStartPublicationEpoch.incrementAndGet()")
        assertEquals("access.checkPermanentVpnStillOurs()", reserve.substringBefore("ensureVpnAuthorized(").trimEnd().lines().last().trim())
        assertInOrder(reserve, "ensureVpnAuthorized()",
            handOver, write, "if (selfStarted) {", "synchronized(systemStartLock) { checkOwner() }",
            "startForegroundHost(waiting = false, reserved = true)", admission, "return ResumeClaim.Reserved(reserved)")
        assertFalse(handOver.contains(write))
        assertFalse(admission.contains("startForegroundHost("))
        val foreground = block(restoreJob, "private fun startForegroundHost(")
        assertInOrder(foreground, "host.notify(lookedAt, waiting, unprotected = !reserved && trafficUnprotected())",
            "synchronized(systemStartLock) { checkOwner() }", "host.start()")
        assertInOrder(block(restoreHost, "fun start()"), "val before = phase", "phase = Phase.STARTING",
            "SharedVpnHost.start(context)", "catch (error: Exception)", "phase = before", "throw error",
            "phase = Phase.WAITING")
        assertTrue(restoreHost.contains("fun admit() { phase = Phase.RESTORING }"))
        // A VPN of another profile is listed by allNetworks but never revoked by prepare().
        val owner = block(protection, "private fun activeVpn()")
        assertTrue(owner, owner.contains("connectivity.activeNetwork"))
        assertTrue(bridge.contains("private fun syncProcessRestart() = synchronized(processRestartSyncLock)"))
        // NetworkCapabilities.getOwnerUid exists only from Android 11; the restart runs from 10.
        assertEquals(1, Regex("ownerUid").findAll(bridge + protection + restoreHost + attempts).count())
        assertTrue(owner, owner.indexOf("Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> ActiveVpn.UNKNOWN") in
            0 until owner.indexOf("ownerUid"))
    }

    private fun assertInOrder(body: String, vararg steps: String) {
        var offset = 0
        for (step in steps) {
            val at = body.indexOf(step, offset)
            assertTrue("Missing or out of order: $step\n$body", at >= 0)
            offset = at + step.length
        }
    }

    /** Follow each job to its own attempt, including cleanup of an inherited wait. */
    private fun assertRestoreLifecycle() {
        val launch = block(startRestore, "val started = operationScope.launch(start = CoroutineStart.ATOMIC)")
        assertInOrder(startRestore, "synchronized(systemStartLock)", "val host = SystemRestoreHost(appContext, androidVpn, selfStarted)",
            launch, "systemStart = SystemStart(started, host)")
        assertTrue(launch, launch.contains("RestoreJob(host, epoch, ticket, authority, inherited, coroutineContext.job).run()"))
        val run = block(restoreJob, "suspend fun run()")
        assertInOrder(run, "host.awaitPlatform { checkRequest(epoch) }",
            "val reserved = attempt.reserve(::claim, ::waitForStorage) { host.rearm(operationScope, ::syncProcessRestart) }",
            "restoreReserved(reserved)", "} finally {", "finish(restored, relinquished, outcome)")
        assertInOrder(block(restoreHost, "suspend fun awaitPlatform("), "isUserUnlocked", "check()", "delay(250)",
            "DEAD_TUNNEL_WAIT_MS", "selfStarted && SharedVpnHost.running()", "protection.previousVpnPresent()", "check()", "delay(100)")
        val cleanup = block(finish, "if (!restored) withContext(NonCancellable)")
        assertInOrder(cleanup, "if (restoring != null || relinquished || borrowed || selfStarted && host.waited)",
            "withTunnelOperation { finishWaitLocked(relinquished, borrowed) }", "if (selfStarted) releaseOrphanedHost()")
    }

    // Campaign 26/11 (N4, D1): offline, the restart waited 30 s for a network, then gave up for good.
    // It now waits with no deadline, its host in the foreground (Android neither idles nor freezes
    // the process), the record READY and the restart armed; it reserves only once a network is there
    // and everything has been checked again.
    @Test fun aRestartWithoutNetworkWaitsInTheForegroundBeforeReservingAnything() {
        val hold = block(restoreJob, "private suspend fun holdWaitingHost(forNetwork: Boolean): Boolean")
        val foreground = block(restoreJob, "private fun startForegroundHost(")
        val shown = block(restoreJob, "private fun showRestoreStep(")
        assertInOrder(hold, "startForegroundHost(waiting = forNetwork)", "host.waiting()",
            "lateHost = !host.awaitForeground()", "showRestoreStep(forNetwork, startingHost = true)")
        assertTrue(restoreHost.contains("suspend fun awaitForeground() = SharedVpnHost.awaitRunning(HOST_RUNNING_WAIT_MS)"))
        assertFalse((hold + foreground + shown + restoreHost).contains("resumeRegistry."))
        val first = block(restoreJob, "private suspend fun preflightRestart(")
        val preflight = block(restoreJob, "private fun checkProcessRestartEligible(")
        // The profile decides which network is usable. Look again after the wait under the tunnel mutex.
        assertTrue(restoreHost.contains("private var phase = if (selfStarted) Phase.ABSENT else Phase.RESTORING"))
        assertTrue(restoreHost.contains("val needsHost get() = phase == Phase.ABSENT"))
        assertInOrder(first, "if (!host.needsHost) return null", "withTunnelOperation {", "checkStillOurs()",
            "val candidate = checkProcessRestartEligible()", "lookedAt = candidate",
            "if (restoreHasNetwork(candidate)) null", "else ResumeClaim.AwaitNetwork(candidate, holdWaitingHost(forNetwork = true))")
        assertEquals(1, restoreJob.split("val candidate = checkProcessRestartEligible()").size - 1)
        assertFalse(first, first.contains("awaitNetwork("))
        assertInOrder(preflight, "access.readInitialOwner()", "resumeRegistry.snapshot()?.takeIf { it.isResumable }?.profile",
            "localSession(profile)", "localIdentity(profile)", "vpnDisclosureAccepted()", "access.checkPermanentVpnStillOurs()", "return profile")
        assertEquals(1, preflight.split(".profile").size - 1)
        assertInOrder(reserve, "checkStillOurs()", "if (host.needsHost && !(lookedAt?.let(::restoreHasNetwork) ?: openVpn.hasUsableNetwork())) {",
            "return ResumeClaim.Recheck", "resumeRegistry.snapshot()", "if (selfStarted && !vpnDisclosureAccepted()) throw VpnNativeException(\"vpn_disclosure_required\")",
            "access.checkPermanentVpnStillOurs()", "ensureVpnAuthorized()",
            "if (systemStartReadyWait === job) systemStartReadyWait = null", "resumeRegistry.reserve(")
        // While waiting: no write of the record, no engine, no deadline.
        val waiting = first + preflight + reserve.substringBefore("resumeRegistry.reserve(") + attempts
        for (forbidden in listOf("resumeRegistry.arm(", "resumeRegistry.block(", "resumeRegistry.complete(",
            "resumeRegistry.invalidate(", "connectWireGuard(", "reconnectOpenVpn(", "timeoutMillis", "withTimeout")) {
            assertFalse(forbidden, waiting.contains(forbidden))
        }
        // A late foreground host can only rearm the sentinel during the wait, outside the restore's job.
        assertInOrder(block(attempts, "private inline fun whileWaiting("), "val watcher = if (late) rearm() else null",
            "try { wait() } finally { watcher?.cancel() }")
        assertInOrder(block(restoreHost, "fun rearm("), "scope.launch", "while (isActive && !awaitForeground())", "if (isActive) sync()")
        // A host borrowed only for the wait is released unless it must show a failure.
        assertInOrder(block(restoreHost, "fun keepForFailure("), "if (phase == Phase.WAITING && storageRefused(error)) phase = Phase.RESTORING",
            "return phase == Phase.RESTORING")
        assertInOrder(block(restoreHost, "fun finish()"), "val borrowed = phase == Phase.WAITING", "phase = Phase.FINISHED", "return borrowed")
        assertInOrder(finish, "val borrowed = synchronized(systemStartLock)", "host.finish()", "finishWaitLocked(relinquished, borrowed)")
        assertTrue(restoreJob.contains("fun replacedLocked() = systemStart?.job !== job && systemStart?.job?.isActive == true"))
        // Android's false for an idle service must not survive its stop. Recheck and publish together.
        val stopped = "}) { SharedVpnHost.stopIfNotPermanent() }"
        assertInOrder(finishWait, "val endsShown = restoring != null && activeProtocol == null && (shown === restoring ||",
            "val released = (borrowed || relinquished) && releaseIdleHost(", "currentState.status == VpnStatus.IDLE)", stopped,
            "systemProtectionSnapshot(refresh = true)")
        val publish = block(finishWait.substringAfter("systemProtectionSnapshot(refresh = true)"), "synchronized(systemStartLock)")
        assertInOrder(publish, "if (replacedLocked() || activeProtocol != null)",
            "if (endsShown && currentState === shown) showIdleWithoutTunnelLocked()", "else if (released) republishIdleAfterHostStop()")
        assertFalse((finish + finishWait).contains("disconnectLocked("))
        assertTrue(bridge.contains("private fun showIdleWithoutTunnelLocked() {"))
        assertInOrder(block(bridge, "private suspend fun disconnect(ticket: Long"), "SharedVpnHost.stopIfNotPermanent()",
            "synchronized(systemStartLock) { republishIdleAfterHostStop() }")
    }

    // Audit 9/12, A3: Android's own start of the permanent VPN reserved its record at once, then
    // waited for a network: a shutdown or a death during that wait left RESERVED, which the next start
    // refuses for good. It now waits before the reservation, the record READY and the restart armed,
    // and reserves once the network is back and everything has been checked again. The bridge-host
    // suite pins that behaviour; the place of each step in the source is pinned here.
    @Test fun androidsStartWithoutANetworkWaitsBeforeReservingAnything() {
        val offline = block(reserve, "if (!host.needsHost && !restoreHasNetwork(candidate))")
        // Fail immediately on a blocked record, changed identity or refused consent. READY may then wait.
        assertInOrder(reserve, "val saved = resumeRegistry.snapshot() ?: throw VpnNativeException(\"system_vpn_resume_unavailable\")",
            "if (!saved.isResumable) throw VpnNativeException(saved.errorCode ?: \"system_vpn_resume_blocked\")",
            "val candidate = saved.profile", "val session = localSession(candidate)", "val identity = localIdentity(candidate)",
            "ensureVpnAuthorized()", offline,
            "if (systemStartReadyWait === job) systemStartReadyWait = null", "resumeRegistry.reserve(")
        assertFalse(reserve, reserve.contains("awaitNetwork("))
        for (forbidden in listOf("resumeRegistry.", "systemStartPublicationEpoch.incrementAndGet()", "connectWireGuard(",
            "reconnectOpenVpn(", "SharedVpnHost.start(", "host.start(", "startForegroundHost(", "host.replaceable")) {
            assertFalse(forbidden, offline.contains(forbidden))
        }
        assertInOrder(offline, "if (shownStep != ResumeState.WAITING_NETWORK) {",
            "showRestoreStep(waiting = true)", "return ResumeClaim.AwaitNetwork(candidate)")

        // The waiting state and its owner are published together, then the sentinel is armed.
        val arming = block(restoreJob, "private fun showRestoreStep(waiting: Boolean, startingHost: Boolean = false,")
        val locked = block(arming, "synchronized(systemStartLock)")
        assertInOrder(locked, "checkOwner()", "emitState(", "\"system_vpn_restoring\", restore = true,",
            "if (ready) {", "systemStartReadyWait = job", "host.waiting()", "resume.waitingOnReady()")
        assertInOrder(arming, "val ready = admitted == null", locked, "if (ready) syncProcessRestart()")
        assertEquals(1, restoreJob.split("fun showRestoreStep(").size - 1)
        assertInOrder(restoreHost, "var waited = false", "fun waiting() { waited = true }")
        // One wait site before reservation for either host and one after it. Neither has a deadline.
        assertTrue(restoreJob.contains("SystemRestoreAttempt(physicalNetworkSignal, ::stillCurrent, ::restoreHasNetwork)"))
        assertTrue(attempts.contains("awaitSystemVpnNetwork(current, { hasNetwork(profile) }, signal, onWaiting)"))
        val waits = restoreJob + attempts
        assertEquals(1, waits.split("awaitSystemVpnNetwork(").size - 1)
        assertEquals("one declaration and two calls", 3, waits.split("awaitNetwork(").size - 1)
        assertTrue(restoreJob.contains("private suspend fun claim(): ResumeClaim = preflightRestart() ?: withTunnelOperation { reserveLocked() }"))
        assertTrue(attempts.contains("StoragePatience.afterRefusal(refusals > 0, operation)"))
        val loop = block(block(attempts, "suspend fun reserve("), "while (true)")
        assertInOrder(loop, "access(claim)", "catch (error: Exception)", "val refusal = refusal(error) ?: throw error",
            "val pause = refusal.pause()", "whileWaiting(holdStorage(refusal.code), rearm) { signal.pause(pause) }",
            "continue", "when (result)", "ResumeClaim.Recheck -> continue",
            "is ResumeClaim.AwaitNetwork -> whileWaiting(result.lateHost, rearm) { awaitNetwork(result.profile) }",
            "is ResumeClaim.Reserved -> return result.record")
        assertFalse(loop.contains("withTunnelOperation"))
        assertFalse(block(loop, "try {").contains("awaitNetwork("))
        assertInOrder(block(restoreJob, "private suspend fun restoreReserved("), "val target = reserved.profile",
            "val waited = attempt.awaitNetwork(target)")
        for (forbidden in listOf("withTimeout", "timeoutMillis", "resumeRegistry.", "systemStartPublicationEpoch")) {
            assertFalse(forbidden, attempts.contains(forbidden))
        }
        // The restart stays armed while either wait runs.
        val sync = block(bridge, "private fun syncProcessRestart() = synchronized(processRestartSyncLock)")
        assertTrue(sync, sync.contains("systemStartReadyWait != null))"))
        // Without a wait, only a tunnel still in place arms it (review of 23/12/2026).
        assertTrue(sync, sync.contains("resume.current.armed, androidVpn.alwaysOnWhileEstablished.takeIf { activeProtocol != null },"))
        // The cleanup ends that arming by its job, reads the record again before its IDLE when nothing
        // was reserved, then follows what is left.
        assertTrue(block(finish, "synchronized(systemStartLock)").contains("if (systemStartReadyWait === job) systemStartReadyWait = null"))
        assertInOrder(finishWait, "val refreshWait = host.waited && (selfStarted || admitted == null)",
            "if ((relinquished || refreshWait &&",
            "resumeState == ResumeState.WAITING_NETWORK || resumeState == ResumeState.RESTORING",
            "synchronized(systemStartLock) { !replacedLocked() }", "systemProtectionSnapshot(refresh = true)",
            "showIdleWithoutTunnelLocked()")
        assertTrue(finish.contains("if (!restored && (selfStarted || host.waited)) syncProcessRestart()"))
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
        assertInOrder(startRestore, "if (!selfStarted) hostRelease?.let {", "it.deferred = true", "return@synchronized true",
            "val running = systemStart", "if (running?.job?.isActive == true)", "if (selfStarted || !running.host.replaceable)",
            "running.job.cancel()", "val inherited: VpnState? = if (selfStarted) null else processRestartShown", "operationScope.launch(")
        assertTrue(restoreHost.contains("var replaceable = selfStarted"))
        assertTrue(restoreJob.contains("var restoring: VpnState? = inherited"))
        // An unreserved start gives way through cleanup, including during an orphan release.
        val last = block(finish.substringAfter("if (selfStarted) releaseOrphanedHost()"), "synchronized(systemStartLock) {")
        assertInOrder(last, "if (!restored && systemStart?.job === job) systemStart = null",
            "if (selfStarted && processRestartShown === restoring) processRestartShown = null",
            "systemStart?.job?.isActive != true) giveReservationBackLater()")
        assertFalse(finish.contains("replaceable = false"))
        assertFalse(block(restoreHost, "fun finish()").contains("replaceable = false"))
        // A refused write may have updated memory. A refused service already has a reservation.
        // Both must give it back before allowing another Android start.
        assertInOrder(reserve, "if (!returnReservation()) throw", "resumeRegistry.snapshot()", "resumeRegistry.reserve(session, identity)",
            "?: throw VpnNativeException(\"system_vpn_resume_identity_changed\")", "startForegroundHost(waiting = false, reserved = true)",
            "return ResumeClaim.Reserved(reserved)", "catch (error: Exception)",
            "if (reserved != null || storageRefused(error)) dropReservation(reserved ?: saved)",
            "if (selfStarted) synchronized(systemStartLock) { host.replaceable = true }", "throw error")
        val refused = block(block(restoreJob, "private fun startForegroundHost("), "catch (error: Exception)")
        assertInOrder(refused, "WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE)", "throw ProcessRestartSkip(")
        assertInOrder(block(bridge, "private fun invalidateResumeRecord()"), "unreturnedReservation = null", "resumeRegistry.invalidate()")
        assertInOrder(finishWait, "releaseIdleHost(eligible = {", "val stop = !replacedLocked()", "if (stop && relinquished",
            "}) { SharedVpnHost.stopIfNotPermanent() }")
        checkIdleRelease()
        val again = block(bridge, "private fun endHostRelease(release: HostRelease)")
        assertInOrder(again, "synchronized(systemStartLock)", "hostRelease = null", "release.deferred ||",
            "SharedVpnHost.systemStartCount() != release.systemStarts", "tunnelRequestEpoch.get() == release.epoch",
            "systemStart?.job?.isActive != true || systemStart?.host?.replaceable == true", "foreignVpnPresent()",
            "SharedVpnHost.start(appContext)", "startSystemRestore(selfStarted = false)", "SharedVpnHost.stopIfNotPermanent()")
        assertTrue(block(bridge, "private fun cancelSystemStart()").contains("hostRelease?.deferred = false"))
        assertFalse((bridge + restoreHost + attempts).contains("SYSTEM_VPN_NETWORK_WAIT_TIMEOUT_MS"))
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
        val restore = restoreJob
        val calls = restore.lines().joinToString(" ") { it.trim() }
        // A single publication is shared by the first foreground wait and subsequent retries.
        assertEquals(restore, 1, calls.split("\"system_vpn_restoring\", restore = true,").size - 1)
        assertTrue(block(restore, "private suspend fun holdWaitingHost(").contains("showRestoreStep(forNetwork, startingHost = true)"))
        assertTrue(block(restore, "private suspend fun restoreReserved(").contains("if (!refusalShown) showRestoreStep(waiting)"))
        assertTrue(restore, calls.contains("emitState(VpnStatus.CONNECTING, shown?.protocol, \"system_vpn_restoring\", restore = true, amnezia = shown?.amnezia == true)"))
        assertTrue(restore, calls.contains("emitState(VpnStatus.ERROR, activeProtocol ?: profile?.protocol, code, restore = activeProtocol == null, amnezia = amnezia)"))
        val publish = block(bridge, "private fun publishState(")
        val assigned = publish.indexOf("currentState = state")
        val view = publish.indexOf("val view = previous.nextRestoreView(status, restore, systemStartInFlight)")
        assertTrue(publish, view >= 0 && publish.indexOf("restoreView = view,", view) in view until assigned)
        assertTrue(publish, publish.indexOf("if (replacing != null && currentState !== replacing) return null") in view until assigned)
        assertTrue(bridge, bridge.contains("@Volatile\n    private var currentState = VpnState()") ||
            bridge.contains("@Volatile\r\n    private var currentState = VpnState()"))
        assertTrue(restore, restore.contains("restoring = emitState(VpnStatus.CONNECTING"))
        assertTrue(block(attempts, "class Refusal(").contains("val code = storageRefusalCode(error)"))
        assertInOrder(block(restore, "private suspend fun restoreReserved("), "val refusal = attempt.refusal(error)",
            "refusal.pause { returnAfterRefusal(reserved, refusal.code) }")
        assertInOrder(block(restore, "private suspend fun returnAfterRefusal("), "if (!released && !refusalShown)",
            "restoring = showRestoreError(resume.blocked(code))")
        assertTrue(publish, publish.indexOf("systemProtectionSnapshot(restoreShown = restoreShown)") in 0 until assigned)
        val next = block(kotlin("VpnState.kt"), "fun nextRestoreView(status: VpnStatus, restore: Boolean, systemStartInFlight: Boolean)")
        assertTrue(next, next.contains("restore -> RestoreView.SHOWN") &&
            next.contains("status == VpnStatus.IDLE -> if (restoreView == RestoreView.NONE) RestoreView.NONE else RestoreView.ENDED") &&
            next.contains("status != VpnStatus.CONNECTED && showsRestore && systemStartInFlight -> RestoreView.SHOWN"))
        val snapshot = block(bridge, "private fun systemProtectionSnapshot(")
        assertTrue(snapshot, snapshot.contains("androidVpn.flags { systemStartInFlight || shown }"))
        assertTrue(protection, protection.contains("publishedSystemFlags(host, tunnel, restoreWithoutTunnel = restoring() && !tunnel,"))
        assertFalse(bridge, bridge.contains("SharedVpnHost.systemFlags()"))
        // Reads and samples must straddle the Android call with the same establishment, even across a recovery.
        val answers = block(protection, "private inline fun <T> readHost(")
        assertInOrder(answers, "val before = establishedTunnel.get()?.takeIf { activeInstance() == it.instance }",
            "SharedVpnHost.systemFlags()", "before != null && activeInstance() == before.instance && establishedTunnel.get() === before")
        val sampler = block(protection, "fun observeAlwaysOn(")
        assertTrue(sampler, sampler.contains("readHost { host, established -> if (established) remember(host.first) }"))
        assertEquals(2, protection.split("SharedVpnHost.systemFlags()").size - 1)
        assertTrue(bridge, bridge.contains("if (activeProtocol == null) null else tunnelInstanceEpoch.get()"))
        val marked = publish.indexOf("androidVpn.established(tunnelInstanceEpoch.get())")
        assertTrue(publish, marked >= 0 && marked < publish.indexOf("systemProtectionSnapshot(restoreShown = restoreShown)"))
        // Only by the tunnel's own CONNECTED, never by a republication of it (seventh review).
        assertTrue(publish, publish.contains(
            "if (replacing == null && status == VpnStatus.CONNECTED && protocol != null && activeProtocol == protocol) {"))
        assertEquals(1, bridge.split("androidVpn.established(").size - 1)
        assertEquals(1, protection.split("establishedTunnel.set(Established(instance))").size - 1)
        // Its end, with the repeated recovery checks and stops shared below: a step failing after a published CONNECTED (each
        // of the three connections), a stop, a revoked identity's cleanup, a tunnel that ended on its
        // own, and a recovery's stop of a Core without a copy of its interface, unconfirmed stop, missing
        // interface, failed restart without a copy, connected restart whose record the storage refused and whose
        // stop is unconfirmed, superseded restart and end.
        assertTrue(protection, protection.contains("fun ending() = establishedTunnel.set(null)"))
        assertEquals(10, bridge.split("androidVpn.ending()").size - 1)
        for (start in listOf("connectOpenVpn", "reconnectOpenVpn")) {
            assertInOrder(block(bridge, "private suspend fun $start("), "finishOpenVpnStartLocked(", "publishOpenVpnConnection(")
        }
        assertInOrder(block(bridge, "private suspend inline fun finishOpenVpnStartLocked("),
            "checkRequest(epoch)", "publish()", "catch (error: Exception)", "androidVpn.ending()",
            "finishEngineStopLocked(VpnProtocol.OPENVPN, openVpn.disconnect(timing))", "confirmRestoredTunnelLocked()")
        // The recovery of a WireGuard tunnel is no such place: it neither stops an engine nor starts one, since
        // Android lets packets out of the VPN while an interface replaces another.
        assertEquals(1, bridge.split("wireGuard.connect(").size - 1)
        assertTrue(block(bridge, "private fun tryWireGuardStages(").contains("wireGuard.connect("))
        for (step in listOf("continueFrozenConnectionLocked", "followRecoveryLocked", "tryOtherPathLocked", "moveToStealthLocked",
            "returnToNodeLocked", "refreshStealthOutboundLocked", "reconcileStealthPathLocked", "refreshWireGuardRecoveryLocked")) {
            val body = block(bridge, "private fun $step(")
            assertFalse(body, body.contains("isconnect"))
        }
        assertTrue(block(bridge, "private suspend fun tunnelEndedUnexpectedly(").contains("androidVpn.ending()"))
        val stop = block(bridge, "private suspend fun disconnectLocked(")
        assertTrue(stop, stop.indexOf("androidVpn.ending()") in 0 until stop.indexOf("emitState(VpnStatus.DISCONNECTING, protocol, null)"))
        assertTrue(block(bridge, "internal fun captureHostLoss(").contains("androidVpn.hostLost(epoch)"))
        assertTrue(block(protection, "fun hostLost(").contains(
            "establishedTunnel.updateAndGet { if (it?.instance == instance) null else it }"))
        val unheld = "if (!OpenVpnService.holdsInterface()) androidVpn.ending()"
        assertEquals(2, bridge.split(unheld).size - 1)
        // The interrupted engine and any failed restart both recheck the TUN before yielding the mutex.
        val attempt = block(bridge, "private suspend fun recoverOpenVpn(")
        assertInOrder(block(attempt, "fun refreshInterface()"), unheld, "if (retry && current()) refreshOpenVpnRecovery()")
        val stopOld = block(attempt, "suspend fun stopOld() = withTunnelOperation {")
        assertInOrder(stopOld, unheld, "stopRecoveryCoreLocked()", "refreshInterface()")
        val restart = block(attempt, "suspend fun restartLocal(): Unit = withTunnelOperation {")
        assertInOrder(restart, "if (!current()) {", "androidVpn.ending()", "finishEngineStopLocked(",
            "} catch (failure: Throwable) {", "refreshInterface()", "stopRecoveryCoreLocked()", "throw interrupted ?: failure")
        assertInOrder(block(bridge, "private suspend fun stopRecoveryCoreLocked("),
            "if (openVpn.disconnect()) return", "androidVpn.ending()", "throw VpnNativeException(\"openvpn_stop_timeout\")")
        assertInOrder(attempt, "stopOld = ::stopOld", "restartLocal = { StoragePatience.afterRefusal(refused, ::restartLocal) }")
        assertTrue(block(bridge, "private suspend fun endOpenVpnRecoveryLocked(").contains("androidVpn.ending()"))
        val decision = block(bridge, "internal fun userStopEndsSystemRestore(): Boolean")
        assertTrue(decision, decision.contains("currentState.run {") &&
            decision.contains("status != VpnStatus.CONNECTED && (systemStartInFlight ||") &&
            decision.contains("restoreView != RestoreView.NONE && activeProtocol == null &&") &&
            decision.contains("(status != VpnStatus.ERROR || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q))"))
        val call = block(bridge, "override fun onMethodCall(call: MethodCall, result: MethodChannel.Result)")
        val byUser = call.substring(call.indexOf("\"disconnectByUser\" ->"))
        // Settings that cannot open leave that stop to the app (VM campaign of 11/12/2026).
        assertTrue(byUser, byUser.contains("if (!userStopEndsSystemRestore() && userStopOpensSettings() && sendToVpnSettings()) {"))
        // The user stop of an OpenVPN recovery with no VPN established never takes Android's false for an
        // answer: the settings the app may read decide (second review of the seventh, 28/11).
        assertTrue(bridge, bridge.contains("internal fun userStopOpensSettings(): Boolean = userStopRequiresSettings(userStopPermanentVpn())"))
        assertTrue(bridge, bridge.contains("internal fun userStopPermanentVpn(): Boolean? = androidVpn.permanentForStop("))
        assertTrue(bridge, bridge.contains("recoveringOpenVpn = activeProtocol == VpnProtocol.OPENVPN && currentState.isOpenVpnRecovery"))
        val permanent = block(protection, "fun permanentForStop(")
        assertInOrder(permanent, "readHost { host, established ->",
            "if (host.first == false && recoveringOpenVpn && !established) recoveryPermanentVpn() else host.first")
        val recovery = kotlin("VpnState.kt").lines().joinToString(" ") { it.trim() }
        assertTrue(recovery, recovery.contains("val isOpenVpnRecovery: Boolean get() = protocol == VpnProtocol.OPENVPN && " +
            "status == VpnStatus.CONNECTING && messageCode == \"openvpn_reconnecting\""))
        val known = block(protection, "private fun recoveryPermanentVpn(): Boolean? = when")
        assertTrue(known, known.contains("Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> alwaysOnSetting() != false") &&
            known.indexOf("lockdownSetting() == true -> true") in 0 until known.indexOf("else -> alwaysOnWhileEstablished"))
        assertFalse(host, host.contains("fun userStopOpensSettings()"))
        val tile = block(bridge, "internal fun toggleFromQuickTile(")
        assertTrue(tile, tile.contains("if (stopRestore && userStopEndsSystemRestore()) QuickTileAction.DISCONNECT") &&
            tile.contains("else quickTileAction(activeProtocol, userStopPermanentVpn())"))
        // A stop that finds nothing left to stop connects nothing (fifth review, 27/11), nor does a stop of a tunnel
        // that ended for good while the tile read the permanent VPN (review of E1-E3, 28/11).
        val guard = tile.indexOf("if (action == QuickTileAction.CONNECT && (stopRestore || stopping || appRequest.get())) {")
        assertTrue(tile, guard >= 0 && tile.indexOf("onComplete(null)", guard) in guard until tile.indexOf("operationScope.launch"))
        val service = kotlin("VpnQuickTileService.kt")
        assertInOrder(block(service, "override fun onClick()"),
            "val click = runtime.quickTileClick()", "unlockAndRun { runClick(runtime, click) }")
        val click = block(service, "private fun runClick(")
        assertInOrder(click, "click == runtime.quickTileClick(click)", "if (!stillCurrent())", "val stopping = click.stopping")
        val ends = click.indexOf("val stopsRestore = stopping && runtime.userStopEndsSystemRestore()")
        assertTrue(click, ends >= 0 && click.indexOf("if (stopping && !stopsRestore && runtime.userStopOpensSettings()) {") > ends)
        assertTrue(click, click.contains("runtime.toggleFromQuickTile(stopRestore = stopsRestore, stopping = stopping, stillCurrent = ::stillCurrent)"))
        assertInOrder(tile, "val requestEpoch = synchronized(systemStartLock)", "if (stillCurrent()) cancelSystemStart()")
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
            start.contains("stealth = stealth, openApp = openApp, amnezia = amnezia))"))
        assertTrue(notifier, notifier.contains("shown.actionRequired, shown.waitingForNetwork, shown.stealth, shown.stealthStalled, shown.openApp, shown.amnezia)"))
        // Â« Stealth Â» reaches the patched AAR's notification and the companion service alike. A stalled
        // stealth recovery is said by each update and reaches the patched AAR's notification only: the
        // companion service never carries a stealth tunnel (WireGuardRuntimePolicy).
        val update = block(notifier, "fun update(")
        assertTrue(update, update.contains("stealthStalled = isStealthStalled,") &&
            update.contains("stealth = isStealth ?: it.stealth)") &&
            update.contains("isReconnecting, isWaitingForNetwork, shown.stealth, shown.amnezia)"))
        val notify = block(restoreHost, "fun notify(")
        assertTrue(notify, notify.contains("requiresAction = unprotected, isWaitingForNetwork = waiting, amnezia = profile?.amnezia == true)"))
        val restore = block(restoreJob, "private suspend fun restoreReserved(")
        assertTrue(block(restore, "val waited = attempt.awaitNetwork(target)").contains(
            "if (!waiting) showRestoreStep(waiting = true)"))
        assertTrue(restore, restore.contains("if (waiting || waited) showRestoreStep(waiting = false)"))
        val destroyed = block(host, "\"onHostDestroyed\" -> {")
        val lost = destroyed.indexOf("if (event != null) runtime.onVpnHostLost(\"vpn_host_destroyed\", event, release)")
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
        val restart = block(bridge, "private fun refreshStealthOutboundLocked(")
        assertInOrder(restart, "StealthOutboundRecovery.Action.NONE -> return false",
            "StealthOutboundRecovery.Action.RESTART -> false", "StealthOutboundRecovery.Action.NEXT -> true",
            "usableStealthEntries(request)")
        assertFalse(restart, restart.contains("tunnelEndedUnexpectedly(") || restart.contains("dispatchAsync") ||
            restart.contains("blockResume(") || restart.contains("wireGuard.disconnect("))
        val usable = restart.indexOf("if (usable.candidates.isNotEmpty()) {")
        assertTrue(restart, usable >= 0 && restart.indexOf("stealthStalled = false", usable) in
            usable until restart.indexOf("wireGuard.restartStealthOutbound("))
        val window = restart.indexOf("if (!next || wireGuardRecovery.state != WireGuardRecoveryPolicy.State.RECOVERING) return false")
        assertTrue(restart, window >= 0 && restart.indexOf("stealthStalled = true") > window)
        assertEquals(1, bridge.split("stealthStalled = true").size - 1)
        val refresh = block(bridge, "private fun refreshWireGuardRecoveryLocked(")
        assertInOrder(refresh, "wireGuardRecovery.observe(", "val state = wireGuardRecovery.state",
            "val connected = state == WireGuardRecoveryPolicy.State.CONNECTED", "refreshStealthOutboundLocked(after)")
        val outbound = refresh.indexOf("refreshStealthOutboundLocked(after)")
        val cleared = refresh.indexOf(
            "if (!wireGuardStealth || connected) stealthStalled = false")
        val stalled = refresh.indexOf(
            "val stalled = stealthStalled && state == WireGuardRecoveryPolicy.State.RECOVERING")
        assertTrue(refresh, outbound >= 0 && cleared > outbound && stalled > cleared)
        assertTrue(refresh, refresh.contains("val code = if (stalled) STEALTH_RECOVERY_STALLED else state.messageCode") &&
            refresh.contains("isStealth = wireGuardStealth, isStealthStalled = stalled)"))
        val connect = bridge.indexOf("val candidate = wireGuard.stealthCandidate()")
        assertTrue(connect >= 0 && bridge.indexOf("stealthStalled = false", connect) in
            connect until bridge.indexOf("if (candidate != null) wireGuardStage = AutomaticStage.STEALTH", connect))
        assertEquals(2, bridge.split("tunnelEndedUnexpectedly(").size - 1) // callback and declaration
        val down = block(bridge, "onUnexpectedTunnelDown =")
        assertTrue(down, down.contains("val instance = tunnelInstanceEpoch.get()") &&
            down.contains("tunnelEndedUnexpectedly(ticket, instance)"))
        val unexpected = block(bridge, "private suspend fun tunnelEndedUnexpectedly(")
        assertTrue(unexpected, unexpected.contains("val protocol = VpnProtocol.WIREGUARD") &&
            unexpected.contains("instance != tunnelInstanceEpoch.get()") && unexpected.contains("wireGuard.isConnected()"))
        val state = kotlin("VpnState.kt")
        assertTrue(state.contains(
            "WIREGUARD_RECOVERY_CODES = setOf(\"wireguard_waiting_network\", \"wireguard_recovering\", \"stealth_recovery_stalled\")"))
        assertTrue(state.contains("status == VpnStatus.CONNECTING && messageCode in WIREGUARD_RECOVERY_CODES"))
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
        assertInOrder(guarded, "releaseIdleHost {", "SharedVpnHost.releaseOrphanedHost(appContext)")
        checkIdleRelease()
        val obtain = block(bridge, "fun obtain(context: Context): AndroidVpnBridge")
        assertTrue(obtain, obtain.contains("it.releaseOrphanedHostAtStart()"))
    }

    private fun checkIdleRelease() {
        val release = block(bridge.substringAfter("private inline fun releaseIdleHost("), "stop: () -> Unit): Boolean")
        val locked = block(release, "synchronized(systemStartLock)")
        assertInOrder(locked, "if (activeProtocol != null || systemStartInFlight || hostRelease != null || !eligible()) return false",
            "HostRelease(SharedVpnHost.systemStartCount(), tunnelRequestEpoch.get())", "hostRelease = it")
        assertInOrder(release, locked, "try { stop() } finally { endHostRelease(release) }")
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
