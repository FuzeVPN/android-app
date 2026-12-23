package android.os

// Its presence also makes kotlinx.coroutines load
// kotlinx.coroutines.android.AndroidDispatcherFactory (see KotlinxMain.kt).
object Build {
    object VERSION { @JvmField var SDK_INT: Int = 34 }
    object VERSION_CODES {
        const val P = 28
        const val Q = 29
        const val R = 30
        const val S = 31
        const val TIRAMISU = 33
        const val UPSIDE_DOWN_CAKE = 34
    }
}

open class UserManager { @Volatile var unlocked = true; open val isUserUnlocked: Boolean get() = unlocked }

/** This process started long after the device. */
object Process { @JvmStatic fun getStartElapsedRealtime(): Long = 3_600_000L }

object SystemClock {
    /** Time the device spent in deep sleep: elapsedRealtime counts it, System.nanoTime does not. */
    @JvmStatic @Volatile var deepSleepNanos: Long = 0L
    /** Time passed beyond the real clock, as minutes spent away from the app (HarnessControl.reset clears it). */
    @Volatile var advancedMillis = 0L
    @JvmStatic fun elapsedRealtime(): Long = elapsedRealtimeNanos() / 1_000_000L
    @JvmStatic fun elapsedRealtimeNanos(): Long = System.nanoTime() + deepSleepNanos + advancedMillis * 1_000_000L
    /** Stops in deep sleep, as delay() does. */
    @JvmStatic fun uptimeMillis(): Long = System.nanoTime() / 1_000_000L + advancedMillis
}
