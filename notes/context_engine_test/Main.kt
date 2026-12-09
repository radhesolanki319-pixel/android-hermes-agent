package contextEngineTest

import com.hermes.agent.agent.CompressorContextEngine
import com.hermes.agent.agent.CompressorFn
import com.hermes.agent.agent.ContextEngine
import com.hermes.agent.agent.ContextEngineFactory
import com.hermes.agent.agent.ContextEngineRegistry
import com.hermes.agent.agent.automaticCompactionStatusMessage
import com.hermes.agent.agent.resolveModelThreshold
import com.hermes.agent.agent.sanitizeMemoryContext
import com.hermes.agent.providers.ChatMessageDto
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

fun toJson(v: Any?): String = when (v) {
    null -> "null"
    is Boolean -> v.toString()
    is Number -> {
        if (v is Double && v % 1.0 == 0.0) v.toLong().toString() else v.toString()
    }
    is String -> "\"" + jsonEscape(v) + "\""
    is Map<*, *> -> "{" + v.entries.sortedBy { it.key.toString() }
        .joinToString(",") { (k, vv) -> "\"${jsonEscape(k.toString())}\":${toJson(vv)}" } + "}"
    is List<*> -> "[" + v.joinToString(",") { toJson(it) } + "]"
    is Pair<*, *> -> "[" + toJson(v.first) + "," + toJson(v.second) + "]"
    else -> "\"" + jsonEscape(v.toString()) + "\""
}

fun jsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '' -> sb.append("\\f")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}

fun case(tag: String, value: Any?) {
    println("CASE|$tag|${toJson(value)}")
}

fun ktCheck(name: String, ok: Boolean) {
    println("kt_$name|${if (ok) "PASS" else "FAIL"}")
}

val MESSAGES: List<ChatMessageDto> =
    (1..12).map { ChatMessageDto(role = "user", content = "m$it") }

fun msgList(msgs: List<ChatMessageDto>): List<Map<String, Any?>> =
    msgs.map { mapOf("role" to it.role, "content" to it.content) }

/** Base contract ka deterministic test engine (oracle.py ke TestEngine jaisa). */
open class TestEngine(
    private val engineName: String = "test-engine",
    private val thresholds: Map<String, Double> = emptyMap(),
) : ContextEngine() {
    override val name: String get() = engineName
    override val modelThresholds: Map<String, Double> get() = thresholds

    override fun updateFromResponse(usage: Map<String, Any?>) {
        lastPromptTokens = (usage["prompt_tokens"] as? Number)?.toInt() ?: 0
        lastCompletionTokens = (usage["completion_tokens"] as? Number)?.toInt() ?: 0
        lastTotalTokens = (usage["total_tokens"] as? Number)?.toInt()
            ?: (lastPromptTokens + lastCompletionTokens)
    }

    override fun shouldCompress(promptTokens: Int?): Boolean {
        val tokens = promptTokens ?: lastPromptTokens
        return tokens >= thresholdTokens
    }

    override suspend fun compress(
        messages: List<ChatMessageDto>,
        currentTokens: Int?,
        focusTopic: String?,
        force: Boolean,
        memoryContext: String,
    ): List<ChatMessageDto> {
        if (messages.size <= protectFirstN + protectLastN) return messages
        val head = messages.take(protectFirstN)
        val tail = messages.takeLast(protectLastN)
        val middle = messages.subList(protectFirstN, messages.size - protectLastN)
        var summary = "SUMMARY: ${middle.size} messages compacted"
        if (focusTopic != null) summary += " focus: $focusTopic"
        if (memoryContext.isNotBlank()) summary += "\nMEMORY: " + sanitizeMemoryContext(memoryContext)
        return head + ChatMessageDto(role = "user", content = summary) + tail
    }

    override fun newEmptyInstance(): ContextEngine = TestEngine(engineName, thresholds)
}

class CustomEngine(private val ret: String?) : TestEngine("custom-engine") {
    override fun getAutomaticCompactionStatusMessage(
        phase: String,
        defaultMessage: String,
        context: Map<String, Any?>,
    ): String? = ret
}

class CopyFailEngine : TestEngine("fake_copyfail") {
    override fun cloneForAgent(): ContextEngine = throw RuntimeException("cannot copy locks")
}

