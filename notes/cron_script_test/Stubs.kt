package com.hermes.agent.memory

/**
 * TEST STUB — sirf notes/cron_script_test ke liye.
 *
 * Asal EgressRedaction yaha compile nahi ho sakta (android.util.Log +
 * providers DTOs chahiye). Is test me script output me koi secret nahi
 * hota, isliye redact identity hai — asal redactor ki jaanch §3 wale
 * oracle (77/77 harness) me pehle se hai.
 */
object EgressRedaction {
    fun redactForEgress(text: String?): String = text ?: ""
}
