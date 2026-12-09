package android.util

/**
 * JVM oracle-test stub — sirf `agent/Middleware.kt` ke `Log.d` /
 * `Log.w` calls ke liye. App me asal android.util.Log chalta hai.
 */
object Log {
    fun d(tag: String, msg: String): Int = 0
    fun w(tag: String, msg: String): Int = 0
    fun w(tag: String, msg: String, tr: Throwable): Int = 0
    fun i(tag: String, msg: String): Int = 0
    fun e(tag: String, msg: String): Int = 0
    fun e(tag: String, msg: String, tr: Throwable): Int = 0
}
