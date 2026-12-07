package com.hermes.agent

import android.app.Application
import com.hermes.agent.agent.HermesAgent
import com.hermes.agent.core.SessionDB
import com.hermes.agent.core.SessionManager
import com.hermes.agent.gateway.HermesApiServer
import com.hermes.agent.gateway.ServerKeyStore
import com.hermes.agent.memory.MemoryManager
import com.hermes.agent.memory.MemoryStore
import com.hermes.agent.memory.MemoryTool
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.tools.ToolRegistry

/**
 * App ki neev — poori app me ek hi SessionDB aur ek hi API server.
 *
 * Naam/package badalna ho toh sirf app/build.gradle.kts ke namespace +
 * applicationId aur har Kotlin file ki pehli `package` line badalni hai;
 * yaha kuch hardcode nahi hai.
 */
class HermesApp : Application() {

    /** Chhota saaf SessionDB (FINAL_PLAN §3c) — Kadam 1 ki neev. */
    val sessionDb: SessionDB by lazy { SessionDB.create(this) }

    /** Server ki key — Android Keystore me (FINAL_PLAN §3b, Kadam 1). */
    val serverKeyStore: ServerKeyStore by lazy { ServerKeyStore(this) }

    /** Provider API keys — Android Keystore me (FINAL_PLAN §3b, Kadam 2). */
    val providerKeyStore: ProviderKeyStore by lazy { ProviderKeyStore(this) }

    /** Provider/model/baseUrl ka chunav — koi default nahi (Kadam 2). */
    val providerConfigStore: ProviderConfigStore by lazy { ProviderConfigStore(this) }

    /** OpenAI-compatible client — provider calls ke liye (Kadam 2). */
    val openAiClient: OpenAiClient by lazy { OpenAiClient() }

    /** Tool registry — `memory` tool Kadam 4 se; baaki Kadam 5 me. */
    val toolRegistry: ToolRegistry by lazy {
        ToolRegistry().also { registry ->
            registry.register(MemoryTool(memoryManager))
        }
    }

    /** Built-in memory store — file-backed MEMORY.md/USER.md (Kadam 4). */
    val memoryStore: MemoryStore by lazy { MemoryStore(this) }

    /** Memory ka turn-chakkar — prefetch → prompt → commit (Kadam 4). */
    val memoryManager: MemoryManager by lazy { MemoryManager(memoryStore) }

    /** Session jeevan — fork/rename/search (Kadam 4). */
    val sessionManager: SessionManager by lazy { SessionManager(sessionDb.sessionDao()) }

    /** Agent loop (dimag) — FINAL_PLAN Kadam 3 + Kadam 4 memory wiring. */
    val hermesAgent: HermesAgent by lazy {
        HermesAgent(
            sessionDao = sessionDb.sessionDao(),
            openAiClient = openAiClient,
            providerKeyStore = providerKeyStore,
            providerConfigStore = providerConfigStore,
            toolRegistry = toolRegistry,
            memoryManager = memoryManager
        )
    }

    /** Port 8642 wala Ktor server (FINAL_PLAN Kadam 1) — HermesService chalata hai. */
    val apiServer: HermesApiServer by lazy {
        HermesApiServer(
            keyVerifier = serverKeyStore,
            providerKeyStore = providerKeyStore,
            providerConfigStore = providerConfigStore,
            openAiClient = openAiClient,
            agent = hermesAgent
        )
    }

    companion object {
        fun from(context: android.content.Context): HermesApp =
            context.applicationContext as HermesApp
    }
}
