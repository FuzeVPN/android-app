package com.fuzevpn.android

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which past exit lets a process start restore the permanent VPN (defect 9). Only deaths that
 * ActivityManager follows with a sticky restart do, a moment ago, of the main process
 * (reviews vm31p and vm31r).
 */
class ProcessRestartExitTest {
    private val main = "com.fuzevpn"
    private val renderer = "com.google.android.webview:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0"
    private val now = 1_800_000_000_000L

    private fun restores(vararg exits: PastExit) = mainProcessDiedUnintendedly(exits.toList(), main, now)

    // Every reason Android defines, by name, with whether a restart follows it.
    private val reasons = mapOf(
        "REASON_UNKNOWN" to (ApplicationExitInfo.REASON_UNKNOWN to false),
        "REASON_EXIT_SELF" to (ApplicationExitInfo.REASON_EXIT_SELF to false),
        "REASON_SIGNALED" to (ApplicationExitInfo.REASON_SIGNALED to true),
        "REASON_LOW_MEMORY" to (ApplicationExitInfo.REASON_LOW_MEMORY to true),
        "REASON_CRASH" to (ApplicationExitInfo.REASON_CRASH to true),
        "REASON_CRASH_NATIVE" to (ApplicationExitInfo.REASON_CRASH_NATIVE to true),
        "REASON_ANR" to (ApplicationExitInfo.REASON_ANR to true),
        "REASON_INITIALIZATION_FAILURE" to (ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to false),
        "REASON_PERMISSION_CHANGE" to (ApplicationExitInfo.REASON_PERMISSION_CHANGE to true),
        "REASON_EXCESSIVE_RESOURCE_USAGE" to (ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to true),
        "REASON_USER_REQUESTED" to (ApplicationExitInfo.REASON_USER_REQUESTED to false),
        "REASON_USER_STOPPED" to (ApplicationExitInfo.REASON_USER_STOPPED to false),
        "REASON_DEPENDENCY_DIED" to (ApplicationExitInfo.REASON_DEPENDENCY_DIED to true),
        "REASON_OTHER" to (ApplicationExitInfo.REASON_OTHER to false),
        "REASON_FREEZER" to (ApplicationExitInfo.REASON_FREEZER to false),
        "REASON_PACKAGE_STATE_CHANGE" to (ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE to false),
        "REASON_PACKAGE_UPDATED" to (ApplicationExitInfo.REASON_PACKAGE_UPDATED to false),
    )

    @Test fun eachExitReasonIsDecided() {
        // A reason added by a later SDK must be decided here before it can be compiled against.
        val defined = ApplicationExitInfo::class.java.fields.map { it.name }.filter { it.startsWith("REASON_") }.toSet()
        assertEquals(defined, reasons.keys)
        for ((name, reason) in reasons) {
            assertEquals(name, reason.second, restores(PastExit(main, reason.first, now - 1_000)))
        }
    }

