package com.fuzevpn.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import com.fuzevpn.android.openvpn.physicalApiNetwork

/**
 * What the app keeps about its own updates. Two notes: a restart mark was left by a version that notes it
 * (SystemVpnResumeSentinel), and the last update known to have left the app its network.
 *
 * Android 10 to 16 may leave a VPN app without any network once it is updated with its tunnel up, until the device
 * restarts. When the system learns of the update before it has closed that tunnel, a rule meant for the other apps
 * lands on this one too: nothing reaches it but through that tunnel, and nothing removes the rule afterwards (AOSP
 * PermissionMonitor, corrected in Android 17; Android 16 VM, 26/12/2026: no handshake and no API answer for minutes,
 * while the other apps were online). The app can neither see that rule nor undo it. It can tell that nothing has
 * answered it since its update, on a network Android finds good, and say what helps.
 */
internal object UpdateNotes {
    private const val PREFERENCES = "fuzevpn.updates.v1"
    private const val MARKS_LEFT = "marks_left"
    private const val KEPT_SINCE = "kept_since"

    /** A tunnel of this process got no answer at all: until then, the app has only not asked yet. */
    @Volatile
    var triedInVain = false
        private set

    /** A tunnel got no answer at all. Without a network by then, or once the app is known to have kept it, that tells nothing. */
    fun unanswered(context: Context) {
        if (networkMaybeCut(context)) triedInVain = true
    }

    private fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    /** When this device started, on the clock of the exits and of the updates. */
    fun deviceStartedMs(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    /** The time of the last update that [networkKept] noted. */
    fun keptSince(context: Context): Long = preferences(context).getLong(KEPT_SINCE, 0)

    /** Whether a version that notes it (1.4.3 or later) has left a restart mark: without one, nothing is to restore. */
    fun marksLeft(context: Context): Boolean = preferences(context).getBoolean(MARKS_LEFT, false)

    /** A restart mark was left. It proves no answer: a restore that still waits for a network leaves one too. */
    fun markLeft(context: Context) {
        if (!marksLeft(context)) preferences(context).edit { putBoolean(MARKS_LEFT, true) }
    }

    /**
     * The last update left this app its network: the API or a tunnel answered since, or no tunnel was up. A notification
     * that still advises to restart the device, after a start that failed, is drawn again without it. Never throws.
     */
    fun networkKept(context: Context) {
        try {
            val updated = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            if (keptSince(context) != updated) {
                preferences(context).edit { putLong(KEPT_SINCE, updated) }
                if (triedInVain) {
                    runCatching { VpnForegroundService.relocalize(context) }
                    runCatching { WireGuardForegroundNotifier.relocalize() }
                }
            }
        } catch (_: Exception) {
            // The advice may then be given once too often.
        }
    }

    /** Whether Android may have kept its network from this app since its update. Never throws. */
    fun networkMaybeCut(context: Context): Boolean = cutNetwork(context) != null

    /** The network that Android may have kept from this app: the default one. Null: nothing says so. Never throws. */
    fun cutNetwork(context: Context): Network? = if (!unansweredSinceUpdate(context)) null else try {
        // Android's own check of the network, which that rule does not touch: without it, the network itself may fail.
        context.getSystemService(ConnectivityManager::class.java)?.physicalApiNetwork()
    } catch (_: Exception) {
        null
    }

    /** The same, whatever the network is now. Never throws. */
    fun unansweredSinceUpdate(context: Context): Boolean = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        maybeCut(Build.VERSION.SDK_INT, info.firstInstallTime, info.lastUpdateTime, deviceStartedMs(), keptSince(context))
    } catch (_: Exception) {
        false
    }

    /** An update of an installed app, made since the device started, after which nothing has answered. */
    internal fun maybeCut(sdk: Int, installedMs: Long, updatedMs: Long, startedMs: Long, keptSinceMs: Long): Boolean =
        sdk in Build.VERSION_CODES.Q..Build.VERSION_CODES.BAKLAVA && updatedMs > maxOf(installedMs, startedMs) &&
            keptSinceMs != updatedMs
}
