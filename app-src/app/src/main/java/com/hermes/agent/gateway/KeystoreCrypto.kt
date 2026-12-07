package com.hermes.agent.gateway

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore se AES-256-GCM encrypt/decrypt ka shared helper.
 *
 * Kadam 1 me yeh code `ServerKeyStore` ke andar tha; Kadam 2 me provider
 * keys ke liye bhi wahi tareeka chahiye tha, isiliye alag nikala gaya —
 * vyavhaar bilkul wahi hai, sirf alias alag-alag hota hai:
 * - server key: alias "hermes_api_server_key"
 * - provider keys: alias "hermes_provider_keys"
 *
 * Koi nayi dependency nahi — sirf AndroidKeyStore, minSdk 26 par seedha.
 */
class KeystoreCrypto(private val alias: String) {

    /** Plain text ko encrypt karke (iv, ciphertext) Base64 jodi wapas do. */
    fun encrypt(plain: String): Pair<String, String> {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val ciphertext = cipher.doFinal(plain.encodeToByteArray())
        val ivB64 = Base64.encodeToString(cipher.iv, Base64.DEFAULT)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.DEFAULT)
        return ivB64 to ctB64
    }

    /** Encrypt ki hui jodi ko wapas plain text me badlo — kharab ho toh null. */
    fun decrypt(ivB64: String, ciphertextB64: String): String? {
        return try {
            val iv = Base64.decode(ivB64, Base64.DEFAULT)
            val ciphertext = Base64.decode(ciphertextB64, Base64.DEFAULT)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            // Keystore ka data kharab / key invalid — caller nayi key banayega
            // ya key ko gayab manega; yaha exception bahar nahi jata.
            null
        }
    }

    /** Keystore wali AES key — na ho toh banao. */
    private fun keystoreKey(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE_TYPE).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_TYPE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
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
        private const val KEYSTORE_TYPE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}
