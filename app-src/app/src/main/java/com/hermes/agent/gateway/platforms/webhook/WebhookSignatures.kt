package com.hermes.agent.gateway.platforms.webhook

import com.hermes.agent.plugins.platforms.constantTimeEquals
import com.hermes.agent.plugins.platforms.hmacSha256Hex
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Signature verification — asal `gateway/platforms/webhook.py`
// (`_validate_signature`, `_validate_svix_signature`,
// `_timestamp_fresh`, `_hex_hmac`, `_hmac_str_equal`) ka Android
// roop. Sab functions shuddh hain (koi network/state nahi) —
// fixture test isi file par chalta hai.
//
// Schemes (asal ke order me, pehla match jeetta hai):
//  1. Svix / Standard Webhooks (`svix-*` ya `webhook-*` headers)
//  2. Linear (`linear-signature`: body ka hex HMAC)
//  3. GitHub (`X-Hub-Signature-256`: `sha256=<hex>`)
//  4. GitLab (`X-Gitlab-Token`: plain token compare)
//  5. Generic V2 (`X-Webhook-Signature-V2`: `<ts>.<body>` ka HMAC,
//     `X-Webhook-Timestamp` LAZMI — bina timestamp ke V1 par
//     girna MANA hai, warna replay hota hai)
//  6. Generic V1 (`X-Webhook-Signature`: sirf body ka HMAC —
//     deprecated, replay-able; sirf warning ke saath accept)
// Koi signature header na ho → reject (secret set hai toh).
// `INSECURE_NO_AUTH` wale route par caller verify hi nahi karta.

/** Case-insensitive header lookup — asal `_header` helper. */
fun webhookHeader(headers: Map<String, String>, name: String): String {
    headers[name]?.let { return it }
    val lower = name.lowercase()
    for ((k, v) in headers) {
        if (k.lowercase() == lower) return v
    }
    return ""
}

/**
 * Asal `_timestamp_fresh` — integer timestamp replay window
 * (300s) ke andar ho toh true; parse na ho ya purana ho toh false.
 */
