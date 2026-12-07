package com.hermes.agent

import android.app.Application
import com.hermes.agent.core.SessionDB
import com.hermes.agent.gateway.HermesApiServer
import com.hermes.agent.gateway.ServerKeyStore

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

    /** Port 8642 wala Ktor server (FINAL_PLAN Kadam 1) — HermesService chalata hai. */
    val apiServer: HermesApiServer by lazy { HermesApiServer(keyVerifier = serverKeyStore) }

    companion object {
        fun from(context: android.content.Context): HermesApp =
            context.applicationContext as HermesApp
    }
}
