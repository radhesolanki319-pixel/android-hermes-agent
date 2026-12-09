package com.hermes.agent.plugins

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// ---------- JSON / emit ----------

fun j2(v: Any?): JsonElement = langfuseJ(v)

fun emit2(tag: String, v: Any?) {
    println("CASE|$tag|${LANGFUSE_JSON.encodeToString(JsonElement.serializer(), j2(v))}")
}

fun kt2(tag: String, v: Any?) {
    // PASS/FAIL seedha likho taaki run_test.sh ka grep pakde (JSON quotes nahi).
    if (v is String && (v == "PASS" || v == "FAIL")) println("kt_$tag|$v")
    else println("kt_$tag|${LANGFUSE_JSON.encodeToString(JsonElement.serializer(), j2(v))}")
}

val THREAD_RE2: Regex = Regex("thread:\\d+")

fun norm2(v: Any?): Any? = when (v) {
    is String -> THREAD_RE2.replace(v, "thread:THREAD")
    is List<*> -> v.map { norm2(it) }
    is Map<*, *> -> v.entries.associate { (k, vv) -> k to norm2(vv) }
    else -> v
}

// ---------- fakes ----------

val FAKE_REDACT: (String) -> String = { it.replace("sk-ant-secret", "[REDACTED]") }

fun cfg(vararg envPairs: Pair<String, String>): LangfuseConfig =
    LangfuseConfig(env = mapOf(*envPairs), secrets = LangfuseSecrets { null }, warn = {})

object FakePricing : UsagePricing {
    override fun isSubscriptionIncluded(model: String, provider: String, baseUrl: String): Boolean =
        model == "sub-model"

    override fun estimateCost(model: String, usage: CanonicalUsage, provider: String, baseUrl: String): UsageCost =
        when (model) {
            "noprice-model" -> UsageCost(null, "unknown")
            "incl-model" -> UsageCost(0.009, "included")
            else -> UsageCost(0.0042, "ok")
        }

    override fun getPricingEntry(model: String, provider: String, baseUrl: String): PricingEntry? =
        if (model == "gpt-x") PricingEntry(1.0, 2.0, 0.5, 1.5) else null
}