fun isWebhookTimestampFresh(raw: String, nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean {
    val ts = raw.trim().toLongOrNull() ?: return false
    val age = kotlin.math.abs(nowSeconds - ts)
    return age <= WEBHOOK_V2_REPLAY_WINDOW_SECONDS
}

/** Asal `_hex_hmac` — secret se body ka HMAC-SHA256 hex. */
fun webhookHexHmac(secret: String, data: ByteArray): String =
    hmacSha256Hex(secret.toByteArray(Charsets.UTF_8), data)

/** Timing-safe string compare — asal `_hmac_str_equal`. */
fun webhookHmacStrEqual(provided: String, expected: String): Boolean =
    constantTimeEquals(
        provided.toByteArray(Charsets.UTF_8),
        expected.toByteArray(Charsets.UTF_8)
    )

/**
 * Asal `_validate_svix_signature` — Svix-compatible: base64
 * HMAC-SHA256 of `"{id}.{timestamp}.{body}"`. Secret `whsec_`
 * prefix ke saath base64 key hota hai (khali/all-NUL key mana);
 * bina prefix ke raw secret chalta hai. Rotation ke liye
 * space-separated `v1,<base64>` entries me se koi ek match kare.
 */
fun validateSvixSignature(
    body: ByteArray,
    secret: String,
    msgId: String,
    timestamp: String,
    signatureHeader: String,
    nowSeconds: Long = System.currentTimeMillis() / 1000
): Boolean {
    if (msgId.isEmpty() || timestamp.isEmpty() || signatureHeader.isEmpty() || secret.isEmpty()) return false
    if (!isWebhookTimestampFresh(timestamp, nowSeconds)) return false
    val key: ByteArray = if (secret.startsWith("whsec_")) {
        val decoded = try {
            Base64.getDecoder().decode(secret.removePrefix("whsec_"))
        } catch (e: IllegalArgumentException) {
            return false
        }
        // "whsec_" akela `b""` deta hai — public HMAC key, blank
        // secret jaisa; NUL/whitespace-only key bhi mana (asal
        // `key.strip(b"\x00 \t\r\n\x0b\x0c")` check).
        val stripBytes = setOf<Byte>(0, 32, 9, 13, 10, 11, 12)
        if (decoded.all { it in stripBytes }) return false
        decoded
    } else {
        secret.toByteArray(Charsets.UTF_8)
    }
    val signedContent = msgId.toByteArray(Charsets.UTF_8) +
        ".".toByteArray(Charsets.UTF_8) +
        timestamp.toByteArray(Charsets.UTF_8) +
        ".".toByteArray(Charsets.UTF_8) + body
    // Asal `base64.b64encode(...)` — PADDING ke saath (PlatformCommon
    // ka `hmacSha256Base64` padding hata deta hai, LINE ke liye hai —
    // Svix ke liye woh galat hota).
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    val expected = Base64.getEncoder().encodeToString(mac.doFinal(signedContent))
    for (part in signatureHeader.split(" ")) {
        val version = part.substringBefore(",", "")
        val signature = part.substringAfter(",", "")
        if (part.contains(",") && version == "v1" && webhookHmacStrEqual(signature, expected)) return true
    }
    return false
}

/** Signature check ka natija — galti par wajah bhi. */
sealed class WebhookSignatureResult {
    /** HMAC sahi — aage badho. */
    data object Valid : WebhookSignatureResult()

    /** HMAC galat ya missing — 401. */
    data class Invalid(val reason: String) : WebhookSignatureResult()

    /** Legacy V1 use hua — valid, par caller ek baar warn kare. */
    data object ValidLegacyV1 : WebhookSignatureResult()
}

/**
 * Asal `_validate_signature` — header set dekh kar scheme chuno.
 * `routeName` sirf logging/warning ke liye (caller use kare).
 */
fun validateWebhookSignature(
    headers: Map<String, String>,
    body: ByteArray,
    secret: String,
    nowSeconds: Long = System.currentTimeMillis() / 1000
): WebhookSignatureResult {
    // Svix / AgentMail: `svix-*` headers hon toh wahi scheme.
    // Standard Webhooks (`webhook-*`) — sirf jab `webhook-signature`
    // ho (GitLab har delivery par webhook-id/timestamp bhejta hai,
    // signature sirf signing token set ho toh — legacy X-Gitlab-Token
    // install neeche wale raaste se validate hota rahe, #47451).
    val svixId = webhookHeader(headers, "svix-id")
    val svixTs = webhookHeader(headers, "svix-timestamp")
    val svixSig = webhookHeader(headers, "svix-signature")
    if (svixId.isNotEmpty() || svixTs.isNotEmpty() || svixSig.isNotEmpty()) {
        return if (validateSvixSignature(body, secret, svixId, svixTs, svixSig, nowSeconds)) {
            WebhookSignatureResult.Valid
        } else {
            WebhookSignatureResult.Invalid("svix signature mismatch")
        }
    }
    val webhookSig = webhookHeader(headers, "webhook-signature")
    if (webhookSig.isNotEmpty()) {
        val ok = validateSvixSignature(
            body, secret,
            webhookHeader(headers, "webhook-id"),
            webhookHeader(headers, "webhook-timestamp"),
            webhookSig, nowSeconds
        )
        return if (ok) WebhookSignatureResult.Valid
        else WebhookSignatureResult.Invalid("webhook signature mismatch")
    }
    // Linear: body ka hex HMAC (kisi bhi header case me).
    val linearSig = webhookHeader(headers, "linear-signature")
    if (linearSig.isNotEmpty()) {
        return if (webhookHmacStrEqual(linearSig, webhookHexHmac(secret, body))) {
            WebhookSignatureResult.Valid
        } else {
            WebhookSignatureResult.Invalid("linear signature mismatch")
        }
    }
    // GitHub: `sha256=<hex>`.
    val githubSig = headers["X-Hub-Signature-256"].orEmpty()
    if (githubSig.isNotEmpty()) {
        val expected = "sha256=" + webhookHexHmac(secret, body)
        return if (webhookHmacStrEqual(githubSig, expected)) {
            WebhookSignatureResult.Valid
        } else {
            WebhookSignatureResult.Invalid("github signature mismatch")
        }
    }
    // GitLab: plain token compare.
    val gitlabToken = headers["X-Gitlab-Token"].orEmpty()
    if (gitlabToken.isNotEmpty()) {
        return if (webhookHmacStrEqual(gitlabToken, secret)) {
            WebhookSignatureResult.Valid
        } else {
            WebhookSignatureResult.Invalid("gitlab token mismatch")
        }
    }
    // Generic V2 — header ho toh V2 par commit: bina timestamp ke
    // V1 par girna MANA hai (replay se bachta hai).
    val v2Sig = headers["X-Webhook-Signature-V2"].orEmpty()
    if (v2Sig.isNotEmpty()) {
        val v2Timestamp = headers["X-Webhook-Timestamp"].orEmpty()
        if (v2Timestamp.isEmpty()) {
            return WebhookSignatureResult.Invalid("V2 signature without timestamp")
        }
        if (!isWebhookTimestampFresh(v2Timestamp, nowSeconds)) {
            return WebhookSignatureResult.Invalid("V2 timestamp outside replay window")
        }
        val signed = v2Timestamp.toByteArray(Charsets.UTF_8) + ".".toByteArray(Charsets.UTF_8) + body
        return if (webhookHmacStrEqual(v2Sig, webhookHexHmac(secret, signed))) {
            WebhookSignatureResult.Valid
        } else {
            WebhookSignatureResult.Invalid("V2 signature mismatch")
        }
    }
    // Generic V1 (legacy, deprecated): sirf body ka HMAC.
    val genericSig = headers["X-Webhook-Signature"].orEmpty()
    if (genericSig.isNotEmpty()) {
        return if (webhookHmacStrEqual(genericSig, webhookHexHmac(secret, body))) {
            WebhookSignatureResult.ValidLegacyV1
        } else {
            WebhookSignatureResult.Invalid("V1 signature mismatch")
        }
    }
    return WebhookSignatureResult.Invalid("no signature header found")
}
