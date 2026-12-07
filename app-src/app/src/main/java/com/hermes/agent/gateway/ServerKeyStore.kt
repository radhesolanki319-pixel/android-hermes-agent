package com.hermes.agent.gateway

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom
import android.util.Base64

/**
 * Server key (API_SERVER_KEY) ka rakhwala — FINAL_PLAN §3b, Kadam 1.
 *
 * Asal roop: `gateway/platforms/api_server.py` me key env/config se aati thi
 * (`API_SERVER_KEY`), aur chhoti/placeholder key par server fatal error
 * lagata tha (notes/gateway §3). Naye app me key **config file se nahi,
 * Android Keystore se aayegi**:
 *
 * - Pehli baar: 32 random bytes ki key banti hai (SecureRandom), Keystore
 *   ki AES-256-GCM key se encrypt hokar private SharedPreferences me
 *   rakhi jati hai. Key ka plain roop code/file me kahin nahi likha jata.
 * - Agli baar: wahi key decrypt karke wapas milti hai — user ki key
 *   kabhi reset nahi hoti (user ka pakka niyam).
 * - Keystore ka data kharab ho jaye (ya key chhoti nikle) toh nayi key
 *   banti hai — server phir bhi khada hota hai, sirf purani key badal
 *   jati hai. Yeh ek baar ka haadsa hai, roz ka nahi.
 *
 * Encrypt/decrypt ka kaam `KeystoreCrypto` karta hai (Kadam 2 me provider
 * keys ke liye bhi wahi helper) — yaha sirf server key ki neeti hai.
 *
 * Koi nayi Gradle dependency nahi — sirf AndroidKeyStore +
 * SharedPreferences, jo minSdk 26 par seedha milte hain.
 */
interface ServerKeyVerifier {
    /** Client ne sahi Bearer key bheji ya nahi — galat/missing par false. */
    fun verify(provided: String?): Boolean

    /** Key pehle se bani ho yeh pakka karo (server chalu hone se pehle). */
    fun ensureKeyExists() {}
}

class ServerKeyStore(private val context: Context) : ServerKeyVerifier {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /** Wahi AES-256-GCM helper jo provider keys bhi istemal karte hain. */
    private val crypto = KeystoreCrypto(KEYSTORE_ALIAS)

    /**
     * Server ki key lao — pehli baar banao aur save karo, phir wahi wapas do.
     * Key 43 akshar ki hoti hai (32 bytes, Base64 URL-safe, bina padding).
     */
    @Synchronized
    fun getOrCreateKey(): String {
        readStoredKey()?.let { return it }
        val fresh = generateKey()
        storeKey(fresh)
        return fresh
    }

    /** Server chalu hone se pehle key bani hui ho — warna pehla client 401 payega. */
    override fun ensureKeyExists() {
        getOrCreateKey()
    }

    /**
     * Key badlo — sirf settings se, user ke bole par. Purani key turant
     * bekaar ho jati hai; nayi key wapas milti hai.
     */
    @Synchronized
    fun rotateKey(): String {
        val fresh = generateKey()
        storeKey(fresh)
        return fresh
    }

    /**
     * Constant-time jaanch: dono taraf SHA-256 karke `MessageDigest.isEqual`
     * se milao — seedha `==` timing se key ka andaza lagne deta.
     * Missing ya khaali key par turant false.
     */
    override fun verify(provided: String?): Boolean {
        if (provided.isNullOrEmpty()) return false
        val expected = readStoredKey() ?: return false
        val digest = MessageDigest.getInstance("SHA-256")
        val a = digest.digest(expected.encodeToByteArray())
        val b = digest.digest(provided.trim().encodeToByteArray())
        return MessageDigest.isEqual(a, b)
    }

    // ------------------------------------------------------------------
    // Andar ke hisse
    // ------------------------------------------------------------------

    private fun generateKey(): String {
        val bytes = ByteArray(KEY_BYTES)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /** Rakhi hui key padho — kharab/chhoti ho toh null (phir nayi banegi). */
    private fun readStoredKey(): String? {
        val ivB64 = prefs.getString(KEY_IV, null) ?: return null
        val cipherB64 = prefs.getString(KEY_CIPHERTEXT, null) ?: return null
        val plain = crypto.decrypt(ivB64, cipherB64) ?: return null
        return if (plain.length < MIN_KEY_LENGTH) null else plain
    }

    private fun storeKey(key: String) {
        val (ivB64, ctB64) = crypto.encrypt(key)
        prefs.edit()
            .putString(KEY_IV, ivB64)
            .putString(KEY_CIPHERTEXT, ctB64)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "hermes_server_key"
        private const val KEY_IV = "iv"
        private const val KEY_CIPHERTEXT = "ciphertext"
        private const val KEYSTORE_ALIAS = "hermes_api_server_key"
        private const val KEY_BYTES = 32
        /** Asal gateway ki tarah chhoti key mana hai — isse chhoti kabhi nahi. */
        private const val MIN_KEY_LENGTH = 32
    }
}
