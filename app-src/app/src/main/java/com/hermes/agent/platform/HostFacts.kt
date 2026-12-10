package com.hermes.agent.platform

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Machine ke tathya (host facts) — §16 `hermes_platform/` ka Android roop.
 *
 * Asal roop: `hermes_platform/host/facts.py` + `host/runtime.py` +
 * `host/products.py`. Waha tathya cached hote hain, koi environment
 * variable input nahi lete aur koi subprocess nahi chalate — sirf OS ke
 * diye hue hardware sroton se padhte hain. Yaha wahi usool hai: saare
 * kachche observations HostFactsProvider seam se aate hain (asal
 * Android wala neeche hai, fixtures me nakli provider lagta hai) aur
 * HostFacts unhe ek baar gin kar cache kar leta hai.
 *
 * Android roop ki imaandari: yeh app khud Android hai, isliye
 * `os_family` hamesha "android" hai. CPU model ke liye pehle
 * `/proc/cpuinfo` wali asal tark chalti hai, phir `Build.SOC_MODEL`,
 * phir `Build.HARDWARE` — jo na mile woh khaali rehta hai, kuch
 * ghada nahi jata.
 */

// ---------------------------------------------------------------------------
// Shudh tark (asal Python functions ke seedhe port — fixtures inhi par chalte hain)
// ---------------------------------------------------------------------------

private val ARCH_NAMES = mapOf(
    "amd64" to "amd64", "x86_64" to "amd64", "x64" to "amd64",
    "arm64" to "arm64", "aarch64" to "arm64",
    "x86" to "x86", "i386" to "x86", "i686" to "x86",
)

/** Asal `normalize_arch` — kachcha naam canonical naam me badlo. */
fun normalizeArch(raw: String?): String =
    ARCH_NAMES[(raw ?: "").trim().lowercase()] ?: "unknown"

/**
 * Asal `parse_cpuinfo` — pehle "model name", phir "Hardware" line;
 * kuch na mile toh device-tree model (null bytes hata kar, underscore
 * ko space bana kar).
 */
fun parseCpuinfo(text: String, deviceTreeModel: String = ""): String {
    for (key in listOf("model name", "Hardware")) {
        for (line in text.lineSequence()) {
            if (line.lowercase().startsWith(key.lowercase()) && ":" in line) {
                return line.substringAfter(":").trim()
            }
        }
    }
    return deviceTreeModel.replace("\u0000", "").replace("_", " ").trim()
}

/** Asal cpu_vendor ki tark — cpuinfo ki "vendor_id" line, warna khaali. */
fun parseCpuVendor(text: String): String {
    for (line in text.lineSequence()) {
        if (line.lowercase().startsWith("vendor_id") && ":" in line) {
            return line.substringAfter(":").trim()
        }
    }
    return ""
}

/** Asal `parse_meminfo_total` — "MemTotal:" kB se bytes; na mile toh null. */
fun parseMeminfoTotal(text: String): Long? {
    for (line in text.lineSequence()) {
        if (line.startsWith("MemTotal:")) {
            val fields = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (fields.size >= 2 && fields[1].all { it.isDigit() }) {
                return fields[1].toLong() * 1024L
            }
        }
    }
    return null
}

// PCI vendor ids — asal table jaisi hi; discrete vendor integrated par jeet-ta hai.
private val GPU_PCI_VENDORS = mapOf("10de" to "nvidia", "1002" to "amd", "8086" to "intel")
private val GPU_PRIORITY = listOf("nvidia", "amd", "intel")

/**
 * Asal `classify_gpu_vendors` — sabse upar wali priority ka GPU class.
 * Devices dikhe par ek bhi vendor id padhi na gayi ho toh "unknown";
 * koi jaana vendor na mile toh "none".
 */
fun classifyGpuVendors(vendorIds: List<String>): String {
    if (vendorIds.isNotEmpty() && vendorIds.none { it.isNotBlank() }) {
        return "unknown"
    }
    val found = vendorIds.mapNotNull {
        GPU_PCI_VENDORS[it.trim().lowercase().removePrefix("0x")]
    }.toSet()
    return GPU_PRIORITY.firstOrNull { it in found } ?: "none"
}

