package com.fuzevpn.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns Android's pending dialogs and their request codes across activity replacements.
 * The bridge owns session admission and tunnel publications. Only [permissionPending]
 * is queried off the main thread. A queued read captures a generation, never an Activity.
 */
internal class VpnActivityRequests(
    private val appContext: Context,
    private val operationScope: CoroutineScope,
    private val sessionLifecycle: SessionLifecycle,
    private val currentActivity: () -> Activity?,
    private val messageCode: (Throwable, String) -> String,
) {
    private var activityRevision = 0L
    private var consentRevision = 0L
    private var nextVpnPermissionRequestCode = VPN_PERMISSION_REQUEST_CODE_START
    private var nextDiagnosticExportRequestCode = DIAGNOSTIC_EXPORT_REQUEST_CODE_START
    private var pendingDiagnosticExport: PendingDiagnosticExport? = null
    private var notificationPermissionPending = false

    @Volatile private var dialog: Dialog? = null
    val permissionPending: Boolean get() = dialog != null

    private class Dialog(val code: Int, val request: VpnPermissionRequest, @Volatile var disclosed: Boolean)

    private enum class ConsentStep(val failure: String) {
        READ("secure_storage_read_failed"),
        COMMIT("secure_storage_write_failed"),
    }

    /** One export awaiting its document picker, with the request code that picker answers. */
    private class PendingDiagnosticExport(val export: DiagnosticExport<MethodChannel.Result>, val requestCode: Int)

    private fun takeDialog() = dialog.also { dialog = null }

    /** Invalidate queued commands even when no dialog is currently visible. */
    fun withdrawVpnPermission(): (() -> Unit)? {
        consentRevision++
        val request = takeDialog()?.request ?: return null
        request.leaveVpnAuthorizing(stopping = true)
        request.result.notifyEnded("session_operation_cancelled")
        return { request.leaveVpnAuthorizing() }
    }

    fun revokeDisclosure() {
        dialog?.disclosed = false
    }

    /** Release all ownership before replying to the old Flutter engine. */
    fun abandonActivityRequests() {
        activityRevision++
        val request = takeDialog()?.request
        notificationPermissionPending = false
        val export = abandonDiagnosticExport()
        request?.let {
            it.result.notifyEnded("activity_destroyed")
            it.leaveVpnAuthorizing()
        }
        export?.notifyEnded("activity_destroyed")
    }

    private fun abandonDiagnosticExport(): MethodChannel.Result? =
        pendingDiagnosticExport?.export?.abandon().also { pendingDiagnosticExport = null }

    private fun MethodChannel.Result.notifyEnded(code: String) {
        // The channel may be detached. Its failure must not retain other pending requests.
        runCatching { error(code, code, null) }
    }

    fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
        onConsent: (VpnPermissionRequest, Boolean) -> Unit,
    ): Boolean {
        if (requestCode in DIAGNOSTIC_EXPORT_REQUEST_CODE_START..DIAGNOSTIC_EXPORT_REQUEST_CODE_END) {
            if (requestCode == pendingDiagnosticExport?.requestCode) finishDiagnosticExport(resultCode, data)
            return true
        }
        if (requestCode !in VPN_PERMISSION_REQUEST_CODE_START..VPN_PERMISSION_REQUEST_CODE_END) return false
        val asked = dialog?.takeIf { it.code == requestCode } ?: return true
        dialog = null
        onConsent(asked.request, asked.disclosed && resultCode == Activity.RESULT_OK)
        return true
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray, denied: () -> Unit): Boolean {
        if (requestCode != NOTIFICATION_PERMISSION_REQUEST_CODE) return false
        notificationPermissionPending = false
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) denied()
        return true
    }

    /**
     * The same owner follows the read, optional dialog and durable write. A stop supersedes all
     * three. A host replacement prevents a new dialog but preserves an already admitted answer.
     */
    inner class VpnPermissionRequest(val result: MethodChannel.Result, val ticket: Long) {
        private val activity = activityRevision
        private val withdrawal = consentRevision
        private var restore: ((Boolean) -> Unit)? = null

        fun leaveVpnAuthorizing(stopping: Boolean = false) { restore?.invoke(stopping) }

        /** Storage runs on IO. Only the main thread advances the command or answers Flutter. */
        private fun runStep(stage: ConsentStep, work: () -> Boolean, proceed: (Boolean) -> String?) {
            operationScope.launch {
                val answer = runCatching {
                    if (stage == ConsentStep.COMMIT) sessionLifecycle.check(ticket)
                    work()
                }
                withContext(Dispatchers.Main) {
                    val failure = try {
                        proceed(answer.getOrThrow())
                    } catch (error: Throwable) {
                        leaveVpnAuthorizing()
                        messageCode(error, stage.failure)
                    }
                    // A detached channel rejecting a reply must never receive a second reply.
                    if (failure != null) result.error(failure, failure, null)
                    else if (stage == ConsentStep.COMMIT) result.success(answer.getOrThrow())
                }
            }
        }

        fun requestVpnPermission(readDisclosure: () -> Boolean, begin: (Boolean) -> String?) =
            runStep(ConsentStep.READ, readDisclosure) { accepted ->
                when {
                    withdrawal != consentRevision -> "session_operation_cancelled"
                    activity != activityRevision -> "activity_destroyed"
                    !sessionLifecycle.isCurrent(ticket) -> "session_operation_cancelled"
                    permissionPending -> "permission_request_in_progress"
                    else -> begin(accepted)
                }
            }

        fun showVpnPermission(intent: Intent, disclosed: Boolean, leave: (Boolean) -> Unit): Boolean {
            val code = nextVpnPermissionRequestCode
            nextVpnPermissionRequestCode = if (code == VPN_PERMISSION_REQUEST_CODE_END) VPN_PERMISSION_REQUEST_CODE_START
                else code + 1
            restore = leave
            dialog = Dialog(code, this, disclosed)
            return try {
                val host = currentActivity() ?: throw IllegalStateException("activity_not_available")
                host.startActivityForResult(intent, code)
                true
            } catch (_: Exception) {
                dialog = null
                false
            }
        }

        fun completeVpnPermission(decide: () -> Boolean, publish: (Boolean) -> Unit) =
            runStep(ConsentStep.COMMIT, decide) { granted ->
                when {
                    withdrawal != consentRevision || !sessionLifecycle.isCurrent(ticket) -> {
                        leaveVpnAuthorizing(stopping = true)
                        return@runStep "session_operation_cancelled"
                    }
                    activity != activityRevision -> leaveVpnAuthorizing()
                    else -> {
                        if (granted) requestNotificationPermissionIfNeeded()
                        publish(granted)
                    }
                }
                null
            }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED ||
            notificationPermissionPending
        ) return
        val host = currentActivity() ?: return
        notificationPermissionPending = true
        try {
            host.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION_REQUEST_CODE)
        } catch (failure: RuntimeException) {
            notificationPermissionPending = false
            throw failure
        }
    }

    fun exportDiagnosticReport(call: MethodCall, result: MethodChannel.Result) {
        if (pendingDiagnosticExport != null) {
            result.error("diagnostic_export_in_progress", "diagnostic_export_in_progress", null)
            return
        }
        try {
            val host = currentActivity() ?: throw VpnNativeException("activity_destroyed")
            if (nextDiagnosticExportRequestCode > DIAGNOSTIC_EXPORT_REQUEST_CODE_END) {
                throw VpnNativeException("diagnostic_export_failed")
            }
            val json = (call.arguments as? Map<*, *>)?.get("json") as? String
                ?: throw VpnNativeException("diagnostic_export_invalid")
            val export = DiagnosticExport(DiagnosticExport.payload(json), result)
            val requestCode = nextDiagnosticExportRequestCode++
            pendingDiagnosticExport = PendingDiagnosticExport(export, requestCode)
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "fuzevpn-diagnostic.json")
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            host.startActivityForResult(intent, requestCode)
        } catch (error: Exception) {
            pendingDiagnosticExport?.export?.abandon()
            pendingDiagnosticExport = null
            val code = messageCode(error, "diagnostic_export_failed")
            result.error(code, code, null)
        }
    }

    private fun finishDiagnosticExport(resultCode: Int, data: Intent?) {
        val export = pendingDiagnosticExport?.export ?: return
        if (export.writing) return
        if (resultCode != Activity.RESULT_OK) {
            pendingDiagnosticExport = null
            export.abandon()?.success(false)
            return
        }
        val uri = data?.data
        if (uri?.scheme != "content") {
            pendingDiagnosticExport = null
            export.abandon()?.error("diagnostic_export_failed", "diagnostic_export_failed", null)
            return
        }
        if (!export.beginWrite()) return
        operationScope.launch {
            val succeeded = try {
                appContext.contentResolver.openOutputStream(uri, "wt")?.use { it.write(export.bytes) }
                    ?: throw IllegalStateException()
                true
            } catch (_: Exception) { false }
            finally { export.erase() }
            withContext(Dispatchers.Main) {
                if (pendingDiagnosticExport?.export === export) pendingDiagnosticExport = null
                export.takeRecipient()?.let { result ->
                    if (succeeded) result.success(true)
                    else result.error("diagnostic_export_failed", "diagnostic_export_failed", null)
                }
            }
        }
    }

    private companion object {
        // One code per consent dialog: the answer of an abandoned one never ends the request that follows it.
        const val VPN_PERMISSION_REQUEST_CODE_START = 10_000
        const val VPN_PERMISSION_REQUEST_CODE_END = 19_999
        const val NOTIFICATION_PERMISSION_REQUEST_CODE = 9812
        const val DIAGNOSTIC_EXPORT_REQUEST_CODE_START = 20_000
        const val DIAGNOSTIC_EXPORT_REQUEST_CODE_END = 65_535
    }
}
