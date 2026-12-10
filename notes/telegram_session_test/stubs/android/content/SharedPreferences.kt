package android.content

/** Test-only stub — sirf HermesConfig compile karne ke liye (kabhi chalta nahi). */
interface SharedPreferences {
    fun getString(key: String, defValue: String?): String?
    fun edit(): Editor

    interface Editor {
        fun putString(key: String, value: String?): Editor
        fun apply()
    }
}
