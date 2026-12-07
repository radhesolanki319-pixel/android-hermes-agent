# PROGRESS — Android Hermes Agent (FINAL_PLAN ke 9 kadam)

*Har run is file ko update karta hai: kya ho gaya, kya bacha, kya atka hai.
Repo: `radhesolanki319-pixel/android-hermes-agent` — code `project-repo/app-src/` me.
Yeh file `own-app-lab/PROGRESS.md` (asal) aur `project-repo/PROGRESS.md`
(meel — GitHub par bhi dikhe) dono jagah ek jaisi rakhi jati hai.*

## Haal (2026-12-08 ~00:55 IST)

- **Chal raha kadam: Kadam 2** — Provider layer (code poora, phone-saboot baaki).
- **Is run (2026-12-08 ~00:55 IST) — Kadam 2 poora (code):**
  - `gateway/KeystoreCrypto.kt` (naya): AES-256-GCM encrypt/decrypt ka shared
    helper — Kadam 1 ka crypto `ServerKeyStore` se yaha nikala gaya (wahi
    prefs, wahi alias, wahi vyavhaar; Kadam 1 ka code dobara padh kar
    pakka kiya). Server key aur provider keys ke alias alag-alag hain.
  - `providers/ModelProvider.kt`: poora `ProviderProfile` contract —
    id/displayName/aliases/defaultBaseUrl/fallbackModels/
    supportedReasoningEfforts + `defaultReasoningConfig` +
    `buildChatExtras` + `fetchModels`; `clampEffort` (ultra → max,
    anjaana effort → neeche wala supported); band registry
    (`ProviderRegistry.find` id/alias se, case-insensitive). Koi default
    provider/model/key nahi.
  - `providers/ProviderProfiles.kt` (naya): teen profiles, asal Python se
    hu-ba-hu — `custom` (base URL user-configured; Mistral par reasoning
    field nahi, Groq par low/medium/high clamp, Ollama par think=false +
    num_ctx), `freellmapi` (base freellmapi-backup, 15 flagship models
    ki fallback list wahi kram me, reasoning_effort top-level),
    `openrouter` (base openrouter.ai/api/v1, reasoning passthrough).
    ⚠️ Asal plugin ki baked fallback key yaha **nahi daali** — dafan hai.
  - `providers/OpenAiClient.kt` (naya): OkHttp + kotlinx-serialization —
    `fetchModels` (GET /models, 8s timeout, gadbad par null),
    `chatCompletion` (POST /chat/completions, HTTP error par
    `OpenAiClientException` status ke saath), `chatCompletionStream`
    (SSE Flow, `[DONE]` par khatm, kharab chunk chhoda jata hai).
    Koi nayi dependency nahi (OkHttp/serialization pehle se hain).
  - `providers/ProviderKeyStore.kt` (naya): provider keys Keystore me
    (per-provider encrypt, alias "hermes_provider_keys"); key sirf user
    dega, na ho toh null — koi fallback nahi. `ProviderConfigStore`:
    selected provider/model/baseUrl override (saaf prefs) — teeno
    pehli baar null, koi default nahi.
  - `gateway/HermesApiServer.kt`: `/v1/models` ab registry se asal list
    deta hai — provider chuna ho toh live fetch (Keystore key se, na mile
    toh fallback); koi provider chuna na ho toh saare profiles ki
    fallback lists (FreeLLMAPI ki 15 models). `/v1/chat/completions`
    abhi bhi 501 (Kadam 3).
  - `HermesApp.kt`: providerKeyStore + providerConfigStore + openAiClient
    lazy, server ko diye gaye.
  - Khud jaanch: saari 8 files dobara padhi — ek galti pakdi aur sudhaari
    (Serializable import galti se replace ho gaya tha, wapas lagaya);
    braces balanced; grep se pakka kiya code me koi baked key value nahi
    hai. **Local compile nahi ho sakta (VM par Gradle daemon nahi
    chalta — pakki baat); compile ki jaanch CI par hogi jab workflow lagega.**

- **Chal raha kadam: Kadam 1** — Dhaancha + 8642 server + pehla chat round-trip.
- Skeleton pehle se push hai (commit `5b64535`): Ktor CIO server 8642,
  Room SessionDB (chhota schema), foreground service, MainActivity health check.
- **Is run (2026-12-08 ~00:47 IST) — Kadam 1 ka baaki auth hissa poora:**
  - `gateway/ServerKeyStore.kt` (naya): server key Android Keystore me —
    32 random bytes, AES-256-GCM se encrypt, private SharedPreferences me;
    pehli baar banti hai, phir wahi wapas milti hai (key kabhi reset nahi).
    Constant-time jaanch (SHA-256 + `MessageDigest.isEqual`), chhoti key
    mana hai, kharab data par nayi key banti hai. Koi nayi dependency nahi.
  - `gateway/HermesApiServer.kt`: har `/v1/*` request par
    `Authorization: Bearer <key>` ki jaanch (Ktor intercept, routing se
    pehle); galat/missing key par 401 + OpenAI-andaaz
    `{"error": {"type": "invalid_api_key"}}`. `/health` khula hai (liveness).
    Server start hote hi key bani hui pakki hoti hai (`ensureKeyExists`).
  - `HermesApp.kt`: `serverKeyStore` lazy + server ko verifier diya.
  - `MainActivity.kt`: "Server key copy karo" button — key clipboard me,
    screen par sirf pehle 6 akshar (bina iske Kadam 1 ka saboot-test ho hi
    nahi sakta).
  - Khud jaanch: teeno badli files dobara padhi — constructor wiring,
    imports, intercept order, GCM/Keystore istemal sahi; koi Kadam-1 TODO
    baaki nahi. **Local compile nahi ho sakta (VM par Gradle daemon nahi
    chalta — pakki baat); compile ki jaanch CI par hogi jab workflow lagega.**
  - Koi API key code/file me nahi likhi; koi provider/model default nahi.