    @Test fun aRendererThatDiesAfterTheMainProcessIsSkipped() {
        val crash = PastExit(main, ApplicationExitInfo.REASON_CRASH_NATIVE, now - 5_000)
        assertTrue(restores(PastExit(renderer, ApplicationExitInfo.REASON_OTHER, now - 4_990), crash))
        assertTrue(restores(PastExit(renderer, ApplicationExitInfo.REASON_EXIT_SELF, now - 4_990), crash))
        val stopped = PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, now - 5_000)
        assertFalse(restores(PastExit(renderer, ApplicationExitInfo.REASON_CRASH, now - 4_990), stopped))
        assertFalse(restores(PastExit(renderer, ApplicationExitInfo.REASON_SIGNALED, now - 4_990)))
        assertFalse(restores())
    }

    @Test fun onlyTheNewestExitOfTheMainProcessCounts() {
        assertFalse(restores(
            PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, now - 2_000),
            PastExit(main, ApplicationExitInfo.REASON_CRASH, now - 60_000),
        ))
        assertFalse(restores(
            PastExit(main, ApplicationExitInfo.REASON_CRASH, now - 60_000),
            PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, now - 2_000),
        ))
    }

    // Review vm31r: Android 11 sorts with (int) (b.timestamp - a.timestamp), so a gap of 2^31 to
    // 2^32 ms (25 to 50 days) puts the older record first. The newest is chosen by time.
    @Test fun theNewestIsChosenByTimeWhateverTheListOrder() {
        val crash = PastExit(main, ApplicationExitInfo.REASON_LOW_MEMORY, now - 3_000)
        val update = PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, now - 3_000 - 30L * 86_400_000)
        val renderer = PastExit(renderer, ApplicationExitInfo.REASON_OTHER, now - 2_990)
        assertTrue(restores(update, crash))
        assertTrue(restores(update, renderer, crash))
        assertTrue(restores(renderer, crash, update))
    }

    // An update ends the process, its tunnel and the sentinel, and Android restarts none of them. It is announced
    // to the new version, which restores an armed process if the update, or a death just before it, ended it.
    @Test fun anUpdateRestoresOnlyTheTunnelItEnded() {
        val requested = ApplicationExitInfo.REASON_USER_REQUESTED
        val updated = ApplicationExitInfo.REASON_PACKAGE_UPDATED
        fun afterUpdate(sdk: Int, vararg exits: PastExit) = mainProcessEndedByUpdate(exits.toList(), main, now, sdk)
        // Android 14 names it; Android 11 to 13 filed it with the stops the user asks for.
        for (sdk in 34..37) assertTrue("$sdk", afterUpdate(sdk, PastExit(main, updated, now - 3_000)))
        for (sdk in 30..33) assertTrue("$sdk", afterUpdate(sdk, PastExit(main, requested, now - 3_000)))
        // Its time is the installer's, a little before or after the exit; a reason that names it needs none.
        assertTrue(afterUpdate(33, PastExit(main, requested, now + 3_000)))
        assertTrue(afterUpdate(34, PastExit(main, updated, now - 600_000)))
        // A stop from the task manager leaves the mark: the update that follows brings nothing back.
        assertFalse(afterUpdate(34, PastExit(main, requested, now - 3_000)))
        assertFalse(afterUpdate(33, PastExit(main, requested, now - 60_001)))
        assertFalse(afterUpdate(34, PastExit(main, ApplicationExitInfo.REASON_USER_STOPPED, now - 3_000)))
        // A death the update came right after, before anything restored it.
        assertTrue(afterUpdate(34, PastExit(main, ApplicationExitInfo.REASON_LOW_MEMORY, now - 20_000)))
        assertFalse(afterUpdate(34, PastExit(main, ApplicationExitInfo.REASON_LOW_MEMORY, now - 600_000)))
        // The renderer ends with it; no record of the main process proves nothing.
        assertTrue(afterUpdate(34, PastExit(renderer, ApplicationExitInfo.REASON_OTHER, now - 2_990), PastExit(main, updated, now - 3_000)))
        assertFalse(afterUpdate(34, PastExit(renderer, updated, now - 3_000)))
        assertFalse(afterUpdate(34))
    }

    // Android 14 VM, 25/12/2026, permanent VPN off, the tile added. The update ended the connected app (23:03:45.391);
    // SystemUI bound the tile again (23:03:46.492) and the end of the same update stopped that process as well, 18 ms
    // old, before its Application.onCreate (23:03:46.510, « pkg removed »). The VPN did not come back.
    private val ended = now
    private val stoppedAgain = PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, ended + 1_119)
    private val theUpdate = PastExit(main, ApplicationExitInfo.REASON_PACKAGE_UPDATED, ended)
    private val before = arrayOf(
        PastExit(main, ApplicationExitInfo.REASON_PACKAGE_UPDATED, ended - 92_706),
        PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, ended - 11L * 86_400_000),
    )
    private fun afterUpdate(sdk: Int, updatedMs: Long, vararg exits: PastExit) =
        mainProcessEndedByUpdate(exits.toList(), main, updatedMs, sdk)

    @Test fun whatAnUpdateStopsAfterItDoesNotHideIt() {
        // Android dates the update between the two exits, or a little before the first.
        for (updated in listOf(ended - 5, ended + 20, ended + 1_119)) for (sdk in 34..37) {
            assertTrue("$sdk $updated", afterUpdate(sdk, updated, stoppedAgain, theUpdate, *before))
            assertTrue("$sdk $updated", afterUpdate(sdk, updated, *before, theUpdate, stoppedAgain))
        }
        // Two processes started meanwhile; one stopped only once a slow compilation of the new version was over.
        assertTrue(afterUpdate(34, ended + 20, stoppedAgain.copy(timestampMs = ended + 90_000), stoppedAgain, theUpdate))
        // The death the update came right after is still seen behind that stop.
        assertTrue(afterUpdate(34, ended + 20, stoppedAgain, PastExit(main, ApplicationExitInfo.REASON_LOW_MEMORY, ended - 20_000)))
    }

    // Same VM, 26/12/2026: the app opened from its icon while it was updated. Android gave up the start under way as the
    // update ended, and filed it over the newest end, that of the armed process (pid 6027, 01:59:55.660 replaced by
    // 01:59:56.364, reason 13). The VPN did not come back.
    @Test fun anAppOpenedWhileItIsUpdatedStillGetsItsTunnelBack() {
        val refused = PastExit(main, ApplicationExitInfo.REASON_OTHER, ended + 704)
        for (updated in listOf(ended - 5, ended + 20, ended + 704)) for (sdk in 30..37) {
            assertTrue("$sdk $updated", afterUpdate(sdk, updated, refused, PastExit(main, ApplicationExitInfo.REASON_PACKAGE_UPDATED, ended - 127_181)))
            assertTrue("$sdk $updated", afterUpdate(sdk, updated, stoppedAgain, refused))
        }
        // Android 16 dates the update, compiles the app, and only then ends it: more than a minute later on a slow device.
        for (sdk in 36..37) assertTrue("$sdk", afterUpdate(sdk, ended - 90_000, refused))
        assertFalse(afterUpdate(35, ended - 90_000, refused))
        assertFalse(afterUpdate(36, ended - 600_000, refused))
        // Not at any time: that end belongs to the update. Without one, it restores nothing.
        assertFalse(afterUpdate(34, ended + 60_705, refused))
        assertFalse(mainProcessDiedUnintendedly(listOf(refused), main, ended + 2_000))
        // Another process filed that way says nothing about the app's own.
        assertFalse(afterUpdate(34, ended, refused.copy(processName = renderer), PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, ended - 3_000)))
    }

    // Up to 1.4.0 the mark was left with the permanent VPN only: updated to this version, a connected app lost its VPN
    // without a word. What Android keeps of the update tells that a tunnel ran (« fins.txt », VMs of 26/12/2026).
    private val byInstaller = "stop com.fuzevpn due to installPackageLI"
    private val cut = PastExit(main, ApplicationExitInfo.REASON_PACKAGE_UPDATED, ended, 125, byInstaller)
    private fun cutsATunnel(vararg exits: PastExit, updated: Long = ended + 20) = updateEndedForegroundService(exits.toList(), main, updated)

    @Test fun anUpdateFromAVersionThatLeftNoMarkStillTellsThatItCutATunnel() {
        // Android 14 and later name it; Android 11 to 13 file it with the stops the user asks for, in the installer's words.
        for (reason in listOf(ApplicationExitInfo.REASON_PACKAGE_UPDATED, ApplicationExitInfo.REASON_USER_REQUESTED)) {
            for (updated in listOf(ended - 5, ended + 20, ended + 60_000)) assertTrue("$reason $updated", cutsATunnel(cut.copy(reason = reason), updated = updated))
        }
        // Android 17 names it too, in other words (« fins.txt » of its VM, 26/12/2026): only the name counts there.
        for (words in listOf("stop com.fuzevpn due to killDueToPackageUpdate", "stop com.fuzevpn due to stopPackageTimeout", "", null)) {
            assertTrue("$words", cutsATunnel(cut.copy(description = words)))
        }
        // Android 16 gives the update its time, compiles the app, then stops it: on a slow device, more than a minute later.
        for (updated in listOf(ended - 60_001, ended - 600_000)) assertTrue("$updated", cutsATunnel(cut, updated = updated))
        // The process the tile starts during the installation, stopped as it ends, hides nothing, in any order.
        val tile = PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, ended + 1_119, 1000, "stop com.fuzevpn due to pkg removed")
        assertTrue(cutsATunnel(tile, cut, *before))
        assertTrue(cutsATunnel(*before, cut, tile))
    }

    // An update that found no tunnel up cannot have cost the app its network either (UpdateNotes).
    @Test fun anUpdateTellsWhenNoTunnelCanHaveBeenUp() {
        fun none(vararg exits: PastExit, updated: Long = ended + 20) = updateEndedNoTunnel(exits.toList(), main, updated)
        assertTrue("not running", none(*before))
        assertTrue("not running, never ended", none())
        for (importance in listOf(200, 230, 325, 400, 1000)) assertTrue("$importance", none(cut.copy(importance = importance), *before))
        // With its tunnel, or on the screen, where Android does not tell; an importance it did not keep.
        for (importance in listOf(0, 100, 125)) assertFalse("$importance", none(cut.copy(importance = importance)))
        // Ended up to ten minutes after the time of the update (Android 16), or filed over by a start given up.
        assertFalse(none(cut, updated = ended - 600_000))
        assertFalse(none(cut.copy(reason = ApplicationExitInfo.REASON_OTHER, importance = 1000)))
        assertFalse("no time", none(updated = 0))
    }

    // Cut by an update, then updated again with its VPN off: nothing has given its network back since.
    @Test fun anEarlierUpdateMayStillHoldTheAppsNetwork() {
        val hour = 3_600_000L
        val earlier = cut.copy(timestampMs = ended - hour)
        fun held(vararg exits: PastExit, started: Long = ended - 2 * hour, kept: Long = 0) =
            earlierUpdateMayHaveCut(exits.toList(), main, ended, started, kept)
        assertTrue(held(earlier))
        assertTrue("an answer after an update before it only", held(earlier, kept = ended - 2 * hour))
        assertTrue("Android 11 to 13", held(earlier.copy(reason = ApplicationExitInfo.REASON_USER_REQUESTED)))
        assertTrue("on the screen", held(earlier.copy(importance = 100)))
        // Answered since: this update has its own time, up to ten minutes before that end.
        for (kept in listOf(ended - hour - 600_000, ended - hour - 20, ended - hour + 5)) assertFalse("$kept", held(earlier, kept = kept))
        assertFalse("the device started since", held(earlier, started = ended - hour + 1))
        assertFalse("no tunnel then", held(earlier.copy(importance = 400)))
        assertFalse("a stop asked for", held(earlier.copy(reason = ApplicationExitInfo.REASON_USER_REQUESTED, description = "stop com.fuzevpn due to from pid 1")))
        assertFalse("another process", held(earlier.copy(processName = renderer)))
        assertFalse("the end by this update", held(cut))
    }

    @Test fun anUpdateThatCutNoTunnelRestoresNothing() {
        // No tunnel (400), or the app on the screen (100): the VPN may have been off for days, its record still READY.
        for (importance in listOf(0, 100, 200, 230, 325, 400, 1000)) assertFalse("$importance", cutsATunnel(cut.copy(importance = importance)))
        // An older update, which is kept too, and one the clock was changed after.
        for (updated in listOf(ended + 60_001, ended - 600_001, 0L)) assertFalse("$updated", cutsATunnel(cut, updated = updated))
        val stop = cut.copy(reason = ApplicationExitInfo.REASON_USER_REQUESTED)
        for (updated in listOf(ended + 60_001, ended - 60_001, 0L)) assertFalse("$updated", cutsATunnel(stop, updated = updated))
        // A start given up as the update took hold of the app no longer tells who asked for that end.
        assertFalse(cutsATunnel(cut.copy(reason = ApplicationExitInfo.REASON_OTHER, description = "INVALID START")))
        // The task manager of Android 13, a forced stop, a crash or a lack of memory just before: not the installer's words.
        for (words in listOf(null, "", "fully stop com.fuzevpn/0 by user request", "stop com.fuzevpn due to from pid 4021", "remove task")) {
            assertFalse("$words", cutsATunnel(cut.copy(reason = ApplicationExitInfo.REASON_USER_REQUESTED, description = words)))
        }
        for ((name, reason) in reasons) {
            val update = name == "REASON_PACKAGE_UPDATED" || name == "REASON_USER_REQUESTED"
            assertEquals(name, update, cutsATunnel(cut.copy(reason = reason.first)))
        }
        // Another process of the package says nothing about the tunnel, nor does the lack of any record.
        assertFalse(cutsATunnel(cut.copy(processName = renderer)))
        assertFalse(cutsATunnel())
    }

    @Test fun aStopAskedForBeforeTheUpdateStaysTheReason() {
        for (sdk in 34..37) for (reason in listOf(ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED)) {
            val byUser = PastExit(main, reason, ended - 3_000)
            assertFalse("$sdk $reason", afterUpdate(sdk, ended + 20, byUser, *before))
            assertFalse("$sdk $reason", afterUpdate(sdk, ended + 20, stoppedAgain, byUser, *before))
            assertFalse("$sdk $reason", afterUpdate(sdk, ended + 20, stoppedAgain, byUser.copy(timestampMs = ended + 19), *before))
        }
        // Nothing but what the update stopped: no proof of a tunnel it ended.
        assertFalse(afterUpdate(34, ended + 20, stoppedAgain))
    }

    // Android 16 gives the update its time, compiles the app, and only then ends its process: the user may stop it first.
    @Test fun aStopFromTheTaskManagerWhileTheUpdateCompilesTheAppStaysTheReason() {
        val before = PastExit(main, ApplicationExitInfo.REASON_PACKAGE_UPDATED, ended - 86_400_000, 125)
        val words = "fully stop com.fuzevpn/0 by user request"
        for (sdk in 34..37) {
            val byUser = PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, ended + 20_000, 125, words)
            assertFalse("$sdk", afterUpdate(sdk, ended, byUser, before))
            // The update itself, once more: the tile bound meanwhile.
            assertTrue("$sdk", afterUpdate(sdk, ended, byUser.copy(description = "stop com.fuzevpn due to pkg removed"), before.copy(timestampMs = ended)))
        }
    }

    @Test fun beforeAndroid14OnlyTheTimeStillTells() {
        val installed = PastExit(main, ApplicationExitInfo.REASON_USER_REQUESTED, ended)
        for (sdk in 30..33) for (updated in listOf(ended - 5, ended + 20)) {
            assertTrue("$sdk $updated", afterUpdate(sdk, updated, installed))
            assertTrue("$sdk $updated", afterUpdate(sdk, updated, stoppedAgain, installed))
        }
        // Known limit: a process the update stops hides an older stop from the task manager of Android 13.
        assertTrue(afterUpdate(33, ended, stoppedAgain, installed.copy(timestampMs = ended - 600_000)))
    }

    @Test fun anUpdateIsAwaitedForAMomentOnly() {
        assertTrue(updatedMomentsAgo(ended, ended))
        assertTrue(updatedMomentsAgo(ended, ended + 60_000))
        assertFalse(updatedMomentsAgo(ended, ended + 60_001))
        assertTrue("Android 16", updatedMomentsAgo(ended, ended + 600_000, 600_000))
        // The clock was set back: nothing tells that the update is recent.
        assertFalse(updatedMomentsAgo(ended, ended - 1))
    }

    // Same VM: SystemUI bound the tile again a second after the update had ended its process. That process was stopped as
    // it started or, in slower updates, never came: the next request (23:03:46.7) held on to a binding that led nowhere,
    // and the tile said « Connected » until the end of the campaign.
    @Test fun afterAnUpdateTheTileAsksForNothingUntilSystemUiLetsTheLostBindingGo() {
        fun lost(sdk: Int, atMs: Long, vararg exits: PastExit) = tileBindingLostMillis(exits.toList(), main, ended + 20, atMs, sdk)
        val onStart = ended + 1_326
        for (sdk in 30..34) assertEquals("$sdk", 34_793L, lost(sdk, onStart, stoppedAgain, theUpdate, *before))
        // 26/12/2026, 23:32:00.732 to 23:32:10.198: a slow update, no process in between.
        assertEquals(25_534L, lost(34, ended + 9_466, theUpdate, *before))
        assertEquals(1L, lost(34, stoppedAgain.timestampMs + 34_999, stoppedAgain, theUpdate))
        assertEquals(0L, lost(34, stoppedAgain.timestampMs + 35_000, stoppedAgain, theUpdate))
        assertEquals(0L, lost(34, stoppedAgain.timestampMs + 86_400_000, stoppedAgain, theUpdate))
        // A fast update is announced before SystemUI binds the tile again, which ends the wait: a short one is enough.
        for (atMs in listOf(ended + 442, ended + 999)) assertEquals(5_000L, lost(34, atMs, theUpdate, *before))
        assertEquals(34_000L, lost(34, ended + 1_000, theUpdate, *before))
        assertEquals(5_000L, lost(34, ended + 999, PastExit(renderer, ApplicationExitInfo.REASON_OTHER, ended - 30_000), theUpdate))
        // From Android 15, SystemUI hears of it and binds the tile again by itself.
        for (sdk in 35..37) for (atMs in listOf(ended + 442, onStart)) assertEquals("$sdk", 0L, lost(sdk, atMs, stoppedAgain, theUpdate))
        // A start given up as the update ends puts its own time over the end of the armed process: SystemUI had tried before.
        val refused = PastExit(main, ApplicationExitInfo.REASON_OTHER, stoppedAgain.timestampMs)
        assertEquals(34_793L, lost(34, onStart, refused, *before))
        assertEquals(34_900L, lost(34, ended + 9_100, refused.copy(timestampMs = ended + 9_000), *before))
        // The update ended no process: SystemUI held no tile.
        assertEquals(0L, lost(34, onStart, *before))
        assertEquals(0L, lost(34, onStart))
        // Android 10 records no exit: the previous process ended before this one started, at the latest (VM, 26/12/2026:
        // three updates in a row, the tile « Connected » for good). Started within a second of the update, it may have
        // made its request 5 s later, before the update stopped it: SystemUI lets that one go 36 s after the update.
        assertEquals(5_000L, lost(29, ended + 1_019))
        for (atMs in listOf(ended + 1_020, ended + 6_020)) assertEquals("$atMs", 35_000L, lost(29, atMs))
        assertEquals(31_554L, lost(29, ended + 9_466))
        assertEquals(1L, lost(29, ended + 41_019))
        for (atMs in listOf(ended + 41_020, ended + 60_000)) assertEquals("$atMs", 0L, lost(29, atMs))
        // Android 8 and 9 restore no tunnel: no wait there.
        for (sdk in 26..28) for (atMs in listOf(ended + 442, onStart)) assertEquals("$sdk", 0L, lost(sdk, atMs))
        // Whatever the clock did since, never longer than SystemUI keeps it.
        assertEquals(35_000L, lost(34, onStart, stoppedAgain.copy(timestampMs = ended + 86_400_000), theUpdate))
    }

    // Its predecessor ended before it asked for the tile: what was left to it still holds, even where the update was
    // long ago (the device slept) and nothing else tells of a lost binding. A click of now has its moment in any case.
    @Test fun aNewProcessTakesOverTheWaitForTheTile() {
        assertEquals("nobody waits", 0L, tileWaitMillis(0, null))
        assertEquals(25_534L, tileWaitMillis(25_534, null))
        assertEquals(20_000L, tileWaitMillis(0, 20_000))
        assertEquals(34_000L, tileWaitMillis(34_000, 20_000))
        assertEquals("over, and its job late", 1_000L, tileWaitMillis(0, -1_800_000))
        assertEquals(1_000L, tileWaitMillis(0, 300))
    }

    @Test fun onlyADeathAMomentAgoRestores() {
        val crash = ApplicationExitInfo.REASON_CRASH
        assertTrue(restores(PastExit(main, crash, now)))
        assertTrue(restores(PastExit(main, crash, now - 120_000)))
        assertFalse(restores(PastExit(main, crash, now - 120_001)))
        // A record from the future (the clock was set back) is no proof of a recent death.
        assertFalse(restores(PastExit(main, crash, now + 1)))
    }
}
