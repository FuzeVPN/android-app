package com.fuzevpn.android

import android.app.Activity
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import java.lang.ref.WeakReference

/** One Flutter engine. Its listener and queued deliveries never follow an activity replacement. */
internal class VpnChannels(
    activity: Activity,
    messenger: BinaryMessenger,
    handler: MethodChannel.MethodCallHandler,
    private val initialEvent: () -> Pair<Long, Map<String, Any?>>,
) : EventChannel.StreamHandler {
    private val host = WeakReference(activity)
    val activity: Activity? get() = host.get()
    private val methods = MethodChannel(messenger, "com.fuzevpn/android_vpn").also { it.setMethodCallHandler(handler) }
    private val events = EventChannel(messenger, "com.fuzevpn/android_vpn/events").also { it.setStreamHandler(this) }
    private var sink: EventChannel.EventSink? = null
    private var delivered = 0L

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        if (activity == null) return
        val (sequence, snapshot) = initialEvent()
        delivered = sequence
        sink = events
        events.success(snapshot)
    }

    override fun onCancel(arguments: Any?) { sink = null }

    fun close() {
        host.clear()
        sink = null
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
    }

    fun deliver(sequence: Long, event: () -> Map<String, Any?>?) {
        try {
            activity?.runOnUiThread {
                val listener = sink ?: return@runOnUiThread
                if (sequence <= delivered) return@runOnUiThread
                val value = event() ?: return@runOnUiThread
                delivered = sequence
                listener.success(value)
            }
        } catch (_: RuntimeException) { /* Flutter reads getState on its next attach. */ }
    }
}
