package com.hermes.agent.tools.environments

/**
 * Secret-scrub policy — PARITY_LIST §6c: "SSH environment" (remote_common ke saath).
 *
 * Asal roop: `tools/environments/local_env_policy.py` (pure data + predicates).
 *
 * Asal niyam (yaha bhi):
 * - Static blocklist akshar-ba-akshar wahi hai. Dynamic hisse (provider registry,
 *   OPTIONAL_ENV_VARS, bundled manifests) Android par us waqt ke registry se aate
 *   hain — [EnvPolicy] unhe injectable rakhta hai, hardcode nahi karta.
 * - `_is_provider_env_blocklisted` exact + case-folded match karta hai (Windows
 *   env block case-insensitive hota hai).
 * - `BUZZ_*` sirf terminal carve-out hai, context-gated (Buzz agent ho toh hi).
 */

/** Caller `_HERMES_FORCE_` prefix se blocklisted var ko force kar sakta hai. */
const val HERMES_PROVIDER_ENV_FORCE_PREFIX: String = "_HERMES_FORCE_"

/** Hermes-managed AWS inference credentials (sirf Bedrock bearer token). */
val AWS_SDK_CREDENTIAL_ENV_VARS: Set<String> = setOf("AWS_BEARER_TOKEN_BEDROCK")

/** Static provider/tool credential blocklist (asal `_STATIC_PROVIDER_ENV_BLOCKLIST`). */
val STATIC_PROVIDER_ENV_BLOCKLIST: Set<String> = setOf(
    "OPENAI_BASE_URL", "OPENAI_API_KEY", "OPENAI_API_BASE", "OPENAI_ORG_ID",
    "OPENAI_ORGANIZATION", "OPENROUTER_API_KEY", "ANTHROPIC_BASE_URL",
    "ANTHROPIC_API_KEY", "ANTHROPIC_TOKEN", "LLM_MODEL", "GOOGLE_API_KEY",
    "VERTEX_CREDENTIALS_PATH", "GOOGLE_APPLICATION_CREDENTIALS", "DEEPSEEK_API_KEY",
    "MISTRAL_API_KEY", "GROQ_API_KEY", "TOGETHER_API_KEY", "PERPLEXITY_API_KEY",
    "COHERE_API_KEY", "FIREWORKS_API_KEY", "XAI_API_KEY", "HELICONE_API_KEY",
    "PARALLEL_API_KEY", "FIRECRAWL_API_KEY", "FIRECRAWL_API_URL",
    "TELEGRAM_HOME_CHANNEL", "TELEGRAM_HOME_CHANNEL_NAME", "DISCORD_HOME_CHANNEL",
    "DISCORD_HOME_CHANNEL_NAME", "DISCORD_REQUIRE_MENTION",
    "DISCORD_FREE_RESPONSE_CHANNELS", "DISCORD_AUTO_THREAD", "SLACK_HOME_CHANNEL",
    "SLACK_HOME_CHANNEL_NAME", "SLACK_ALLOWED_USERS", "WHATSAPP_ENABLED",
    "WHATSAPP_MODE", "WHATSAPP_ALLOWED_USERS", "SIGNAL_HTTP_URL", "SIGNAL_ACCOUNT",
    "SIGNAL_ALLOWED_USERS", "SIGNAL_GROUP_ALLOWED_USERS", "SIGNAL_HOME_CHANNEL",
    "SIGNAL_HOME_CHANNEL_NAME", "SIGNAL_IGNORE_STORIES",
    "EMAIL_ADDRESS", "EMAIL_PASSWORD", "EMAIL_IMAP_HOST", "EMAIL_SMTP_HOST",
    "EMAIL_HOME_ADDRESS", "EMAIL_HOME_ADDRESS_NAME", "HERMES_DASHBOARD_SESSION_TOKEN",
    "GATEWAY_ALLOWED_USERS", "GH_TOKEN", "GITHUB_APP_ID", "GITHUB_APP_PRIVATE_KEY_PATH",
    "GITHUB_APP_INSTALLATION_ID", "MODAL_TOKEN_ID", "MODAL_TOKEN_SECRET",
    "DAYTONA_API_KEY", "GATEWAY_RELAY_ID", "GATEWAY_RELAY_SECRET",
    "GATEWAY_RELAY_DELIVERY_KEY", "VERCEL_OIDC_TOKEN", "VERCEL_TOKEN",
    "VERCEL_PROJECT_ID", "VERCEL_TEAM_ID",
    "NOUS_API_KEY", "QWEN_API_KEY",
    "HERMES_ANON_API_SECRET", "HERMES_DASHBOARD_BASIC_AUTH_PASSWORD",
    "HERMES_DASHBOARD_BASIC_AUTH_SECRET", "HERMES_DASHBOARD_DRAIN_SECRET",
    "HERMES_DASHBOARD_OIDC_CLIENT_SECRET", "HERMES_MEET_REALTIME_KEY",
)

/** Secrets the messaging adapters declare — hamesha present (read-in-code only). */
val ADAPTER_SECRET_ENV_ALWAYS: Set<String> = setOf(
    "MSGRAPH_CLIENT_SECRET", "MSGRAPH_WEBHOOK_CLIENT_STATE", "QQ_STT_API_KEY",
)

/**
 * Tier-1 secrets: har spawned subprocess se stripped, `inherit_credentials` par bhi
 * (static hissa; adapter secrets [EnvPolicy.adapterSecrets] se aate hain).
 */
