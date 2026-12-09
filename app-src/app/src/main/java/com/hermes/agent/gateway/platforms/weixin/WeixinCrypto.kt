package com.hermes.agent.gateway.platforms.weixin

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

// Weixin media crypto — asal `weixin.py` ke `_pkcs7_pad`,
// `_aes128_ecb_encrypt` / `_aes128_ecb_decrypt` aur `_parse_aes_key`
// ka Android roop.
//
// Media CDN par ciphertext ke roop me jata hai: plaintext ko
// PKCS#7 pad karke AES-128-ECB se encrypt karo; wapas aane par
// decrypt karke padding hatao. Key 16 random bytes hoti hai;
// API ko key base64(hex_string) ke roop me di jati hai, base64
// (raw_bytes) NAHI — warna image grey box ban jati hai (asal
// `_send_file` wali tippani).

/** PKCS#7 pad — asal `_pkcs7_pad` (block 16). */
fun weixinPkcs7Pad(data: ByteArray, blockSize: Int = 16): ByteArray {
    val padLen = blockSize - (data.size % blockSize)
    return data + ByteArray(padLen) { padLen.toByte() }
}

/** PKCS#7 unpad — padding sahi ho toh hatao, warna raw wapas (asal `_aes128_ecb_decrypt`). */
fun weixinPkcs7Unpad(padded: ByteArray): ByteArray {
    if (padded.isEmpty()) return padded
    val padLen = padded.last().toInt() and 0xFF
    if (padLen in 1..16 && padLen <= padded.size &&
        padded.takeLast(padLen).all { (it.toInt() and 0xFF) == padLen }
    ) {
        return padded.copyOfRange(0, padded.size - padLen)
    }
    return padded
}

/** AES-128-ECB encrypt — asal `_aes128_ecb_encrypt`. */
fun weixinAes128EcbEncrypt(plaintext: ByteArray, key: ByteArray): ByteArray {
    require(key.size == 16) { "AES-128 key must be 16 bytes" }
    val cipher = Cipher.getInstance("AES/ECB/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    return cipher.doFinal(weixinPkcs7Pad(plaintext))
}

/** AES-128-ECB decrypt — asal `_aes128_ecb_decrypt`. */
fun weixinAes128EcbDecrypt(ciphertext: ByteArray, key: ByteArray): ByteArray {
    require(key.size == 16) { "AES-128 key must be 16 bytes" }
    val cipher = Cipher.getInstance("AES/ECB/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
    return weixinPkcs7Unpad(cipher.doFinal(ciphertext))
}

/**
 * Asal `_parse_aes_key`: base64 decode karo; 16 bytes mile toh wahi
 * key; 32 bytes mile aur woh hex string ho toh hex decode karo;
 * warna galti (asal `ValueError`).
 */
fun weixinParseAesKey(aesKeyB64: String): ByteArray {
    val decoded = Base64.getDecoder().decode(aesKeyB64)
    if (decoded.size == 16) return decoded
    if (decoded.size == 32) {
        val text = String(decoded, Charsets.US_ASCII)
        if (text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
    }
    throw IllegalArgumentException("unexpected aes_key format (${decoded.size} decoded bytes)")
}

/**
 * Asal `_send_file`: API ko key base64(hex_string) ke roop me
 * chahiye — `base64.b64encode(aes_key.hex().encode("ascii"))`.
 */
fun weixinAesKeyForApi(aesKey: ByteArray): String {
    val hex = aesKey.joinToString("") { "%02x".format(it) }
    return Base64.getEncoder().encodeToString(hex.toByteArray(Charsets.US_ASCII))
}

/** `image_item` ke saath aane wala raw hex `aeskey` → base64 key (asal `_download_media`). */
fun weixinHexAesKeyToB64(hexKey: String): String {
    val bytes = hexKey.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    return Base64.getEncoder().encodeToString(bytes)
}