/**
 * Android roop ka GPU class — phone me PCI nahi hota, isliye OpenGL
 * renderer string se pehchante hain. Renderer hi na mile toh
 * "unknown" (asal bhav wahi hai: naapi nahi gayi cheez ka daava nahi).
 * Phone ke GPU (Adreno/Mali/PowerVR) apne asal naam se aate hain;
 * setup-facts wala upbhokta sirf "nvidia" aur "unknown" ko khaas
 * taur par dekhta hai, baaki naam jaise hain waise jate hain.
 */
fun classifyGpuRenderer(renderer: String?): String {
    val r = (renderer ?: "").trim().lowercase()
    if (r.isEmpty()) return "unknown"
    return when {
        "nvidia" in r -> "nvidia"
        "adreno" in r -> "adreno"
        "mali" in r -> "mali"
        "powervr" in r || "imagination" in r -> "powervr"
        "apple" in r -> "apple_silicon"
        "xclipse" in r || "amd" in r || "radeon" in r -> "amd"
        "intel" in r -> "intel"
        else -> "unknown"
    }
}

private val NVIDIA_SOC_MODEL_MARKERS = listOf("N1X", "SPARK")

/** Asal `products.looks_like_nvidia_arm_soc` — tathyon se NVIDIA ARM SoC pehchan. */
fun looksLikeNvidiaArmSoc(nativeArch: String, cpuModel: String, cpuVendor: String): Boolean {
    if (nativeArch != "arm64") return false
    val model = cpuModel.uppercase()
    val vendorMatch = "NVIDIA" in model || cpuVendor.trim().uppercase() == "NVIDIA"
    return vendorMatch && NVIDIA_SOC_MODEL_MARKERS.any { it in model }
}

private val SPARK_MODEL_RE = Regex("\\b(dgx|spark|gb10)\\b", RegexOption.IGNORE_CASE)

/**
 * Asal `_is_spark` ki Android tark. Asal signature me gpu bhi hai,
 * par woh sirf win32/RTX wali shaakha me kaam aata hai jo phone par
 * ho hi nahi sakti — isliye yaha woh parameter hi nahi rakha.
 */
fun isSparkMachine(nativeArch: String, cpuModel: String, cpuVendor: String): Boolean {
    return looksLikeNvidiaArmSoc(nativeArch, cpuModel, cpuVendor) ||
        SPARK_MODEL_RE.containsMatchIn(cpuModel.replace("_", " "))
}

// ---------------------------------------------------------------------------
// Provider seam — kachche observations (asal Android / nakli fixture)
// ---------------------------------------------------------------------------

/**
 * Host tathyon ke kachche srot. Har function sirf OS se padhta hai —
 * koi env var, koi subprocess nahi (asal hermes_platform ka usool).
 * Jo cheez na mil sake woh khaali ya null aati hai.
 */
interface HostFactsProvider {
    /** Process ki architecture (JVM ka `os.arch`). */
    fun rawOsArch(): String

    /** Device ki pehli (sabse pasandeeda) ABI, jaise "arm64-v8a". */
    fun primaryAbi(): String

    /** SoC ka model naam (API 31+ par `Build.SOC_MODEL`), warna khaali. */
    fun socModel(): String

    /** Hardware naam (`Build.HARDWARE`), warna khaali. */
    fun hardware(): String

    /** OS release string, jaise "14". */
    fun osRelease(): String

    /** `/proc/cpuinfo` ka text; na padha jaye toh khaali. */
    fun cpuinfoText(): String

    /** `/proc/device-tree/model` ka text; na ho toh khaali. */
    fun deviceTreeModel(): String

    /** `/proc/meminfo` ka text; na padha jaye toh khaali. */
    fun meminfoText(): String

    /** Kul physical RAM bytes me; na mile toh null. */
    fun ramTotalBytes(): Long?

