package com.hermes.agent.providers

/**
 * Minimal ChatMessageDto stand-in for the context-engine oracle test ONLY.
 * The real one lives in providers/OpenAiClient.kt, which was compile-broken
 * by the mission loop's in-flight providers rewrite at verification time
 * (2026-12-10 ~02:45 IST: duplicate fetchModelsNvidia/fetchModelsVertex
 * overloads) — DO NOT touch that file, it is the loop's work. This test's
 * files only ever read .role / .content, so this stub is behaviour-identical
 * for the oracle comparison. Once the loop fixes OpenAiClient.kt, re-run the
 * plain run_test.sh (it compiles the real file) and delete this stub +
 * run_test_stub.sh.
 */
data class ChatMessageDto(
    val role: String = "assistant",
    val content: String? = null,
)
