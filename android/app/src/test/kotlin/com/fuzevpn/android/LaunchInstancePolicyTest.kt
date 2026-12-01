package com.fuzevpn.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which MainActivity instance runs Dart and holds the process-wide VPN and billing bridges. */
class LaunchInstancePolicyTest {
    // The launcher, the tile, the notification and Recents: the root of the app's own task.
    @Test fun theRootOfTheAppsTaskDrivesTheApp() {
        assertTrue(LaunchInstancePolicy.drivesApp(isTaskRoot = true, startedForResult = false))
    }

    // Android keeps a start for a result in the caller's task, despite singleTask. A caller that
    // finishes itself right after leaves the copy at the root of that task: it still does not drive.
    @Test fun aStartForAResultNeverDrivesTheApp() {
        assertFalse(LaunchInstancePolicy.drivesApp(isTaskRoot = true, startedForResult = true))
        assertFalse(LaunchInstancePolicy.drivesApp(isTaskRoot = false, startedForResult = true))
    }

    @Test fun anInstanceAboveAnotherActivityNeverDrivesTheApp() {
        assertFalse(LaunchInstancePolicy.drivesApp(isTaskRoot = false, startedForResult = false))
    }
}