    /** OpenGL renderer string; is layer par GL context nahi, isliye aam taur par null. */
    fun gpuRenderer(): String?
}

/** Asal Android provider — `Build`, `ActivityManager` aur `/proc` se seedha. */
class AndroidHostFactsProvider(context: Context) : HostFactsProvider {
    private val appContext: Context = context.applicationContext

    override fun rawOsArch(): String = System.getProperty("os.arch") ?: ""

    override fun primaryAbi(): String = Build.SUPPORTED_ABIS.firstOrNull() ?: ""

    override fun socModel(): String =
        if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""

    override fun hardware(): String = Build.HARDWARE ?: ""

    override fun osRelease(): String = Build.VERSION.RELEASE ?: ""

    override fun cpuinfoText(): String = readTextLimited("/proc/cpuinfo", 65536)

    override fun deviceTreeModel(): String = readTextLimited("/proc/device-tree/model", 512)

    override fun meminfoText(): String = readTextLimited("/proc/meminfo", 4096)

    override fun ramTotalBytes(): Long? = try {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        info.totalMem.takeIf { it > 0 }
    } catch (e: Exception) {
        null
    }

    override fun gpuRenderer(): String? = null

    private fun readTextLimited(path: String, limit: Int): String = try {
        val file = File(path)
        if (!file.isFile) {
            ""
        } else {
            file.inputStream().use { input ->
                val buffer = ByteArray(limit)
                val read = input.read(buffer)
                if (read <= 0) "" else String(buffer, 0, read, Charsets.UTF_8)
            }
        }
    } catch (e: Exception) {
        ""
    }
}

// ---------------------------------------------------------------------------
// HostFacts — cached tathya (asal functools.cache wala bhav)
// ---------------------------------------------------------------------------

/**
 * Is machine ke tathya, ek baar gin kar cache kiye hue.
 * clearCaches ke baad dobara gine jate hain (asal `clear_caches`).
 */
class HostFacts(private val provider: HostFactsProvider) {

    private var cachedProcessArch: String? = null
    private var cachedNativeArch: String? = null
    private var cachedCpuModel: String? = null
    private var cachedCpuVendor: String? = null
    private var cachedRamTotal: Long? = null
    private var ramComputed = false
    private var cachedGpuClass: String? = null

    /** Asal `os_family` — yeh app khud Android hai, isliye hamesha "android". */
    fun osFamily(): String = "android"

    /** OS release, jaise "14" (setup facts ke `os_release` ke liye). */
    fun osRelease(): String = provider.osRelease()

    /** Asal `process_arch` — is process ki architecture. */
    @Synchronized
    fun processArch(): String =
        cachedProcessArch ?: normalizeArch(provider.rawOsArch()).also { cachedProcessArch = it }

    /**
     * Asal `native_arch` — machine ki asal architecture. Android par
     * WOW64/Rosetta jaisi emulation layer nahi hoti, isliye device ki
     * pehli ABI hi native hai; woh "unknown" ho toh process arch.
     */
    @Synchronized
    fun nativeArch(): String = cachedNativeArch ?: run {
        val fromAbi = normalizeArch(provider.primaryAbi())
        val value = if (fromAbi != "unknown") fromAbi else processArch()
        cachedNativeArch = value
        value
    }

    /**
     * Asal `cpu_model` — pehle cpuinfo/device-tree wali tark, phir
     * Android ke SoC naam, phir hardware naam. Kuch na mile toh khaali.
     */
    @Synchronized
    fun cpuModel(): String = cachedCpuModel ?: run {
        val fromCpuinfo = parseCpuinfo(provider.cpuinfoText(), provider.deviceTreeModel())
        val value = when {
            fromCpuinfo.isNotEmpty() -> fromCpuinfo
            provider.socModel().trim().isNotEmpty() -> provider.socModel().trim()
            else -> provider.hardware().trim()
        }
        cachedCpuModel = value
        value
    }

