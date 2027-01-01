package com.fuzevpn.android

import android.app.Activity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.android.HarnessMain

/** Distinguish requesting the Play token from actually starting the review flow. */
internal object InAppReviewLauncher {
    suspend fun prepare(@Suppress("UNUSED_PARAMETER") activity: Activity): (() -> Deferred<Unit>)? {
        check(HarnessMain.isCurrent)
        HarnessControl.reviewPreparations++
        if (!HarnessControl.reviewTokenAvailable) return null
        return {
            check(HarnessMain.isCurrent)
            HarnessControl.reviewLaunches++
            HarnessControl.onReviewFlow()
            CompletableDeferred(Unit)
        }
    }
}