val ALWAYS_STRIP_KEYS_STATIC: Set<String> = setOf(
    "GH_TOKEN", "GITHUB_TOKEN", "GITHUB_APP_ID", "GITHUB_APP_PRIVATE_KEY_PATH",
    "GITHUB_APP_INSTALLATION_ID",
    "TELEGRAM_BOT_TOKEN", "DISCORD_BOT_TOKEN", "SLACK_BOT_TOKEN", "SLACK_APP_TOKEN",
    "SLACK_SIGNING_SECRET", "GATEWAY_ALLOWED_USERS", "GATEWAY_ALLOW_ALL_USERS",
    "GATEWAY_RELAY_ID", "GATEWAY_RELAY_SECRET", "GATEWAY_RELAY_DELIVERY_KEY",
    "EMAIL_PASSWORD", "HERMES_DASHBOARD_SESSION_TOKEN",
    "HERMES_DASHBOARD_BASIC_AUTH_PASSWORD", "HERMES_DASHBOARD_BASIC_AUTH_SECRET",
    "HERMES_DASHBOARD_OIDC_CLIENT_SECRET", "HERMES_DASHBOARD_DRAIN_SECRET",
    "MODAL_TOKEN_ID", "MODAL_TOKEN_SECRET", "DAYTONA_API_KEY",
) + ADAPTER_SECRET_ENV_ALWAYS

/** Active-venv markers jo kabhi leak nahi karne chahiye. */
val ACTIVE_VENV_MARKER_VARS: List<String> = listOf("VIRTUAL_ENV", "CONDA_PREFIX", "PYTHONHOME")

/** First-party platform credential prefixes (sirf terminal scrub carve-out). */
val TERMINAL_FIRST_PARTY_ENV_PREFIXES: List<String> = listOf("BUZZ_")

/** Authorization-gate env names ki shape markers. */
val PROFILE_GATE_ENV_MARKERS: List<String> = listOf(
    "_ALLOWED_", "_ALLOW_ALL_", "_ALLOW_FROM", "_ALLOW_BOTS", "_ALLOW_PUBLIC_", "_IGNORED_CHANNELS",
    "_NO_THREAD_CHANNELS", "_FREE_RESPONSE_CHANNELS", "_BACKFILL_CHANNELS", "_GROUP_ALLOWED",
)

/** Gate owners jo `Platform` value nahi hain. */
val EXTRA_GATE_ENV_PREFIXES: Set<String> = setOf("GATEWAY", "QQ")

/**
 * Dynamic policy inputs — Android par registry/manifest se bhare jate hain.
 * [extraBlocked]: provider registry + OPTIONAL_ENV_VARS se derived names.
 * [adapterSecrets]: messaging adapter manifests ke declared secrets.
 * [registeredAdapterSecrets]: current profile scope me registered adapters ke secrets.
 * [gatePrefixes]: platform gate owners (Platform values + bundled plugins + registered).
 * [buzzTerminalContextActive]: is process/session Buzz agent ke roop me chal raha hai.
 */
class EnvPolicy(
    val extraBlocked: Set<String> = emptySet(),
    val adapterSecrets: Set<String> = ADAPTER_SECRET_ENV_ALWAYS,
    val registeredAdapterSecrets: Set<String> = emptySet(),
    val gatePrefixes: Set<String> = emptySet(),
    val buzzTerminalContextActive: () -> Boolean = { false },
) {
    /** Asal `_HERMES_PROVIDER_ENV_BLOCKLIST` = static + registry-derived + adapter secrets. */
    val providerEnvBlocklist: Set<String>
        get() = STATIC_PROVIDER_ENV_BLOCKLIST + extraBlocked + adapterSecrets

    fun isProviderEnvBlocklisted(name: String, registered: Set<String>? = null): Boolean {
        val upper = name.uppercase()
        if (name in providerEnvBlocklist || upper in providerEnvBlocklist) return true
        return upper in (registered ?: registeredAdapterSecrets)
    }

    fun isTerminalFirstPartyEnv(name: String): Boolean =
        matchesTerminalFirstPartyPrefix(name) && buzzTerminalContextActive()
}

/** Hermes-internal secrets — dynamic names jo static blocklist enumerate nahi kar sakti. */
fun isHermesInternalSecret(key: String): Boolean {
    val upper = key.uppercase()
    if (upper.startsWith("AUXILIARY_") && (upper.endsWith("_API_KEY") || upper.endsWith("_BASE_URL"))) return true
    return upper.startsWith("GATEWAY_RELAY_") &&
        (upper.endsWith("_SECRET") || upper.endsWith("_KEY") || upper.endsWith("_TOKEN"))
}

/** Pure name check (`BUZZ_*`), context se independent — snapshot exclusion conservative rehti hai. */
fun matchesTerminalFirstPartyPrefix(name: String): Boolean =
    TERMINAL_FIRST_PARTY_ENV_PREFIXES.any { name.uppercase().startsWith(it) }

/**
 * Platform authorization gate? (`DISCORD_ALLOWED_CHANNELS`, `TELEGRAM_ALLOW_ALL_USERS`...)
 * Gate = platform prefix + gate-shaped suffix; `HERMES_*` kabhi nahi.
 */
fun isProfileGateEnv(name: String, prefixes: Set<String>? = null): Boolean {
    val upper = name.uppercase()
    if (upper.startsWith("HERMES_") || upper.startsWith("_")) return false
    if (PROFILE_GATE_ENV_MARKERS.none { it in upper }) return false
    val owned = prefixes ?: EXTRA_GATE_ENV_PREFIXES
    return owned.any { upper.startsWith(it + "_") }
}

/** [env] se har authorization gate hata do (in place, asal jaisa). */
fun stripProfileGateEnv(env: MutableMap<String, String>, prefixes: Set<String>? = null): MutableMap<String, String> {
    val owned = prefixes ?: EXTRA_GATE_ENV_PREFIXES
    val keys = env.keys.filter { isProfileGateEnv(it, owned) }
    for (key in keys) env.remove(key)
    return env
}