fun main() = runBlocking {
    // ══ A. sanitize_memory_context ══
    case("sanitize:short", sanitizeMemoryContext("  hello world  "))
    case("sanitize:exact6000", sanitizeMemoryContext("A".repeat(6000)))
    case("sanitize:over6000", sanitizeMemoryContext("A".repeat(6001)))
    case("sanitize:long7000", sanitizeMemoryContext("B".repeat(7000)))
    case("sanitize:empty", sanitizeMemoryContext("   "))

    // ══ B. automatic_compaction_status_message ══
    val e1 = TestEngine()
    case("statusmsg:default", automaticCompactionStatusMessage(e1, "compress", "  Compacting…  "))
    val e2 = TestEngine()
    e2.emitAutomaticCompactionStatus = false
    case("statusmsg:suppressed", automaticCompactionStatusMessage(e2, "compress", "Compacting…"))
    case("statusmsg:custom", automaticCompactionStatusMessage(CustomEngine("Custom: compress"), "compress", "Compacting…"))
    case("statusmsg:formatter-none", automaticCompactionStatusMessage(CustomEngine(null), "compress", "Compacting…"))
    case("statusmsg:blank", automaticCompactionStatusMessage(CustomEngine("   "), "compress", "Compacting…"))

    // ══ C. resolve_model_threshold ══
    val th = mapOf("gpt" to 0.8, "openai:gpt" to 0.9, "claude" to 0.7)
    case("threshold:empty", resolveModelThreshold("gpt-4o", emptyMap(), 0.75, "openai"))
    case("threshold:no-model", resolveModelThreshold("", th, 0.75, "openai"))
    case("threshold:bare", resolveModelThreshold("gpt-4o", th, 0.75, "anthropic"))
    case("threshold:scoped-wins", resolveModelThreshold("gpt-4o", th, 0.75, "openai"))
    case("threshold:scoped-wrong-provider", resolveModelThreshold("gpt-4o", th, 0.75, "xai"))
    case("threshold:provider-case", resolveModelThreshold("gpt-4o", th, 0.75, "OpenAI"))
    case("threshold:tie-bigger-key", resolveModelThreshold("aaab", mapOf("aaa" to 0.1, "aab" to 0.2), 0.75, ""))
    case("threshold:longest-substr", resolveModelThreshold("gpt-4o-mini", mapOf("gpt" to 0.8, "gpt-4o" to 0.85), 0.75, ""))
    case("threshold:empty-substr-scoped", resolveModelThreshold("gpt-4o", mapOf("openai:" to 0.66), 0.75, "openai"))
    case("threshold:no-match", resolveModelThreshold("llama-3", th, 0.75, "openai"))

    // ══ D. Base engine behaviours ══
    val eng = TestEngine()
    eng.updateModel("gpt-4o", 200000, provider = "openai")
    case("engine:update-model-default", mapOf("threshold_tokens" to eng.thresholdTokens, "threshold_percent" to eng.thresholdPercent))
    val eng2 = TestEngine(thresholds = mapOf("gpt" to 0.8, "openai:gpt" to 0.9))
    eng2.updateModel("gpt-4o", 200000, provider = "openai")
    case("engine:update-model-scoped", mapOf("threshold_tokens" to eng2.thresholdTokens, "threshold_percent" to eng2.thresholdPercent))
    eng2.updateModel("claude-x", 100000, provider = "anthropic")
    case("engine:update-model-fallback-snapshot", mapOf("threshold_tokens" to eng2.thresholdTokens, "threshold_percent" to eng2.thresholdPercent))

    val eng3 = TestEngine()
    eng3.updateModel("m", 100000)
    eng3.lastPromptTokens = 75000
    eng3.lastCompletionTokens = 100
    eng3.lastTotalTokens = 75100
    eng3.compressionCount = 3
    case("engine:status-75", eng3.getStatus())
    eng3.lastPromptTokens = -1
    case("engine:status-sentinel-minus1", eng3.getStatus())
    eng3.lastPromptTokens = 150000
    case("engine:status-over100", eng3.getStatus())
    eng3.contextLength = 0
    case("engine:status-no-context", eng3.getStatus())

    val eng4 = TestEngine()
    eng4.updateModel("m", 100000)
    eng4.lastPromptTokens = 5000
    eng4.compressionCount = 3
    eng4.thresholdTokens = 75000
    eng4.onSessionReset()
    case(
        "engine:reset",
        mapOf(
            "last_prompt_tokens" to eng4.lastPromptTokens,
            "last_completion_tokens" to eng4.lastCompletionTokens,
            "last_total_tokens" to eng4.lastTotalTokens,
            "compression_count" to eng4.compressionCount,
            "threshold_tokens" to eng4.thresholdTokens,
        ),
    )

    val eng5 = TestEngine()
    eng5.updateModel("m", 100000)
    eng5.lastPromptTokens = 80000
    case(
        "engine:should-compress",
        mapOf(
            "above" to eng5.shouldCompress(80000),
            "below" to eng5.shouldCompress(10000),
            "none-uses-last" to eng5.shouldCompress(),
            "info-above" to eng5.shouldCompressInfo(80000),
            "info-below" to eng5.shouldCompressInfo(10000),
        ),
    )
    case("engine:compress", msgList(eng5.compress(MESSAGES)))
    case("engine:compress-focus", msgList(eng5.compress(MESSAGES, focusTopic = "billing")))
    case("engine:compress-memory", msgList(eng5.compress(MESSAGES, memoryContext = "  hello world  ")))
    case("engine:compress-small", msgList(eng5.compress(MESSAGES.take(5))))
    val (pruned, nPruned) = eng5.pruneToolResultsOnly(MESSAGES)
    case("engine:prune-noop", listOf(msgList(pruned), nPruned))
    case("engine:select-null", eng5.selectContext(MESSAGES))
    case("engine:has-content", eng5.hasContentToCompress(MESSAGES))
    case("engine:tools", mapOf("schemas" to eng5.getToolSchemas(), "unknown" to eng5.handleToolCall("nope", emptyMap())))

    val orig = TestEngine()
    orig.updateModel("m", 100000)
    orig.lastPromptTokens = 4242
    orig.compressionCount = 2
    val clone = orig.cloneForAgent()
    clone.lastPromptTokens = 1
    clone.compressionCount = 9
    case(
        "engine:clone",
        mapOf(
            "orig_last" to orig.lastPromptTokens,
            "orig_count" to orig.compressionCount,
            "clone_last" to clone.lastPromptTokens,
            "clone_count" to clone.compressionCount,
            "clone_threshold" to clone.thresholdTokens,
            "same_object" to (clone === orig),
        ),
    )

    // ══ E. Compressor adapter ══
    var clockNow = 1_000_000L
    val fakeFn = CompressorFn { messages, _, _, _ ->
        messages.take(1) + ChatMessageDto(role = "user", content = "FAKE-SUMMARY") + messages.takeLast(1)
    }
    val failingFn = CompressorFn { _, _, _, _ -> throw RuntimeException("llm down") }

    val ad = CompressorContextEngine(fakeFn) { clockNow }
    ad.updateModel("m", 100000)
    case(
        "adapter:should-compress",
        mapOf(
            "above" to ad.shouldCompressInfo(80000),
            "below" to ad.shouldCompressInfo(10000),
            "none-last0" to ad.shouldCompressInfo(),
        ),
    )
    ad.updateFromResponse(mapOf("prompt_tokens" to 100, "completion_tokens" to 50))
    case("adapter:update-no-total", mapOf("last_total" to ad.lastTotalTokens, "last_real" to ad.lastRealPromptTokens))
    ad.updateFromResponse(mapOf("prompt_tokens" to 100, "completion_tokens" to 50, "total_tokens" to 999))
    case("adapter:update-with-total", mapOf("last_total" to ad.lastTotalTokens))

    val ad2 = CompressorContextEngine(fakeFn) { clockNow }
    ad2.updateModel("m", 100000)
    val res2 = ad2.compress(MESSAGES, focusTopic = "billing", memoryContext = "hello")
    case(
        "adapter:compress-ok",
        mapOf(
            "messages" to msgList(res2),
            "count" to ad2.compressionCount,
            "last_prompt" to ad2.lastPromptTokens,
            "awaiting" to ad2.awaitingRealUsageAfterCompression,
            "status_last" to (ad2.getStatus()["last_prompt_tokens"] as? Int),
        ),
    )
    val ad3 = CompressorContextEngine(failingFn) { clockNow }
    ad3.updateModel("m", 100000)
    val res3 = ad3.compress(MESSAGES)
    case("adapter:compress-fail", mapOf("messages" to msgList(res3), "info" to ad3.shouldCompressInfo(80000)))
    val ad4 = CompressorContextEngine(fakeFn) { clockNow }
    ad4.updateModel("m", 100000)
    ad4.setIneffectiveCountForTest(2)
    case("adapter:ineffective", ad4.shouldCompressInfo(80000))
    val ad5 = CompressorContextEngine(fakeFn) { clockNow }
    ad5.updateModel("m", 100000)
    ad5.awaitingRealUsageAfterCompression = true
    case(
        "adapter:defer",
        mapOf(
            "below" to ad5.shouldDeferPreflightToRealUsage(10000),
            "awaiting" to ad5.shouldDeferPreflightToRealUsage(80000),
        ),
    )
    ad5.awaitingRealUsageAfterCompression = false
    ad5.lastRealPromptTokens = 80000
    case("adapter:defer-real-anchored", ad5.shouldDeferPreflightToRealUsage(80000))
    ad5.lastRealPromptTokens = 0
    ad5.providerOmitsUsage = true
    case("adapter:defer-omits-usage", ad5.shouldDeferPreflightToRealUsage(80000))
    ad5.providerOmitsUsage = false
    case("adapter:defer-plain", ad5.shouldDeferPreflightToRealUsage(80000))
    case("adapter:has-content", mapOf("big" to ad5.hasContentToCompress(MESSAGES), "small" to ad5.hasContentToCompress(MESSAGES.take(5))))

    // ══ F. Registry ══
    fun compressorFactory(): ContextEngine = CompressorContextEngine(fakeFn) { clockNow }
    val registry = ContextEngineRegistry(
        bundled = mapOf(
            "fake_one" to ContextEngineFactory("Fake one engine") { TestEngine("fake-one") },
            "fake_two" to ContextEngineFactory("Fake two engine") { throw RuntimeException("boom on import") },
        ),
        userFactories = mapOf(
            "fake_one" to ContextEngineFactory("User fake one") { TestEngine("fake-one-user") },
            "fake_three" to ContextEngineFactory("Fake three engine") { TestEngine("fake-three") },
        ),
    )
    case(
        "registry:discover",
        registry.discover().map { mapOf("name" to it.name, "description" to it.description, "is_available" to it.isAvailable) },
    )
    case(
        "registry:find",
        mapOf(
            "fake_one" to registry.find("fake_one"),
            "fake_three" to registry.find("fake_three"),
            "not_engine" to (registry.find("not_engine") == null),
            "missing" to (registry.find("missing") == null),
        ),
    )
    case(
        "registry:load",
        mapOf(
            "fake_one" to registry.load("fake_one")?.name,
            "fake_two" to (registry.load("fake_two") == null),
            "fake_three" to registry.load("fake_three")?.name,
            "not_engine" to (registry.load("not_engine") == null),
            "missing" to (registry.load("missing") == null),
        ),
    )
    fun select(name: String, candidate: ContextEngine? = null): Map<String, Any?> {
        val sel = registry.selectEngine(name, ::compressorFactory, candidate)
        return mapOf("name" to sel.engine.name, "source" to sel.source)
    }
    case(
        "registry:select",
        mapOf(
            "compressor" to select("compressor"),
            "fake_one" to select("fake_one"),
            "missing" to select("missing"),
            "fake_clone" to select("fake_clone", TestEngine("fake_clone")),
            "fake_copyfail" to select("fake_copyfail", CopyFailEngine()),
        ),
    )

    // ── Kotlin-only checks ──
    ktCheck("engine-defaults", TestEngine().thresholdPercent == 0.75 && TestEngine().protectFirstN == 3 && TestEngine().protectLastN == 6)
    ktCheck("sanitize-uses-elide", sanitizeMemoryContext("C".repeat(7000)).contains("⟪HERMES-CONTEXT-COMPRESSION:"))
    ktCheck("registry-default-name", ContextEngineRegistry.DEFAULT_ENGINE_NAME == "compressor")
    ktCheck("adapter-cooldown-const", CompressorContextEngine.SUMMARY_FAILURE_COOLDOWN_MILLIS == 600_000L)
    ktCheck("adapter-name", CompressorContextEngine(fakeFn) { clockNow }.name == "compressor")
}
