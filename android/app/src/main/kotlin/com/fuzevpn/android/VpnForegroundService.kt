package com.fuzevpn.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.edit
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Foreground notification service for OpenVPN and the unpatched WireGuard
 * development AAR. The release WireGuard AAR owns the notification directly
 * from GoBackend$VpnService, which also owns the TUN descriptor.
 */
class VpnForegroundService : Service() {
    /** What the notification shows: replaced as a whole by each start or update. */
    private data class Content(
        val protocol: VpnProtocol? = null,
        val status: VpnStatus = VpnStatus.CONNECTING,
        val reconnecting: Boolean = false,
        val waitingForNetwork: Boolean = false,
        val stealth: Boolean = false,
        val amnezia: Boolean = false,
    )

    private var content = Content()

    override fun onCreate() {
        super.onCreate()
        running = true
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, ACTION_UPDATE, null -> {
                content = Content(
                    protocol = VpnProtocol.fromWireValue(intent?.getStringExtra(EXTRA_PROTOCOL)),
                    status = VpnStatus.entries.firstOrNull { it.wireValue == intent?.getStringExtra(EXTRA_STATUS) }
                        ?: VpnStatus.CONNECTING,
                    reconnecting = intent?.getBooleanExtra("reconnecting", false) == true,
                    waitingForNetwork = intent?.getBooleanExtra("waiting_network", false) == true,
                    stealth = intent?.getBooleanExtra(EXTRA_STEALTH, false) == true,
                    amnezia = intent?.getBooleanExtra(EXTRA_AMNEZIA, false) == true,
                )
                showForeground()
            }
            ACTION_RELOCALIZE -> showForeground()
        }
        // Do not restart a tunnel after a process kill: v1 explicitly does
        // not implement always-on/lockdown behavior.
        return START_NOT_STICKY
    }

    private fun showForeground() {
        ensureChannel(this)
        val notification = notificationFor(this, content.protocol, content.status, reconnecting = content.reconnecting,
            waitingForNetwork = content.waitingForNetwork, stealth = content.stealth, amnezia = content.amnezia)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val NOTIFICATION_ID = 10101
        private const val CHANNEL_ID = "fuzevpn_connection"
        private const val ACTION_START = "com.fuzevpn.android.vpn.START"
        private const val ACTION_UPDATE = "com.fuzevpn.android.vpn.UPDATE"
        private const val ACTION_RELOCALIZE = "com.fuzevpn.android.vpn.RELOCALIZE"
        private const val EXTRA_PROTOCOL = "protocol"
        private const val EXTRA_STATUS = "status"
        private const val EXTRA_STEALTH = "stealth"
        private const val EXTRA_AMNEZIA = "amneziawg"
        private const val LOCALE_PREFERENCES = "fuzevpn.ui"
        private const val LOCALE_PREFERENCE = "notification_language"

        @Volatile
        private var running = false

        internal fun start(context: Context, protocol: VpnProtocol, status: VpnStatus, amnezia: Boolean = false) {
            dispatch(context, ACTION_START, protocol, status, amnezia)
        }

        internal fun update(context: Context, protocol: VpnProtocol?, status: VpnStatus,
                            reconnecting: Boolean = false, waitingForNetwork: Boolean = false,
                            stealth: Boolean = false, amnezia: Boolean = false) {
            ContextCompat.startForegroundService(context, Intent(context, VpnForegroundService::class.java)
                .setAction(ACTION_UPDATE).putExtra(EXTRA_PROTOCOL, protocol?.wireValue)
                .putExtra(EXTRA_STATUS, status.wireValue).putExtra("reconnecting", reconnecting)
                .putExtra("waiting_network", waitingForNetwork).putExtra(EXTRA_STEALTH, stealth)
                .putExtra(EXTRA_AMNEZIA, amnezia))
        }

        internal fun stop(context: Context) {
            context.stopService(Intent(context, VpnForegroundService::class.java))
        }

        internal fun setLocale(context: Context, languageCode: String?) {
            val valid = NativeLocalePolicy.canonicalTag(languageCode)
            if (languageCode != null && valid == null) throw VpnNativeException("invalid_arguments")
            context.getSharedPreferences(LOCALE_PREFERENCES, Context.MODE_PRIVATE)
                .edit { putString(LOCALE_PREFERENCE, valid) }
            VpnQuickTileService.requestUpdate(context)
            relocalize(context)
        }

        /** Draws this service's notification again, in the language it now has to show. */
        internal fun relocalize(context: Context) {
            if (running) {
                context.startService(Intent(context, VpnForegroundService::class.java).setAction(ACTION_RELOCALIZE))
            }
        }

        private fun dispatch(
            context: Context,
            action: String,
            protocol: VpnProtocol?,
            status: VpnStatus,
            amnezia: Boolean,
        ) {
            val intent = Intent(context, VpnForegroundService::class.java)
                .setAction(action)
                .putExtra(EXTRA_PROTOCOL, protocol?.wireValue)
                .putExtra(EXTRA_STATUS, status.wireValue)
                .putExtra(EXTRA_AMNEZIA, amnezia)
            context.startForegroundService(intent)
        }

        internal fun notificationFor(
            context: Context,
            protocol: VpnProtocol?,
            status: VpnStatus,
            reconnecting: Boolean = false,
            actionRequired: Boolean = false,
            waitingForNetwork: Boolean = false,
            stealth: Boolean = false,
            stealthStalled: Boolean = false,
            openApp: Boolean = false,
            amnezia: Boolean = false,
        ): Notification {
            val localized = localizedContext(context)
            ensureChannel(localized)
            val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pendingIntent = launchIntent?.let {
                PendingIntent.getActivity(
                    context,
                    0,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
            // The bridge decides what the traffic is (no unconfirmed stop, no lockdown: actionRequired)
            // and whether a start waits for a network; VpnNotificationText says it. stealthStalled comes
            // from the patched AAR's notification only: this service's own never carries a stealth tunnel.
            val words = VpnNotificationText.of(
                protocol, status, reconnecting, actionRequired, waitingForNetwork, stealth, stealthStalled, openApp, amnezia,
                stealthLabel = localized.getString(R.string.vpn_protocol_stealth),
            )
            // Added below them, never in their place: nobody but the user can end what UpdateNotes describes.
            val cut = (status == VpnStatus.CONNECTING || status == VpnStatus.ERROR) &&
                UpdateNotes.triedInVain && UpdateNotes.networkMaybeCut(context)
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_fuzevpn_notification)
                .setContentTitle(words.title(localized))
                .setContentText(words.text(localized))
                .setContentIntent(pendingIntent)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(status != VpnStatus.IDLE && status != VpnStatus.ERROR)
                .setShowWhen(false)
                .apply {
                    if (cut) {
                        setStyle(Notification.BigTextStyle()
                            .bigText(words.text(localized) + "\n" + localized.getString(R.string.vpn_network_cut_by_update)))
                    }
                    // Android 12+ holds back the notification of a foreground service that has just started,
                    // for about ten seconds, unless it asks to be shown at once: the user would see a tunnel
                    // come up with nothing in the shade (VM campaign of 13/12, A1).
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                    }
                }
                .build()
        }

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.vpn_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.vpn_notification_channel_description)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        internal fun localizedContext(context: Context): Context {
            val stored = context.getSharedPreferences(LOCALE_PREFERENCES, Context.MODE_PRIVATE)
                .getString(LOCALE_PREFERENCE, null)
            val systemLocales = context.resources.configuration.locales
            val language = NativeLocalePolicy.resolve(
                stored,
                (0 until systemLocales.size()).map { systemLocales[it].toLanguageTag() },
            )
            val configuration = Configuration(context.resources.configuration)
            configuration.setLocale(Locale.forLanguageTag(language))
            return context.createConfigurationContext(configuration)
        }
    }
}
