package com.hermes.agent.gateway

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
        return try {
            val iv = Base64.decode(ivB64, Base64.DEFAULT)
            val ciphertext = Base64.decode(cipherB64, Base64.DEFAULT)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            if (plain.length < MIN_KEY_LENGTH) null else plain
        } catch (e: Exception) {
            // Keystore ka data kharab / key invalid — null, caller nayi banayega.
            null
        }
    }

    private fun storeKey(key: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val ciphertext = cipher.doFinal(key.encodeToByteArray())
        prefs.edit()
            .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.DEFAULT))
            .putString(KEY_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.DEFAULT))
            .apply()
    }

    /** Keystore wali AES key — na ho toh banao. */
    private fun keystoreKey(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE_TYPE).apply { load(null) }
        (store.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_TYPE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "hermes_server_key"
        private const val KEY_IV = "iv"
        private const val KEY_CIPHERTEXT = "ciphertext"
        private const val KEYSTORE_TYPE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "hermes_api_server_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val KEY_BYTES = 32
        /** Asal gateway ki tarah chhoti key mana hai — isse chhoti kabhi nahi. */
        private const val MIN_KEY_LENGTH = 32
    }
}
