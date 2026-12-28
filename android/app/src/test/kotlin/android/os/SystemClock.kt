package android.os

/** Takes the place of Android's class in the JVM tests, where every method of the platform throws. This machine never sleeps. */
object SystemClock {
    @JvmStatic fun elapsedRealtime(): Long = elapsedRealtimeNanos() / 1_000_000L
    @JvmStatic fun elapsedRealtimeNanos(): Long = System.nanoTime()
    @JvmStatic fun uptimeMillis(): Long = elapsedRealtime()
}