fun main() {
    val defaultCfg = cfg()
    val sanitizedCfg = cfg("HERMES_LANGFUSE_CAPTURE" to "sanitized")
    val fullCfg = cfg("HERMES_LANGFUSE_CAPTURE" to "full")

    // --- capture mode ---
    emit2("capture_default", cfg().captureMode())
    emit2("capture_metadata", cfg("HERMES_LANGFUSE_CAPTURE" to "metadata").captureMode())
    emit2("capture_full_upper", cfg("HERMES_LANGFUSE_CAPTURE" to "FULL").captureMode())
    emit2("capture_invalid", cfg("HERMES_LANGFUSE_CAPTURE" to "bogus").captureMode())

    // --- key validation ---
    emit2("key_valid", listOf(
        validateLangfuseKey("HERMES_LANGFUSE_PUBLIC_KEY", "pk-lf-abc123"),
        validateLangfuseKey("HERMES_LANGFUSE_SECRET_KEY", "sk-lf-xyz"),
    ))
    emit2("key_bad", listOf(
        validateLangfuseKey("HERMES_LANGFUSE_PUBLIC_KEY", "abc"),
        validateLangfuseKey("HERMES_LANGFUSE_SECRET_KEY", "short-secret-key"),
        validateLangfuseKey("HERMES_LANGFUSE_PUBLIC_KEY", ""),
        validateLangfuseKey("UNKNOWN_ENV", "whatever"),
    ))

    // --- trace key / request key / duration ---
    emit2("trace_key", listOf(
        norm2(langfuseTraceKey("t1", "s1", turnId = "turn9")),
        langfuseTraceKey("t1", "s1", apiRequestId = "api7"),
        langfuseTraceKey("t1", "s1"),
        langfuseTraceKey("", "s1"),
        norm2(langfuseTraceKey("", "", threadId = 12345)),
    ))
    emit2("request_key", listOf(langfuseRequestKey(0), langfuseRequestKey(5), langfuseRequestKey(null)))
    emit2("duration_meta", listOf(
        langfuseDurationMeta(1.23456), langfuseDurationMeta(0.0), langfuseDurationMeta(null),
        langfuseDurationMeta(-1.0), langfuseDurationMeta(2.5),
    ))

    // --- truncate ---
    emit2("truncate_short", truncateText("hello", 12000, sanitizedCfg.captureMode(), FAKE_REDACT))
    emit2("truncate_long", truncateText("abcdefghij".repeat(5), 20, sanitizedCfg.captureMode(), FAKE_REDACT))
    emit2("truncate_data_uri", truncateText("data:image/png;base64," + "A".repeat(100), 12000, sanitizedCfg.captureMode(), FAKE_REDACT))
    emit2("truncate_data_uri_plain", truncateText("data:text/plain,hello world", 12000, sanitizedCfg.captureMode(), FAKE_REDACT))
    emit2("truncate_redact_first", truncateText("prefix sk-ant-secret " + "x".repeat(30), 20, sanitizedCfg.captureMode(), FAKE_REDACT))
    emit2("truncate_full_no_redact", truncateText("prefix sk-ant-secret " + "x".repeat(30), 20, fullCfg.captureMode(), FAKE_REDACT))

    // --- maybe_parse_json_string ---
    emit2("parse_json", listOf(
        maybeParseJsonString("""{"a": 1}"""),
        maybeParseJsonString("""{"a": 1} trailing words"""),
        maybeParseJsonString("""{"a": 1} [Hint: look here]"""),
        maybeParseJsonString("""[1, 2] tail"""),
        maybeParseJsonString("not json"),
        maybeParseJsonString("""{"a": }"""),
        maybeParseJsonString("""{"a": 1, "_hint": "x"} [Hint: y]"""),
        maybeParseJsonString("""  {"a": 1}  """),
        maybeParseJsonString(""""just a string""""),
        maybeParseJsonString("123"),
    ))

    // --- normalize_payload (read_file) ---
    val lines60 = (1..60).joinToString("\n") { "$it|line $it" }
    val rf = mapOf<String, Any?>(
        "content" to lines60, "total_lines" to 60, "file_size" to 500,
        "is_binary" to false, "is_image" to false, "mime_type" to "text/plain",
    )
    emit2("normalize_readfile_long", normalizePayload(rf, toolName = "read_file", args = mapOf("path" to "/a/b.py", "offset" to 0, "limit" to 60)))
    val lines5 = (1..5).joinToString("\n") { "$it|line $it" }
    val rf5 = mapOf<String, Any?>(
        "content" to lines5, "total_lines" to 5, "file_size" to 50,
        "is_binary" to false, "is_image" to false,
    )
    emit2("normalize_readfile_short", normalizePayload(rf5, toolName = "read_file", args = mapOf("path" to "/a.py")))
    emit2("normalize_readfile_error", normalizePayload(rf5 + ("error" to "boom"), toolName = "read_file", args = emptyMap()))
    emit2("normalize_not_readfile", normalizePayload(mapOf("x" to 1), toolName = "read_file", args = emptyMap()))
    emit2("normalize_readfile_b64", normalizePayload(rf5 + ("base64_content" to "QUJD".repeat(10)), toolName = "read_file", args = emptyMap()))
    val rfPlain = mapOf<String, Any?>(
        "content" to "plain text no numbers", "total_lines" to 1, "file_size" to 21,
        "is_binary" to false, "is_image" to false,
    )
    emit2("normalize_readfile_plain", normalizePayload(rfPlain, toolName = "read_file", args = emptyMap()))

    // --- describe_content ---
    emit2("describe", listOf(
        describeContent(null), describeContent(true), describeContent(5),
        describeContent(2.5), describeContent("ab".toByteArray(Charsets.UTF_8)),
        describeContent("hello"),
        describeContent((0 until 25).associate { "k$it" to it }),
        describeContent(listOf(1, 2, 3)), describeContent(listOf(1, 2)),
        describeContent(setOf(1, 2)),
    ))

    // --- safe_value ---
    val smallCfg = cfg(
        "HERMES_LANGFUSE_CAPTURE" to "sanitized",
        "HERMES_LANGFUSE_MAX_CHARS" to "20",
        "HERMES_LANGFUSE_MAX_DEPTH" to "1",
    )
    emit2("safe_depth", safeValue(mapOf("a" to mapOf("b" to mapOf("c" to 1))), smallCfg, FAKE_REDACT))
    emit2("safe_list_cap", safeValue((0 until 55).toList(), smallCfg, FAKE_REDACT))
    emit2("safe_dict_cap", safeValue((0 until 55).associate { "k$it" to it }, smallCfg, FAKE_REDACT))
    emit2("safe_json_str", safeValue("""{"a": 1}""", smallCfg, FAKE_REDACT, parseJsonStrings = true))
    emit2("safe_bytes", safeValue("abc".toByteArray(Charsets.UTF_8), smallCfg, FAKE_REDACT))
    emit2("safe_long_str", safeValue("x".repeat(50), smallCfg, FAKE_REDACT))
    emit2("safe_data_uri", safeValue("data:image/png;base64," + "A".repeat(50), smallCfg, FAKE_REDACT))

    // --- capture_content modes ---
    val metadataCfg = cfg("HERMES_LANGFUSE_CAPTURE" to "metadata")
    emit2("capture_metadata_mode", captureContent(mapOf("a" to "hello world this is long"), metadataCfg, FAKE_REDACT))
    val rf5Json = """{"content": "1|line 1\n2|line 2\n3|line 3\n4|line 4\n5|line 5", "total_lines": 5, "file_size": 50, "is_binary": false, "is_image": false}"""
    emit2("capture_tool_result", captureContent(rf5Json, fullCfg, FAKE_REDACT, toolResultOf = "read_file" to mapOf("path" to "/a.py")))

    // --- coerce / serialize system / messages ---
    emit2("coerce", listOf(
        coerceRequestMessages(
            requestMessages = listOf(mapOf("role" to "user", "content" to "a")),
            messages = listOf(mapOf("role" to "user", "content" to "b")),
        ),
        coerceRequestMessages(messages = listOf(mapOf("role" to "user", "content" to "b"))),
        coerceRequestMessages(userMessage = "hi"),
        coerceRequestMessages(),
    ))
    emit2("serialize_system", listOf(
        serializeSystemPrompt("  hello  ", defaultCfg, FAKE_REDACT),
        serializeSystemPrompt(listOf(mapOf("type" to "text", "text" to "A"), mapOf("type" to "text", "text" to "B")), defaultCfg, FAKE_REDACT),
        serializeSystemPrompt(listOf(mapOf("text" to "C"), "D"), defaultCfg, FAKE_REDACT),
        serializeSystemPrompt("", defaultCfg, FAKE_REDACT),
        serializeSystemPrompt(123, defaultCfg, FAKE_REDACT),
    ))
    val msgs = listOf(mapOf("role" to "system", "content" to "sys"), mapOf("role" to "user", "content" to "hi"))
    emit2("messages_input_sys_first", messagesForLangfuseInput(messages = msgs, config = defaultCfg, redact = FAKE_REDACT))
    emit2("messages_input_prepend", messagesForLangfuseInput(
        messages = listOf(mapOf("role" to "user", "content" to "hi")), systemPrompt = "SYS",
        config = defaultCfg, redact = FAKE_REDACT,
    ))
    val many = (0 until 14).map { mapOf("role" to "user", "content" to "m$it") }
    val manyOut = messagesForLangfuseInput(messages = many, config = defaultCfg, redact = FAKE_REDACT)
    emit2("messages_input_last12", listOf(manyOut.size, manyOut[0]["content"]))
    emit2("serialize_message_tool", serializeMessage(
        mapOf(
            "role" to "tool", "content" to """{"ok": true}""", "tool_call_id" to "tc1", "name" to "read_file",
            "tool_calls" to listOf(mapOf("id" to "x", "function" to mapOf("name" to "f", "arguments" to "{}"))),
        ),
        defaultCfg, FAKE_REDACT,
    ))
    emit2("serialize_tool_call", serializeToolCall(
        mapOf("id" to "tc1", "type" to "function",
              "function" to mapOf("name" to "read_file", "arguments" to """{"path": "/a"}""")),
        defaultCfg, FAKE_REDACT,
    ))
    emit2("serialize_assistant", listOf(
        serializeAssistantMessage(mapOf("content" to "hi", "reasoning_content" to "think", "tool_calls" to emptyList<Any?>()), defaultCfg, FAKE_REDACT),
        serializeAssistantMessage(
            mapOf("content" to null, "reasoning" to "r",
                  "tool_calls" to listOf(mapOf("id" to "t", "function" to mapOf("name" to "f", "arguments" to "{}")))),
            defaultCfg, FAKE_REDACT,
        ),
    ))

    // --- usage / cost ---
    val cu = CanonicalUsage(inputTokens = 100, outputTokens = 50, cacheReadTokens = 10, cacheWriteTokens = 5, reasoningTokens = 7)
    emit2("usage_gptx", canonicalUsageAndCost(cu, "openai", "gpt-x", "", FakePricing).let { listOf(it.first, it.second) })
    emit2("usage_sub", canonicalUsageAndCost(cu, "x", "sub-model", "", FakePricing).let { listOf(it.first, it.second) })
    emit2("usage_noprice", canonicalUsageAndCost(cu, "x", "noprice-model", "", FakePricing).let { listOf(it.first, it.second) })
    emit2("usage_incl", canonicalUsageAndCost(cu, "x", "incl-model", "", FakePricing).let { listOf(it.first, it.second) })
    emit2("usage_zero", canonicalUsageAndCost(CanonicalUsage(), "x", "gpt-x", "", FakePricing).let { listOf(it.first, it.second) })
    emit2("usage_from_dict", canonicalUsageAndCost(
        CanonicalUsage(inputTokens = 10, outputTokens = 4), "x", "gpt-x", "", FakePricing,
    ).let { listOf(it.first, it.second) })

    // --- MoA fingerprint ---
    val refs = listOf(
        mapOf<String, Any?>("label" to "a", "model" to "m1", "usage" to mapOf("output_tokens" to 5)),
        mapOf<String, Any?>("label" to "b", "model" to "m2", "usage" to mapOf("output_tokens" to 3)),
    )
    val refsReordered = listOf(
        mapOf<String, Any?>("model" to "m1", "usage" to mapOf("output_tokens" to 5), "label" to "a"),
        mapOf<String, Any?>("usage" to mapOf("output_tokens" to 3), "label" to "b", "model" to "m2"),
    )
    val refsChanged = listOf(
        mapOf<String, Any?>("label" to "a", "model" to "m1", "usage" to mapOf("output_tokens" to 6)),
        mapOf<String, Any?>("label" to "b", "model" to "m2", "usage" to mapOf("output_tokens" to 3)),
    )
    emit2("moa_fingerprint", listOf(moaFingerprint(refs), moaFingerprint(refsReordered), moaFingerprint(refsChanged)))
    emit2("serialize_messages_nonlist", serializeMessages("not a list", defaultCfg, FAKE_REDACT))

    // ---------- Kotlin-only checks ----------
    // client settings: keys/base_url/sample_rate/auth header
    val settingsCfg = LangfuseConfig(
        env = mapOf("HERMES_LANGFUSE_SAMPLE_RATE" to "bad"),
        secrets = LangfuseSecrets { name ->
            when (name) {
                "HERMES_LANGFUSE_PUBLIC_KEY" -> "pk-lf-test123"
                "HERMES_LANGFUSE_SECRET_KEY" -> "sk-lf-test456"
                "HERMES_LANGFUSE_BASE_URL" -> "https://lf.example.com"
                else -> ""
            }
        },
        warn = {},
    )
    val settings = settingsCfg.clientSettings()
    kt2("client_settings", if (settings != null && settings.baseUrl == "https://lf.example.com" &&
        settings.sampleRate == null &&
        settings.authHeader() == "Basic " + java.util.Base64.getEncoder()
            .encodeToString("pk-lf-test123:sk-lf-test456".toByteArray(Charsets.UTF_8))) "PASS" else "FAIL")
    val noKeyCfg = LangfuseConfig(env = emptyMap(), secrets = LangfuseSecrets { "" })
    kt2("client_no_keys", if (noKeyCfg.clientSettings() == null) "PASS" else "FAIL")
    val placeholderCfg = LangfuseConfig(
        env = emptyMap(),
        secrets = LangfuseSecrets { name ->
            if (name == "HERMES_LANGFUSE_PUBLIC_KEY") "not-a-real-key" else "sk-lf-x"
        },
    )
    kt2("client_placeholder", if (placeholderCfg.clientSettings() == null) "PASS" else "FAIL")

    // trace store eviction: 257 states -> 256, sabse purani gayab
    val store = LangfuseTraceStore()
    for (i in 0 until 257) {
        val (state, _) = store.getOrStart("k$i", "trace-$i")
        state.lastUpdatedAt = 1000L + i
    }
    kt2("store_eviction", if (store.size() == 256 && store.get("k0") == null && store.get("k256") != null) "PASS" else "FAIL")
    kt2("store_state_for_turn", if (LangfuseTraceStore().let { s ->
        val (st, _) = s.getOrStart("task:t1:turn:abc", "trace-1")
        st.traceKey == "task:t1:turn:abc" && s.stateForTurn("abc") === st
    }) "PASS" else "FAIL")

    // tracer state machine (fake HTTP): pre -> post LLM, tool pair, error, finalize
    val recorded = mutableListOf<String>()
    val fakeHttp = LangfuseHttpClient { _, bodyJson ->
        recorded.add(bodyJson)
        true
    }
    val tracerCfg = cfg("HERMES_LANGFUSE_CAPTURE" to "full")
    val tracerSettings = LangfuseClientSettings("pk-lf-a", "sk-lf-b", "https://lf.example.com")
    val tracer = LangfuseTracer(tracerCfg, FAKE_REDACT, tracerSettings, fakeHttp)
    tracer.onPreLlmRequest(taskId = "t1", sessionId = "s1", provider = "openai", model = "gpt-x",
        messages = listOf(mapOf("role" to "user", "content" to "hi")), apiCallCount = 0)
    val afterPre = tracer.store().size() == 1 && tracer.store().get("t1")?.generations?.size == 1
    tracer.onPostLlmCall(taskId = "t1", sessionId = "s1", provider = "openai", model = "gpt-x",
        assistantMessage = mapOf("content" to "hello", "tool_calls" to emptyList<Any?>()),
        usage = CanonicalUsage(inputTokens = 5, outputTokens = 3), pricing = FakePricing, apiCallCount = 0)
    val afterPost = tracer.store().size() == 0 // content tha, tools nahi -> finishTrace ne pop kiya
    tracer.onPreLlmRequest(taskId = "t2", sessionId = "s1", provider = "openai", model = "gpt-x",
        messages = listOf(mapOf("role" to "user", "content" to "hi")), apiCallCount = 0)
    tracer.onPreToolCall(toolName = "read_file", args = mapOf("path" to "/a"), taskId = "t2",
        sessionId = "s1", toolCallId = "tc9")
    tracer.onPostToolCall(toolName = "read_file", args = mapOf("path" to "/a"), result = "ok",
        taskId = "t2", sessionId = "s1", toolCallId = "tc9")
    tracer.onApiRequestError(taskId = "t2", sessionId = "s1", apiCallCount = 0, retryable = false,
        error = mapOf("type" to "rate_limit", "message" to "slow down"))
    val afterError = tracer.store().size() == 0 // non-retryable -> finishTrace
    val types = recorded.map { body ->
        when {
            body.contains("\"trace-create\"") -> "trace"
            body.contains("GENERATION") -> "generation"
            body.contains("\"SPAN\"") -> "span"
            else -> "other"
        }
    }
    kt2("tracer_flow", if (afterPre && afterPost && afterError &&
        "trace" in types && "generation" in types && "span" in types) "PASS" else "FAIL")
}
