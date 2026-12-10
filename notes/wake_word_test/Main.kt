package wakeWordTest

import com.hermes.agent.tools.NoScorerEngine
import com.hermes.agent.tools.ScoreThresholdEngine
import com.hermes.agent.tools.WakeClock
import com.hermes.agent.tools.WakeWord
import com.hermes.agent.tools.WakeWordDetector
import com.hermes.agent.tools.WakeWordEngine
import com.hermes.agent.tools.WakeWordFeedQueue
import java.util.concurrent.atomic.AtomicInteger

// Wake-word oracle test — WakeWord.kt (config/detector/resample/
// confirmation/requirements) ko asal Python (`tools/wake_word.py` +
// `tools/wake_word_engines.py`) ke khilaf milata hai.
//
//   bash run_test.sh

fun json(v: Any?): String = when (v) {
    null -> "null"
    is Boolean -> v.toString()
    is Number -> v.toString()
    is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
    is Map<*, *> -> "{" + v.entries.sortedBy { it.key.toString() }
        .joinToString(",") { (k, x) -> json(k.toString()) + ":" + json(x) } + "}"
    is List<*> -> "[" + v.joinToString(",") { json(it) } + "]"
    else -> json(v.toString())
}

fun case(tag: String, v: Any?) {
    println("CASE|$tag|${json(v)}")
}

var ktFailures = 0
fun check(name: String, cond: Boolean) {
    println("kt_$name|${if (cond) "PASS" else "FAIL"}")
    if (!cond) ktFailures++
}

class FakeDeps(
    private val availableFeatures: Set<String>,
    private val supportedFeatures: Set<String>,
    private val lazy: Boolean,
    private val audio: Boolean,
    private val localReady: Boolean,
    private val stt: Boolean,
    private val tts: Boolean,
    private val key: Boolean,
) : WakeWord.WakeDeps {
    override fun featureAvailable(feature: String): Boolean = feature in availableFeatures
    override fun featureSupported(feature: String): Boolean = feature in supportedFeatures
    override fun lazyInstallsAllowed(): Boolean = lazy
    override fun audioAvailable(): Boolean = audio
    override fun localInputReady(): Boolean = localReady
    override fun sttReady(): Boolean = stt
    override fun ttsReady(): Boolean = tts
    override fun porcupineKeySet(): Boolean = key
}

class FakeClock(var now: Double = 0.0) : WakeClock {
    override fun monotonicSeconds(): Double = now
}

class FakeEngine(private val pattern: List<Boolean>) : WakeWordEngine {
    override val frameLength: Int = WakeWord.DEFAULT_FRAME_LENGTH
    override val lastMatch: Pair<String, String>? = null
    private var idx = 0
    override fun process(frame: ShortArray): Boolean {
        val v = if (idx < pattern.size) pattern[idx] else false
        idx++
        return v
    }

    override fun reset() {}
    override fun close() {}
}

fun reqMap(r: WakeWord.WakeRequirements): Map<String, Any?> = mapOf(
    "available" to r.available,
    "provider" to r.provider,
    "deps_available" to r.depsAvailable,
    "audio_available" to r.audioAvailable,
    "local_input_available" to r.localInputAvailable,
    "capture" to r.capture,
    "access_key_set" to r.accessKeySet,
    "stt_available" to r.sttAvailable,
    "tts_available" to r.ttsAvailable,
    "phrase" to r.phrase,
    "hint" to r.hint,
)

