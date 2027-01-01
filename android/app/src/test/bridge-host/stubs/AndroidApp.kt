package android.app

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.android.HarnessMain

open class Activity : Context() {
    /** As Android: at once on the main thread (HarnessMain here), posted to it from another. */
    open fun runOnUiThread(action: Runnable) { if (HarnessMain.isCurrent) action.run() else HarnessMain.post(action) }
    /** Request codes of the permission dialogs this activity was asked to show. */
    val permissionRequests: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf())
    open fun requestPermissions(permissions: Array<String>, requestCode: Int) { permissionRequests += requestCode }
    /** Each activity started for a result, with the request code Android answers it under. */
    val resultRequests: MutableList<Pair<Intent, Int>> = java.util.Collections.synchronizedList(mutableListOf())
    open fun startActivityForResult(intent: Intent, requestCode: Int) {
        resultRequests += intent to requestCode
        startedActivities += intent
    }
    @Volatile var isFinishing = false
    @Volatile var isDestroyed = false
    companion object { const val RESULT_OK = -1; const val RESULT_CANCELED = 0 }
}

class PendingIntent private constructor(val intent: Intent, val requestCode: Int) {
    companion object {
        const val FLAG_UPDATE_CURRENT = 0x08000000
        const val FLAG_IMMUTABLE = 0x04000000
        @JvmStatic fun getActivity(context: Context, requestCode: Int, intent: Intent, flags: Int): PendingIntent =
            PendingIntent(intent, requestCode)
    }
}
