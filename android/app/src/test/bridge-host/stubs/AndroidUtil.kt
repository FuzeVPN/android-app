package android.util

import java.util.concurrent.CopyOnWriteArrayList

object Log {
    /** The information messages, which a proof on a device reads. */
    val infos: MutableList<String> = CopyOnWriteArrayList()
    @JvmStatic fun d(tag: String, msg: String): Int = 0
    @JvmStatic fun i(tag: String, msg: String): Int { infos += msg; return 0 }
    @JvmStatic fun w(tag: String, msg: String): Int = 0
    @JvmStatic fun w(tag: String, msg: String, error: Throwable?): Int = 0
    @JvmStatic fun e(tag: String, msg: String): Int = 0
    @JvmStatic fun e(tag: String, msg: String, error: Throwable?): Int = 0
}
