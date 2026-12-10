package android.content

import java.io.File

/** Test-only stub — sirf HermesConfig compile karne ke liye (kabhi chalta nahi). */
open class Context {
    companion object {
        const val MODE_PRIVATE: Int = 0
    }

    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        throw UnsupportedOperationException("test stub")

    open val filesDir: File get() = File(".")
}
