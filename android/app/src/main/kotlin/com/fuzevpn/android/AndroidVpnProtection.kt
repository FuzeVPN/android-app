package com.fuzevpn.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Android answers for a VPN with an established interface. A handshake has none yet.
 * A recovery that retains its interface keeps the proof. A failed stop invalidates
 * the proof even if the engine still needs stopping.
 */
internal class AndroidVpnProtection(
    private val appContext: Context,
    private val connectivity: ConnectivityManager,
    private val activeInstance: () -> Long?,
) {
    // OpenVPN may replace its interface without changing the tunnel instance.
    private class Established(val instance: Long)
    private val establishedTunnel = AtomicReference<Established?>()
    @Volatile var alwaysOnWhileEstablished: Boolean? = null
        private set
    @Volatile private var sampler: Job? = null

    /** Only an original CONNECTED under the tunnel mutex can establish a VPN. */
    fun established(instance: Long) {
        if (establishedTunnel.get()?.instance == instance) return
        UpdateNotes.networkKept(appContext)
        establishedTunnel.set(Established(instance))
    }

    fun ending() = establishedTunnel.set(null)
    fun hostLost(instance: Long) {
        establishedTunnel.updateAndGet { if (it?.instance == instance) null else it }
    }

    // Only trust a negative answer if the same tunnel was established across the
    // Android call. The interface may already have gone before Core reports it.
    private inline fun <T> readHost(use: (Pair<Boolean?, Boolean?>, Boolean) -> T): T {
        val before = establishedTunnel.get()?.takeIf { activeInstance() == it.instance }
        val host = runCatching { SharedVpnHost.systemFlags() }.getOrDefault(null to null)
        return use(host, before != null && activeInstance() == before.instance && establishedTunnel.get() === before)
    }

    fun flags(restoring: () -> Boolean) = readHost { host, tunnel ->
        publishedSystemFlags(host, tunnel, restoreWithoutTunnel = restoring() && !tunnel,
            alwaysOnSetting = ::alwaysOnSetting, lockdownSetting = ::lockdownSetting)
    }

    /** A user stop normally follows the host, even if a failed stop left an engine behind. */
    fun permanentForStop(recoveringOpenVpn: Boolean): Boolean? = readHost { host, established ->
        if (host.first == false && recoveringOpenVpn && !established) recoveryPermanentVpn() else host.first
    }

    // When Core has lost its interface, Android's false tells nothing. Android 12+
    // hides the owner. Without lockdown a change during recovery is then invisible.
    private fun recoveryPermanentVpn(): Boolean? = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> alwaysOnSetting() != false
        lockdownSetting() == true -> true
        else -> alwaysOnWhileEstablished
    }

    // Android sends no callback when always-on changes. Serialize start and exit
    // so a reconnection cannot lose its sampler. Never hold this lock across IPC.
    fun observeAlwaysOn(value: Boolean?, scope: CoroutineScope, connected: () -> Boolean, changed: () -> Unit) {
        fun remember(answer: Boolean?) {
            if (answer == null || answer == alwaysOnWhileEstablished) return
            alwaysOnWhileEstablished = answer
            changed()
        }
        remember(value)
        synchronized(this) {
            if (sampler?.isActive == true) return
            sampler = scope.launch {
                while (true) {
                    delay(2_000L)
                    synchronized(this@AndroidVpnProtection) {
                        if (!connected()) {
                            sampler = null
                            return@launch
                        }
                    }
                    readHost { host, established -> if (established) remember(host.first) }
                }
            }
        }
    }

    private fun setting(key: String) = Settings.Secure.getString(appContext.contentResolver, key)
    private fun lockdownSetting() = systemLockdownSetting(Build.VERSION.SDK_INT, appContext.packageName, ::setting)
    private fun alwaysOnSetting() = systemAlwaysOnSetting(Build.VERSION.SDK_INT, appContext.packageName, ::setting)

    // Without a tunnel the notification may claim protection only on positive evidence.
    fun lockdownBlocksTraffic() =
        runCatching { SharedVpnHost.systemFlags().second }.getOrNull() == true || lockdownSetting() == true

    /** Empty when none, null when Android refuses the read. */
    fun permanentVpnApp(): String? = runCatching { setting(ALWAYS_ON_VPN_APP_KEY).orEmpty() }.getOrNull()

    // Android 12+ hides the owner. A failed read cannot overrule the active VPN check.
    fun permanentVpnChanged(allowNone: Boolean): Boolean {
        val owner = permanentVpnApp() ?: return false
        return owner != appContext.packageName && !(allowNone && owner.isEmpty())
    }

    fun anotherPermanentVpn(): Boolean = permanentVpnChanged(allowNone = true)

    // Informational only: a failed read gives no reason to show a warning. Never return the provider.
    fun anotherVpnActive(restoring: Boolean) = activeInstance() == null && !restoring && defaultVpn()

    fun privateDnsProviderOnThisVpn() =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && activeInstance() != null && defaultVpn(privateDns = true)

    private fun defaultVpn(privateDns: Boolean = false): Boolean = try {
        val network = connectivity.activeNetwork
        network != null && connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
            (!privateDns || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                connectivity.getLinkProperties(network)?.privateDnsServerName != null)
    } catch (_: Exception) {
        false
    }

    // Only this user's default VPN can be revoked by prepare(). On Android 10 we
    // cannot tell the dead process's VPN apart from another app's. Wait, then refuse.
    fun previousVpnPresent(): Boolean = activeVpn().let { it == ActiveVpn.OWN || it == ActiveVpn.UNKNOWN }
    fun foreignVpnPresent(): Boolean = activeVpn().let { it == ActiveVpn.FOREIGN || it == ActiveVpn.UNKNOWN }

    private enum class ActiveVpn { NONE, OWN, FOREIGN, UNKNOWN }

    @Suppress("DEPRECATION")
    private fun activeVpn(): ActiveVpn = try {
        val active = connectivity.activeNetwork
        if (active == null) ActiveVpn.NONE else try {
            val capabilities = connectivity.getNetworkCapabilities(active)
            when {
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true -> ActiveVpn.NONE
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> ActiveVpn.UNKNOWN
                capabilities.ownerUid == Process.myUid() -> ActiveVpn.OWN
                else -> ActiveVpn.FOREIGN
            }
        } catch (_: SecurityException) {
            // Android 11 can refuse package-checked calls during process binding.
            if (connectivity.getNetworkInfo(active)?.type == ConnectivityManager.TYPE_VPN) ActiveVpn.UNKNOWN else ActiveVpn.NONE
        }
    } catch (_: Exception) {
        ActiveVpn.UNKNOWN
    }
}
