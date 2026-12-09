package com.hermes.agent.gateway.platforms.qqbot

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// AES-256-GCM — asal `gateway/platforms/qqbot/crypto.py` ka Android
// roop. Sirf onboarding (scan-to-configure) ke liye: server bot ka
// `client_secret` is key se encrypt karke deta hai; key sirf is
// phone par rehti hai, kabhi server ko wapas nahi jati.
// Python `cryptography` AESGCM ki jagah JVM ka `AES/GCM/NoPadding`
// hai — wire format ek hi hai: base64( IV(12) + ciphertext + tag(16) ).

/** Nayi 256-bit AES bind key banao (base64) — asal `generate_bind_key`. */
fun qqBotGenerateBindKey(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return Base64.getEncoder().encodeToString(bytes)
}

/**
 * `bot_encrypt_secret` (base64) ko UTF-8 string me badlo — asal
 * `decrypt_secret`. Format: base64( IV(12) + ciphertext + tag(16) ).
 * Galat key / kharab data par exception — caller pakde.
 */
fun qqBotDecryptSecret(encryptedBase64: String, keyBase64: String): String {
    val raw = Base64.getDecoder().decode(encryptedBase64.trim())
    require(raw.size > 12 + 16) { "QQBot encrypted secret bahut chhota hai" }
    val key = Base64.getDecoder().decode(keyBase64.trim())
    val iv = raw.copyOfRange(0, 12)
    val cipherText = raw.copyOfRange(12, raw.size)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    return String(cipher.doFinal(cipherText), Charsets.UTF_8)
}

/**
 * Test / round-trip ke liye encrypt — asal me nahi hai (server
 * encrypt karta hai). Yahi format `qqBotDecryptSecret` padhta hai.
 */
fun qqBotEncryptSecretForTest(plain: String, keyBase64: String): String {
    val key = Base64.getDecoder().decode(keyBase64.trim())
    val iv = ByteArray(12)
    SecureRandom().nextBytes(iv)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    val out = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    return Base64.getEncoder().encodeToString(iv + out)
}
