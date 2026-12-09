package android.content

/** Test stub — sirf oracle harness ke liye (asal Android Context ki jagah). */
open class Context {
    companion object {
        const val MODE_PRIVATE: Int = 0
    }

    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        FakeSharedPreferences()
}

interface SharedPreferences {
    fun getString(key: String, defValue: String?): String?
    fun edit(): Editor

    interface Editor {
        fun putString(key: String, value: String?): Editor
        fun apply()
    }
}

private class FakeSharedPreferences : SharedPreferences {
    private val map = HashMap<String, String>()

    override fun getString(key: String, defValue: String?): String? = map[key] ?: defValue

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            if (value == null) map.remove(key) else map[key] = value
            return this
        }

        override fun apply() {}
    }
}
