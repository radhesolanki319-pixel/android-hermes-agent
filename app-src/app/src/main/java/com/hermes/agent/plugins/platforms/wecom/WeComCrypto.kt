package com.hermes.agent.plugins.platforms.wecom

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// WeCom crypto — asal `plugins/platforms/wecom/wecom_crypto.py`
// (`WXBizMsgCrypt`) ka poora roop.
//
// AES-256-CBC, key = base64(encoding_aes_key + "=") (43-char key),
// IV = key ke pehle 16 bytes, PKCS7 32-byte blocks. Plaintext layout:
// 16 random bytes + 4-byte big-endian length + XML + receive_id.
// Signature = SHA1(sorted([token, timestamp, nonce, encrypt])) hex.

/** PKCS7 encode — asal `PKCS7Encoder` (block_size 32). */
fun wecomPkcs7Encode(data: ByteArray, blockSize: Int = 32): ByteArray {
    val pad = blockSize - (data.size % blockSize)
    val padding = ByteArray(pad) { pad.toByte() }
    return data + padding
}

/** PKCS7 decode — asal `PKCS7Encoder.decode`. */
fun wecomPkcs7Decode(data: ByteArray): ByteArray {
    if (data.isEmpty()) return data
    val pad = data.last().toInt()
    if (pad < 1 || pad > 32 || pad > data.size) return data
    return data.copyOfRange(0, data.size - pad)
}

/** SHA1 signature — asal `_sha1_signature`. */
fun wecomSha1Signature(token: String, timestamp: String, nonce: String, encrypt: String): String {
    val sorted = listOf(token, timestamp, nonce, encrypt).sorted()
    val joined = sorted.joinToString("")
    return MessageDigest.getInstance("SHA-1").digest(joined.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/** WeCom message crypt — asal `WXBizMsgCrypt`. */
class WeComMsgCrypt(
    private val token: String,
    encodingAesKey: String,
    private val receiveId: String
) {
    private val aesKey: ByteArray = Base64.getDecoder().decode(encodingAesKey + "=")
    private val iv: ByteArray = aesKey.copyOfRange(0, 16)

    init {
        require(aesKey.size == 32) { "encoding_aes_key must decode to 32 bytes" }
    }

    /** Asal `verify_url` — echostr decrypt. */
    fun verifyUrl(msgSignature: String, timestamp: String, nonce: String, echoStr: String): String? {
        val expected = wecomSha1Signature(token, timestamp, nonce, echoStr)
        if (expected != msgSignature) return null
        return decrypt(echoStr, msgSignature, timestamp, nonce)
    }

    /** Asal `decrypt` — signature pehle, phir AES, phir receive_id check. */
    fun decrypt(encrypt: String, msgSignature: String, timestamp: String, nonce: String): String? {
        val expected = wecomSha1Signature(token, timestamp, nonce, encrypt)
        if (expected != msgSignature) return null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
            val plain = wecomPkcs7Decode(cipher.doFinal(Base64.getDecoder().decode(encrypt)))
            if (plain.size < 20) return null
            val len = ByteBuffer.wrap(plain, 16, 4).int
            if (plain.size < 20 + len) return null
            val xml = String(plain, 20, len, Charsets.UTF_8)
            val trailing = String(plain, 20 + len, plain.size - 20 - len, Charsets.UTF_8)
            if (trailing != receiveId) return null
            xml
        } catch (e: Exception) {
            null
        }
    }

    /** Asal `encrypt` — XML envelope banata hai. */
    fun encrypt(xml: String, timestamp: String, nonce: String): String? {
        return try {
            val random = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val xmlBytes = xml.toByteArray(Charsets.UTF_8)
            val lenBytes = ByteBuffer.allocate(4).putInt(xmlBytes.size).array()
            val plain = wecomPkcs7Encode(random + lenBytes + xmlBytes + receiveId.toByteArray(Charsets.UTF_8))
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
            val encrypted = Base64.getEncoder().encodeToString(cipher.doFinal(plain))
            val signature = wecomSha1Signature(token, timestamp, nonce, encrypted)
            "<xml><Encrypt><![CDATA[$encrypted]]></Encrypt>" +
                "<MsgSignature><![CDATA[$signature]]></MsgSignature>" +
                "<TimeStamp>$timestamp</TimeStamp>" +
                "<Nonce><![CDATA[$nonce]]></Nonce></xml>"
        } catch (e: Exception) {
            null
        }
    }
}

/** 10-char alphanumeric nonce — asal encrypt nonce. */
fun wecomRandomNonce(): String {
    val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    val rnd = java.security.SecureRandom()
    return (1..10).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
}
