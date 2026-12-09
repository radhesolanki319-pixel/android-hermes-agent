package com.hermes.agent.plugins.platforms.telegram

import android.util.Log
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException

// Telegram network fallback — asal `telegram_network.py` ka Android roop.
//
// Asal me httpx transport Host + SNI `api.telegram.org` rakh kar TCP
// ko jaane-pehchane IPv4 literals par karta hai (blackholed IPv6 AAAA
// se bachta hai). Android/OkHttp par wahi kaam `Dns` se hota hai:
// OkHttp URL host se SNI banata hai, aur hamara Dns pehle fallback IP
// deta hai — Host header aur SNI dono `api.telegram.org` hi rehte hain.

/** Aakhri sahara IPv4 Bot API endpoints (149.154.160.0/20). */
val TELEGRAM_SEED_FALLBACK_IPS = listOf("149.154.166.110", "149.154.167.220")

/** DoH providers — asal jaisi (Google + Cloudflare DNS-JSON). */
private const val TELEGRAM_DOH_GOOGLE = "https://dns.google/resolve?name=api.telegram.org&type=A"
private const val TELEGRAM_DOH_CLOUDFLARE = "https://cloudflare-dns.com/dns-query?name=api.telegram.org&type=A"

/** IPv4 literal hi chalega — hostname kabhi nahi (asal `ipaddress.ip_address`). */
private val IPV4_LITERAL_RE = Regex("^([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})$")

/** IP wahi jo public, private/loopback/link-local nahi — asal `_normalize_fallback_ips`. */
fun normalizeTelegramFallbackIps(values: Iterable<String>): List<String> {
    val out = mutableListOf<String>()
    for (raw in values) {
        val value = raw.trim()
        if (value.isEmpty()) continue
        val match = IPV4_LITERAL_RE.matchEntire(value) ?: continue
        if (match.groupValues.drop(1).any { it.toIntOrNull()?.let { n -> n > 255 } == true }) continue
        val addr = runCatching { InetAddress.getByName(value) }.getOrNull() ?: continue
        if (addr.address.size != 4) continue
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress ||
            addr.isAnyLocalAddress || addr.isMulticastAddress
        ) continue
        val normalized = addr.hostAddress ?: continue
        if (normalized !in out) out.add(normalized)
    }
    return out
}

/** DoH se `api.telegram.org` ke A-record nikalo (4s cap, asal jaisi). */
fun discoverTelegramFallbackIps(http: okhttp3.OkHttpClient): List<String> {
    val found = mutableListOf<String>()
    for (url in listOf(TELEGRAM_DOH_GOOGLE, TELEGRAM_DOH_CLOUDFLARE)) {
        try {
            val request = okhttp3.Request.Builder()
                .url(url)
                .header("Accept", "application/dns-json")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use
                val body = response.body?.string().orEmpty()
                val root = runCatching { TelegramJson.parseToJsonElement(body) }
                    .getOrNull() as? kotlinx.serialization.json.JsonObject ?: return@use
                val answers = root["Answer"] as? kotlinx.serialization.json.JsonArray ?: return@use
                for (answer in answers) {
                    val obj = answer as? kotlinx.serialization.json.JsonObject ?: continue
                    val type = obj["type"]?.jsonPrimitive?.intOrNull ?: continue
                    if (type != 1) continue
                    val data = obj["data"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (data.isNotEmpty()) found.add(data)
                }
            }
        } catch (e: Exception) {
            Log.d("TelegramNetwork", "DoH $url fail: ${e.message}")
        }
        if (found.isNotEmpty()) break
    }
    val validated = normalizeTelegramFallbackIps(found)
    if (validated.isNotEmpty()) return validated
    Log.i("TelegramNetwork", "DoH se kuch nahi mila — seed fallback IPs use ho rahi hain")
    return TELEGRAM_SEED_FALLBACK_IPS
}

/**
 * OkHttp `Dns` — `api.telegram.org` ke liye pehle sticky IP, phir
 * fallback literals, aakhir me system resolver (asal `_attempt_order`).
 * SNI/Host URL host se hi banta hai, isliye TLS pehchan nahi tootti.
 */
class TelegramFallbackDns(
    private val fallbackIps: List<String> = TELEGRAM_SEED_FALLBACK_IPS
) : Dns {
    @Volatile private var stickyIp: String? = null
    private val normalizedFallbacks = normalizeTelegramFallbackIps(fallbackIps)

    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname != TELEGRAM_API_HOST) return Dns.SYSTEM.lookup(hostname)
        val order = mutableListOf<String>()
        stickyIp?.let { order.add(it) }
        order.addAll(normalizedFallbacks.filter { it !in order })
        for (ip in order) {
            val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: continue
            stickyIp = ip
            return listOf(addr)
        }
        // Sab fail — system resolver (dual-stack hostname aakhir me).
        return runCatching { Dns.SYSTEM.lookup(hostname) }.getOrElse {
            throw UnknownHostException("api.telegram.org resolve nahi hua: ${it.message}")
        }
    }

    /** Ek path fail ho toh sticky hatao — agli baar dobara chalega. */
    fun clearSticky() {
        stickyIp = null
    }
}
