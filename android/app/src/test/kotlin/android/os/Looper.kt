package android.os

/** Takes the place of Android's class in the JVM tests, where every method of the platform throws: no thread is the main one. */
class Looper private constructor(val thread: Thread) {
    companion object {
        @JvmStatic fun getMainLooper(): Looper? = null
    }
}
