package com.hermes.agent.gateway.platforms.qqbot

// QQBot constants — asal `gateway/platforms/qqbot/constants.py`
// (QQBOT_VERSION 1.1.0) ka Android roop. Koi secret yahan nahi —
// app_id / client_secret sirf user-saved config/Keystore se aate hain.

/** Adapter package version — asal `QQBOT_VERSION`. */
const val QQBOT_VERSION = "1.1.0"

/** Portal host — `QQ_PORTAL_HOST` se badla ja sakta hai (onboarding). */
const val QQBOT_DEFAULT_PORTAL_HOST = "q.qq.com"

/** REST base — asal `API_BASE` (`api.sgroup.qq.com`). */
const val QQBOT_API_BASE = "https://api.sgroup.qq.com"

/** Token endpoint — asal `TOKEN_URL`. */
const val QQBOT_TOKEN_URL = "https://bots.qq.com/app/getAppAccessToken"

/** Gateway URL path — asal `GATEWAY_URL_PATH`. */
const val QQBOT_GATEWAY_URL_PATH = "/gateway"

/** Onboarding paths — asal `ONBOARD_CREATE_PATH` / `ONBOARD_POLL_PATH`. */
const val QQBOT_ONBOARD_CREATE_PATH = "/lite/create_bind_task"
const val QQBOT_ONBOARD_POLL_PATH = "/lite/poll_bind_result"

/** QR URL template — asal `QR_URL_TEMPLATE`. */
const val QQBOT_QR_URL_TEMPLATE =
    "https://q.qq.com/qqbot/openclaw/connect.html?task_id={task_id}&_wv=2&source=hermes"

/** Default REST timeout — asal `DEFAULT_API_TIMEOUT` (30s). */
const val QQBOT_DEFAULT_API_TIMEOUT_SECONDS = 30L

/** File upload timeout — asal `FILE_UPLOAD_TIMEOUT` (120s). */
const val QQBOT_FILE_UPLOAD_TIMEOUT_SECONDS = 120L

/** WS connect timeout — asal `CONNECT_TIMEOUT_SECONDS` (20s). */
const val QQBOT_CONNECT_TIMEOUT_SECONDS = 20L

/** Reconnect backoff — asal `RECONNECT_BACKOFF` (seconds). */
val QQBOT_RECONNECT_BACKOFF_SECONDS: List<Long> = listOf(2, 5, 10, 30, 60)

/** Max reconnect koshish — asal `MAX_RECONNECT_ATTEMPTS` (100). */
const val QQBOT_MAX_RECONNECT_ATTEMPTS = 100

/** Rate-limit (4008) wait — asal `RATE_LIMIT_DELAY` (60s). */
const val QQBOT_RATE_LIMIT_DELAY_SECONDS = 60L

/** Quick-disconnect pehchan — asal `QUICK_DISCONNECT_THRESHOLD` (5s). */
const val QQBOT_QUICK_DISCONNECT_THRESHOLD_SECONDS = 5.0

/** Max quick disconnect — asal `MAX_QUICK_DISCONNECT_COUNT` (3). */
const val QQBOT_MAX_QUICK_DISCONNECT_COUNT = 3

/** Onboarding poll gap — asal `ONBOARD_POLL_INTERVAL` (2s). */
const val QQBOT_ONBOARD_POLL_INTERVAL_MILLIS = 2000L

/** Onboarding API timeout — asal `ONBOARD_API_TIMEOUT` (10s). */
const val QQBOT_ONBOARD_API_TIMEOUT_SECONDS = 10L

/** Max message length — asal `MAX_MESSAGE_LENGTH` (4000). */
const val QQBOT_MAX_MESSAGE_LENGTH = 4000

/** Dedup window — asal `DEDUP_WINDOW_SECONDS` (300s). */
const val QQBOT_DEDUP_WINDOW_SECONDS = 300L

/** Dedup cap — asal `DEDUP_MAX_SIZE` (1000). */
const val QQBOT_DEDUP_MAX_SIZE = 1000

/** QQ message types — asal `MSG_TYPE_*`. */
const val QQBOT_MSG_TYPE_TEXT = 0
const val QQBOT_MSG_TYPE_MARKDOWN = 2
const val QQBOT_MSG_TYPE_INPUT_NOTIFY = 6
const val QQBOT_MSG_TYPE_MEDIA = 7

/** QQ media file types — asal `MEDIA_TYPE_*`. */
const val QQBOT_MEDIA_TYPE_IMAGE = 1
const val QQBOT_MEDIA_TYPE_VIDEO = 2
const val QQBOT_MEDIA_TYPE_VOICE = 3
const val QQBOT_MEDIA_TYPE_FILE = 4

// ---- WebSocket opcodes (asal adapter.py `_dispatch_payload`) ----