    /** Asal `cpu_vendor` — ARM phone par aam taur par khaali (koi vendor_id nahi hoti). */
    @Synchronized
    fun cpuVendor(): String =
        cachedCpuVendor ?: parseCpuVendor(provider.cpuinfoText()).also { cachedCpuVendor = it }

    /** Asal `ram_total_bytes` — ActivityManager se, warna meminfo se; na mile toh null. */
    @Synchronized
    fun ramTotalBytes(): Long? {
        if (!ramComputed) {
            cachedRamTotal = provider.ramTotalBytes() ?: parseMeminfoTotal(provider.meminfoText())
            ramComputed = true
        }
        return cachedRamTotal
    }

    /** Asal `gpu_class` — Android roop me renderer string se (dekho classifyGpuRenderer). */
    @Synchronized
    fun gpuClass(): String =
        cachedGpuClass ?: classifyGpuRenderer(provider.gpuRenderer()).also { cachedGpuClass = it }

    /** Asal `interactive_session` — app user ke saamne chal sakti hai, isliye true. */
    fun interactiveSession(): Boolean = true

    /** Asal `clear_caches` — saare cached tathya saaf. */
    @Synchronized
    fun clearCaches() {
        cachedProcessArch = null
        cachedNativeArch = null
        cachedCpuModel = null
        cachedCpuVendor = null
        cachedRamTotal = null
        ramComputed = false
        cachedGpuClass = null
    }

    /**
     * `agent/initiate_setup_facts.py` ke `facts()` wale machine block ka
     * Android roop — wahi keys, wahi usool: jo naapa nahi gaya woh key
     * aati hi nahi (null ya khaali value wali keys hat jati hain).
     * Ek jaan-boojh kar badlaav: `machine_kind` yaha "phone" hai —
     * asal code android ko "computer" kehta, par yeh device asal me
     * phone hai aur app ka apna prompt bhi yahi kehta hai.
     */
    fun setupFactsJson(localeTag: String): JsonObject {
        val gpu = gpuClass()
        val ram = ramTotalBytes()
        val spark = isSparkMachine(nativeArch(), cpuModel(), cpuVendor())
        val machine = buildJsonObject {
            put("os_family", osFamily())
            val release = osRelease()
            if (release.isNotEmpty()) put("os_release", release)
            put("native_arch", nativeArch())
            val cpu = cpuModel()
            if (cpu.isNotEmpty()) put("cpu_model", cpu)
            if (ram != null) put("ram_gb", Math.round(ram / 1073741824.0))
            if (gpu != "unknown") put("gpu_class", gpu)
            val vendor = cpuVendor()
            if (vendor.isNotEmpty()) put("vendor", vendor)
            put("wsl", HostRuntime.isWsl())
            put("container", HostRuntime.isContainer())
        }
        return buildJsonObject {
            put("machine", machine)
            put("machine_kind", "phone")
            put("has_nvidia_gpu", gpu == "nvidia")
            put("is_spark", spark)
            if (localeTag.isNotEmpty()) put("locale", localeTag)
        }
    }
}

// ---------------------------------------------------------------------------
// Runtime predicates — asal host/runtime.py ka Android roop
// ---------------------------------------------------------------------------

/**
 * Runtime mahaul ke seedhe jawab. Asal code yeh Termux/WSL/container
 * markers se pehchanta hai; is app me mahaul pakka hai, isliye jawab
 * bhi pakke aur imaandaar hain — koi marker ghada nahi gaya.
 */
object HostRuntime {

    /** Yeh app khud Android par chalti hai. */
    fun isAndroid(): Boolean = true

    /**
     * Termux userland is app me hai hi nahi — nayi app Termux ke bina
     * bani hai, isliye imaandaar jawab false hai.
     */
    fun isTermux(): Boolean = false

    /** WSL ka sawal hi nahi — app seedha Android par hai. */
    fun isWsl(): Boolean = false

    /** App kisi container me nahi, seedha phone par installed hai. */
    fun isContainer(): Boolean = false
}