fun main() {
    // ── 1. Config: provider ──
    val allSupported: (String) -> Boolean = { true }
    val noneSupported: (String) -> Boolean = { false }
    val sherpaOnly: (String) -> Boolean = { it == "wake-sherpa" }
    case(
        "cfg_provider",
        listOf(
            listOf(mapOf<String, Any?>("provider" to "auto"), "all", WakeWord.provider(mapOf("provider" to "auto"), allSupported)),
            listOf(mapOf<String, Any?>("provider" to "auto"), "none", WakeWord.provider(mapOf("provider" to "auto"), noneSupported)),
            listOf(mapOf<String, Any?>("provider" to "auto"), "sherpa", WakeWord.provider(mapOf("provider" to "auto"), sherpaOnly)),
            listOf(mapOf<String, Any?>("provider" to "Porcupine"), "all", WakeWord.provider(mapOf("provider" to "Porcupine"), allSupported)),
            listOf(mapOf<String, Any?>("provider" to "  OWW "), "all", WakeWord.provider(mapOf("provider" to "  OWW "), allSupported)),
            listOf(mapOf<String, Any?>("provider" to ""), "all", WakeWord.provider(mapOf("provider" to ""), allSupported)),
            listOf(mapOf<String, Any?>(), "all", WakeWord.provider(emptyMap(), allSupported)),
            listOf(mapOf<String, Any?>("provider" to "weird"), "all", WakeWord.provider(mapOf("provider" to "weird"), allSupported)),
        ),
    )

    // ── 2. Config: sensitivity / confirmation / input_device / phrase ──
    case(
        "cfg_sensitivity",
        listOf("abc", 2.0, -1, "0.3", true, 0, null).map { v ->
            val cfg = if (v == null) emptyMap<String, Any?>() else mapOf<String, Any?>("sensitivity" to v)
            WakeWord.sensitivity(cfg)
        },
    )
    case(
        "cfg_confirm",
        listOf(0, 99, "5", "x", 2.7, null, "3").map { v ->
            val cfg = if (v == null) emptyMap<String, Any?>() else mapOf<String, Any?>("confirmation_frames" to v)
            WakeWord.confirmationFrames(cfg)
        },
    )
    case(
        "cfg_input_device",
        listOf(true, 3, "  mic  ", "", null, 3.0).map { v ->
            val cfg = if (v == null) emptyMap<String, Any?>() else mapOf<String, Any?>("input_device" to v)
            WakeWord.inputDevice(cfg)
        },
    )
    case(
        "cfg_phrase",
        listOf(
            emptyMap<String, Any?>(),
            mapOf<String, Any?>("phrase" to ""),
            mapOf<String, Any?>("phrase" to "hey jarvis"),
            mapOf<String, Any?>("phrase" to 0),
        ).map { WakeWord.wakePhrase(it) },
    )

    // ── 3. Config: capture mode / surface ──
    case(
        "cfg_capture",
        listOf(
            listOf("auto", false, false, false),
            listOf("auto", true, false, false),
            listOf("auto", true, false, true),
            listOf("local", true, false, false),
            listOf("REMOTE", false, false, false),
            listOf("", false, false, false),
            listOf("auto", false, true, false),
            listOf("client", false, false, true),
        ).map { (c, prefer, force, ready) ->
            WakeWord.resolveCaptureMode(
                mapOf<String, Any?>("capture" to c),
                preferClient = prefer as Boolean,
                forceLocal = force as Boolean,
                localInputReady = ready as Boolean,
            )
        },
    )
    case(
        "cfg_surface",
        listOf(
            listOf("cli", mapOf<String, Any?>("enabled" to true, "surface" to "auto")),
            listOf("cli", mapOf<String, Any?>("enabled" to true, "surface" to "tui")),
            listOf("cli", mapOf<String, Any?>("enabled" to true, "surface" to "CLI")),
            listOf("cli", mapOf<String, Any?>("enabled" to false, "surface" to "auto")),
            listOf("cli", mapOf<String, Any?>("enabled" to 0, "surface" to "auto")),
            listOf("cli", mapOf<String, Any?>("enabled" to "yes", "surface" to "auto")),
            listOf("gui", mapOf<String, Any?>("enabled" to true)),
        ).map { (surface, cfg) ->
            WakeWord.wakeSurfaceEnabled(surface as String, cfg as Map<String, Any?>)
        },
    )

    // ── 4. Resample ──
    val down = WakeWord.resampleAudioFrame(shortArrayOf(0, 1, 2, 3), 2)
    val up = WakeWord.resampleAudioFrame(shortArrayOf(10, 20), 5)
    val same = WakeWord.resampleAudioFrame(shortArrayOf(5, -5, 7), 3)
    val empty = WakeWord.resampleAudioFrame(shortArrayOf(), 4)
    val big = WakeWord.resampleAudioFrame(ShortArray(100) { ((it * 7) % 13 - 6).toShort() }, 30)
    case(
        "resample",
        mapOf(
            "down" to down.map { it.toInt() },
            "up" to up.map { it.toInt() },
            "same" to same.map { it.toInt() },
            "empty" to empty.map { it.toInt() },
            "big" to big.map { it.toInt() },
        ),
    )

    // ── 5. Silent hint ──
    case(
        "hint",
        listOf(
            listOf("darwin", mapOf<String, Any?>("selector" to null)),
            listOf("win32", mapOf<String, Any?>("selector" to 2, "name" to "USB Mic", "hostapi" to "WASAPI")),
            listOf("android", mapOf<String, Any?>("selector" to null)),
            listOf("linux", mapOf<String, Any?>("selector" to "hw:1", "name" to "  ")),
            listOf("linux", mapOf<String, Any?>("selector" to null, "name" to "Default", "hostapi" to "ALSA")),
        ).map { (platform, details) ->
            WakeWord.silentAudioHint(details as Map<String, Any?>, platform as String)
        },
    )

    // ── 6. Confirmation streak ──
    val eng = ScoreThresholdEngine(0.6, 3) { frame -> frame[0] / 1000.0 }
    val scores = listOf(0.1, 0.7, 0.8, 0.4, 0.7, 0.7, 0.7)
    val fires = scores.map { s ->
        eng.process(shortArrayOf((s * 1000).toInt().toShort()))
    }
    eng.reset()
    val afterReset = eng.process(shortArrayOf(700))
    case("confirm", mapOf("fires" to fires, "after_reset" to afterReset))

    // ── 7. Detector: cooldown + silence ──
    val clock = FakeClock(0.0)
    val count = AtomicInteger(0)
    val detector = WakeWordDetector(
        FakeEngine(listOf(true, true, true)),
        onWake = { count.incrementAndGet() },
        clock = clock,
    )
    val loud = ShortArray(1280) { 1000 }
    val silent = ShortArray(1280) { 0 }
    detector.feed(loud) // t=0 → fire #1
    Thread.sleep(200)
    clock.now = 0.5
    detector.feed(loud) // cooldown → no fire
    Thread.sleep(200)
    clock.now = 2.5
    detector.feed(loud) // cooldown over → fire #2
    Thread.sleep(200)
    repeat(124) { detector.feed(silent) }
    val silentAfter124 = detector.audioSilent
    detector.feed(silent) // 125th silent frame
    val silentAfter125 = detector.audioSilent
    detector.feed(loud) // loud → healthy again (engine pattern exhausted → no fire)
    Thread.sleep(200)
    val silentAfterLoud = detector.audioSilent
    case(
        "detector",
        mapOf(
            "fires" to count.get(),
            "silent_after_124" to silentAfter124,
            "silent_after_125" to silentAfter125,
            "silent_after_loud" to silentAfterLoud,
        ),
    )

    // ── 8. Feed queue ──
    val queue = WakeWordFeedQueue(4, maxFrames = 3)
    queue.offer(ShortArray(10) { (it + 1).toShort() })
    queue.offer(shortArrayOf(11, 12, 13, 14))
    val polled = mutableListOf<List<Int>>()
    while (true) {
        val chunk = queue.poll() ?: break
        polled.add(chunk.map { it.toInt() })
    }
    case("feed_queue", mapOf("size_after_offer" to 3, "polled" to polled))

    // ── 9. Requirements ──
    val allOk = FakeDeps(
        setOf("wake-openwakeword"), setOf("wake-openwakeword"),
        lazy = true, audio = true, localReady = true, stt = true, tts = true, key = true,
    )
    val porcupineNoKey = FakeDeps(
        setOf("wake-porcupine"), setOf("wake-porcupine"),
        lazy = true, audio = true, localReady = true, stt = true, tts = true, key = false,
    )
    val nothing = FakeDeps(
        emptySet(), emptySet(),
        lazy = false, audio = false, localReady = false, stt = true, tts = true, key = true,
    )
    val noDepsNoLazy = FakeDeps(
        emptySet(), setOf("wake-openwakeword"),
        lazy = false, audio = false, localReady = false, stt = true, tts = true, key = true,
    )
    val noAudio = FakeDeps(
        setOf("wake-openwakeword"), setOf("wake-openwakeword"),
        lazy = true, audio = false, localReady = false, stt = true, tts = true, key = true,
    )
    val noStt = FakeDeps(
        setOf("wake-openwakeword"), setOf("wake-openwakeword"),
        lazy = true, audio = true, localReady = true, stt = false, tts = true, key = true,
    )
    val clientLazy = FakeDeps(
        emptySet(), setOf("wake-openwakeword"),
        lazy = true, audio = false, localReady = false, stt = true, tts = true, key = true,
    )
    case(
        "requirements",
        listOf(
            listOf("all_ok", emptyMap<String, Any?>(), reqMap(WakeWord.checkRequirements(emptyMap(), allOk))),
            listOf("porcupine_no_key", mapOf<String, Any?>("provider" to "porcupine"), reqMap(WakeWord.checkRequirements(mapOf("provider" to "porcupine"), porcupineNoKey))),
            listOf("nothing", emptyMap<String, Any?>(), reqMap(WakeWord.checkRequirements(emptyMap(), nothing))),
            listOf("no_deps_no_lazy", emptyMap<String, Any?>(), reqMap(WakeWord.checkRequirements(emptyMap(), noDepsNoLazy))),
            listOf("no_audio", emptyMap<String, Any?>(), reqMap(WakeWord.checkRequirements(emptyMap(), noAudio))),
            listOf("no_stt", emptyMap<String, Any?>(), reqMap(WakeWord.checkRequirements(emptyMap(), noStt))),
            listOf("client_lazy", mapOf<String, Any?>("capture" to "client"), reqMap(WakeWord.checkRequirements(mapOf("capture" to "client"), clientLazy))),
        ),
    )

    // ── Kotlin-only checks ──
    check("no_scorer_never_fires", !NoScorerEngine().process(ShortArray(1280) { 30000 }))
    check("providers_map", WakeWord.PROVIDERS["oww"]?.first == "OpenWakeWordEngine")
    check("defaults", WakeWord.DEFAULTS["phrase"] == "hey hermes" && WakeWord.DEFAULTS["sensitivity"] == 0.6)
    val q2 = WakeWordFeedQueue(4)
    q2.offer(shortArrayOf())
    check("queue_empty_offer", q2.size() == 0)
    val q3 = WakeWordFeedQueue(0)
    q3.offer(shortArrayOf(1, 2, 3))
    check("queue_zero_frame", q3.size() == 0)
    if (ktFailures > 0) {
        println("KT FAILURES: $ktFailures")
    } else {
        println("ALL KT CHECKS PASSED")
    }
}
