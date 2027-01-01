package com.fuzevpn.android

import android.app.Activity
import com.google.android.play.core.review.ReviewInfo
import com.google.android.play.core.review.ReviewManagerFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * Google Play's own review card (In-App Review API). Play alone decides whether the card is
 * shown and never says what the user did. Both steps run on the main thread. The bridge
 * commits the reservation off that thread between obtaining the token and using it.
 */
internal object InAppReviewLauncher {
    suspend fun prepare(activity: Activity): (() -> Deferred<Unit>)? {
        val token = CompletableDeferred<ReviewInfo?>()
        val manager = try {
            ReviewManagerFactory.create(activity).also { manager ->
                manager.requestReviewFlow().addOnCompleteListener { request ->
                    token.complete(if (request.isSuccessful) request.result else null)
                }
            }
        } catch (_: RuntimeException) {
            return null
        }
        val info = token.await() ?: return null
        // Once launchReviewFlow has been invoked even an exception cannot prove the
        // card did not open. Let the bridge keep its reservation in that case.
        return {
            val done = CompletableDeferred<Unit>()
            manager.launchReviewFlow(activity, info).addOnCompleteListener { done.complete(Unit) }
            done
        }
    }
}
