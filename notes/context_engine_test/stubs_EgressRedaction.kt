package com.hermes.agent.memory

/**
 * HARNESS-ONLY stub — `EgressRedaction` ka khada roop.
 *
 * Production code (`ContextEngine.kt`) asal `EgressRedaction.kt` ko
 * import karta hai, jo `android.util.Log` khinchta hai aur standalone
 * kotlinc harness me compile nahi hota. Is test me redact identity hai:
 * test inputs me koi raaz/URL-credential nahi hota (redaction khud
 * EgressRedaction ke apne port ke waqt oracle-tested hai); yaha sirf
 * `sanitizeMemoryContext` ka strip + elide hissa jaancha jata hai.
 */
object EgressRedaction {
    fun redactSensitiveText(text: String, force: Boolean = false): String = text
}