/** Op 0 dispatch, 1 heartbeat, 2 identify, 6 resume, 7 reconnect, 9 invalid session, 10 hello, 11 heartbeat ACK. */
const val QQBOT_OP_DISPATCH = 0
const val QQBOT_OP_HEARTBEAT = 1
const val QQBOT_OP_IDENTIFY = 2
const val QQBOT_OP_RESUME = 6
const val QQBOT_OP_RECONNECT = 7
const val QQBOT_OP_INVALID_SESSION = 9
const val QQBOT_OP_HELLO = 10
const val QQBOT_OP_HEARTBEAT_ACK = 11

// ---- Intents (asal `_send_identify` comment) ----
// C2C_GROUP_AT_MESSAGES | PUBLIC_GUILD_MESSAGES | DIRECT_MESSAGE | INTERACTION.

/** Intent bit 25 — C2C / group @-messages. */
const val QQBOT_INTENT_C2C_GROUP_AT_MESSAGES = 1 shl 25

/** Intent bit 30 — public guild messages. */
const val QQBOT_INTENT_PUBLIC_GUILD_MESSAGES = 1 shl 30

/** Intent bit 12 — direct (guild DM) messages. */
const val QQBOT_INTENT_DIRECT_MESSAGE = 1 shl 12

/** Intent bit 26 — interactions (button clicks). */
const val QQBOT_INTENT_INTERACTION = 1 shl 26

/** Identify me bheje jaane wale intents ka jod — asal `(1<<25)|(1<<30)|(1<<12)|(1<<26)`. */
const val QQBOT_IDENTIFY_INTENTS =
    QQBOT_INTENT_C2C_GROUP_AT_MESSAGES or QQBOT_INTENT_PUBLIC_GUILD_MESSAGES or
        QQBOT_INTENT_DIRECT_MESSAGE or QQBOT_INTENT_INTERACTION

// ---- WS close codes (asal `_FATAL_CLOSE_CODES` / `_SESSION_INVALID_CLOSE_CODES`) ----

/** Fatal close codes — dobara connect karna bekar hai (code to wajah). */
val QQBOT_FATAL_CLOSE_CODES: Map<Int, String> = mapOf(
    4001 to "invalid opcode",
    4002 to "invalid payload",
    4010 to "invalid shard",
    4011 to "sharding required",
    4012 to "invalid API version",
    4013 to "invalid intent",
    4014 to "intent not authorized",
    4914 to "offline/sandbox-only",
    4915 to "banned"
)

/** Session-invalid codes — session saaf karke dobara Identify (4009 jaan-bujh kar nahi hai: resumable hai). */
val QQBOT_SESSION_INVALID_CLOSE_CODES: Set<Int> =
    setOf(4006, 4007) + (4900 until 4914).toSet()

/** Token galat — asal 4004 (token refresh karke reconnect). */
const val QQBOT_CLOSE_INVALID_TOKEN = 4004

/** Rate limited — asal 4008 (60s ruk kar reconnect). */
const val QQBOT_CLOSE_RATE_LIMITED = 4008

// ---- Inbound dispatch types (asal `_INBOUND_HANDLERS`) ----

/** Inbound WS dispatch `t` values — handler mapping asal jaisi hai. */
val QQBOT_INBOUND_EVENT_TYPES: Set<String> = setOf(
    "C2C_MESSAGE_CREATE",
    "GROUP_AT_MESSAGE_CREATE",
    "GUILD_MESSAGE_CREATE",
    "GUILD_AT_MESSAGE_CREATE",
    "DIRECT_MESSAGE_CREATE"
)

// ---- Typing (asal `_TYPING_INPUT_SECONDS` / `_TYPING_DEBOUNCE_SECONDS`) ----

/** Typing indicator dikhane ki muddat — asal 60s. */
const val QQBOT_TYPING_INPUT_SECONDS = 60

/** Typing dobara bhejne se pehle ka gap — asal 50s. */
const val QQBOT_TYPING_DEBOUNCE_SECONDS = 50L

/** Approval prompt timeout — asal `_APPROVAL_TIMEOUT_SECONDS` (300s, gateway default). */
const val QQBOT_APPROVAL_TIMEOUT_SECONDS = 300

/** Reconnect wait — asal `_RECONNECT_WAIT_SECONDS` (15s). */
const val QQBOT_RECONNECT_WAIT_SECONDS = 15.0

/** Reconnect poll gap — asal `_RECONNECT_POLL_INTERVAL` (0.5s). */
const val QQBOT_RECONNECT_POLL_INTERVAL_MILLIS = 500L

/** Voice extensions — asal `_VOICE_EXTENSIONS`. */
val QQBOT_VOICE_EXTENSIONS: Set<String> = setOf(
    ".silk", ".amr", ".mp3", ".wav", ".ogg", ".m4a", ".aac", ".speex", ".flac"
)

/** Audio URL extensions — asal `_AUDIO_URL_EXTENSIONS` (voice cache ke liye). */
val QQBOT_AUDIO_URL_EXTENSIONS: Set<String> = setOf(
    ".silk", ".amr", ".mp3", ".wav", ".ogg", ".m4a", ".aac", ".flac"
)