## Kadam-dar-kadam halat

| Kadam | Halat | Kya ho gaya / kya bacha |
|---|---|---|
| 1 — Dhaancha + 8642 server + pehla chat round-trip | 🔶 Chal raha | Dhaancha + Room schema + Ktor server + Keystore auth — **code poora**. Bacha: **phone par asal saboot** (`/health` + key ke saath `/v1/models` + galat key par 401) — CI build ke baad. `/v1/chat/completions` ka asal handler Kadam 3 me aayega (abhi saaf 501). |
| 2 — Provider layer | 🔶 Chal raha | **Code poora** — contract + 3 profiles + OkHttp client + Keystore key storage + /v1/models wiring. Bacha: **phone par asal saboot** (FreeLLMAPI se live model list + model-call) — CI build + key entry UI (Kadam 7 settings) ke baad. |
| 3 — Agent loop (dimag) | ⬜ Shuru nahi | Turn loop, retry neeti, compression Tier 1, precedence jaali (request > session > config). **Agli baari ka kaam.** |
| 4 — Memory + Session poora roop | ⬜ Shuru nahi | Session jeevan, FTS5 search, memory store + tool, `memory_guidance` hu-ba-hu. Pehle khula sawal #2/#5 (memory file ya DB, kaun sa provider tha) pakka karna hoga. |
| 5 — Tools (auzaar) | ⬜ Shuru nahi | ToolRegistry + 6 Android tools (CameraManager torch — PowerManager NAHI), ApprovalGate, InterruptBus. Display tool NAHI banega. |
| 6 — Skills (sirf padhna) | ⬜ Shuru nahi | Skill reader + frontmatter + `skill_view` tool. |
| 7 — Persona | ⬜ Shuru nahi | Settings + `persona.yaml`/SOUL.md import + Gemini-3-only saaf on/off config. |
| 8 — Background kaam | ⬜ Shuru nahi | WorkManager/AlarmManager cron badlav. |
| 9 — Aakhri jaanch | ⬜ Shuru nahi | `HERMES_TEST_REPORT.md` — 8642 round-trip asal phone par, Jenna se jod kar. |

## WAITING_USER (side karke baaki kaam chalta rahega)

1. **GitHub workflow file (`.github/workflows/build.yml`)** — CI build ke liye
   chahiye. Token ke paas workflow scope nahi hai, aur Muse GitHub App ke
   paas bhi workflow permission nahi hai — file sirf web UI se, user ke tap
   se lagegi. Iske bina APK/build ki jaanch nahi ho sakti; code-kaam is par
   nahi rukta.
2. **App ka naam aur package** — user tay karega (FINAL_PLAN §1). Abhi
   placeholder `com.hermes.agent` / "Hermes Agent" hai; badalna asaan rakha
   hai (ek jagah namespace + applicationId, har file ki `package` line).

## Agli baari (next run)

- Kadam 3 shuru karo: agent loop (`HermesAgent.runConversation`) —
  turn context → OpenAiClient se model call (retry neeti: rate-limit /
  auth-fail / khali-jawab ke alag ilaaj) → tool round (abhi ToolRegistry
  stub se) → compression Tier 1 → finalize (jawab + session save);
  model/provider chunne ki precedence jaali (request > session > config)
  hu-ba-hu (notes/gateway §5). `/v1/chat/completions` ka 501 hatakar
  asal handler jodo.
- Kadam 2 ka phone-saboot WAITING_USER #1 (workflow) par atka rahega —
  uska intezaar kiye bina Kadam 3 aage badhega.
- Kadam 1 ka phone-saboot bhi wahi atka hai (upar dekho).

## Run log (chhota)

- 2026-12-08 ~00:30 IST — FINAL_PLAN pakka (commit `955d1eb`).
- 2026-12-08 ~00:46 IST — Kadam 1 skeleton push (commit `5b64535`, 18 files).
- 2026-12-08 ~00:47 IST — Kadam 1 auth hissa: ServerKeyStore + /v1/* 401
  jaanch + key copy button (is run).
- 2026-12-08 ~00:55 IST — Kadam 2 code poora: ProviderProfile contract +
  custom/freellmapi/openrouter profiles + OpenAiClient + ProviderKeyStore
  + /v1/models wiring (is run). Raat ka run — user ko update nahi bheja
  (21:30–06:30 chup); subah wala run raat ki pragati ek saath batayega.
