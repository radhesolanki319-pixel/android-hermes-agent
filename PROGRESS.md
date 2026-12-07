# PROGRESS — Android Hermes Agent (FINAL_PLAN ke 9 kadam)

*Har run is file ko update karta hai: kya ho gaya, kya bacha, kya atka hai.
Repo: `radhesolanki319-pixel/android-hermes-agent` — code `project-repo/app-src/` me.
Yeh file `own-app-lab/PROGRESS.md` (asal) aur `project-repo/PROGRESS.md`
(meel — GitHub par bhi dikhe) dono jagah ek jaisi rakhi jati hai.*

## Haal (2026-12-08 ~03:55 IST)

- **Chal raha kadam: Kadam 4** — Memory + Session poora roop — code poora, phone-saboot baaki.
- **Is run (2026-12-08 ~03:55 IST) — Kadam 4 poora (code):**
  - ⭐ **Khula sawal #2 PAKKA (memory file ya DB):** `tools/memory_tool_store.py`
    poora padha — built-in memory store **file-backed hai, DB nahi**:
    `MEMORY.md` / `USER.md` files (hermes home ke memory dir me),
    entries `\n§\n` delimiter se judi, budgets memory 2200 / user 1375
    chars, snapshot load-time par freeze, block headers "MEMORY (your
    personal notes)" / "USER PROFILE (who the user is)". **Isse FINAL_PLAN
    §2 ka "Room table" wala andaza sudhra** — Kotlin me bhi file-wala
    store bana hai, Room table nahi (migration bhi isi se seedha hai).
  - ⭐ **Khula sawal #5 PAKKA (phone par kaun sa memory provider):**
    default config me `memory.provider` khaali hai — **"Empty = built-in
    only"** (`hermes_cli/config_defaults.py`). Bahari providers
    (holographic/byterover/retaindb) ke liye saaf config chahiye hoti
    hai; default haalat me phone par built-in hi chalta hai. Phone ki
    asal config ka bridge se verify Kadam 9 me hoga — blocker nahi.
  - `memory/MemoryStore.kt` (naya): file-backed store hu-ba-hu —
    add/replace/remove/batch (all-or-nothing, aakhri-haalat budget),
    exact-match pehle phir typography-folded substring match, ambiguous
    galti, drift guard (.bak snapshot), per-turn consolidation-failure
    cap 3 (TERMINAL natija), frozen snapshot, halka threat scan
    (prompt-injection markers; poori list BAAD ME), atomic write,
    Mutex lock (ek-process app).
  - `memory/MemoryGuidance.kt` (naya): `build_memory_guidance` ka text
    akshar-dar-akshar (skill_manage_available=false — skill likhna
    BAAD ME, Kadam 6).
  - `memory/MemoryManager.kt` (naya): turn-chakkar — beginTurn
    (snapshot taaza + failure budget reset + nudge counter), prompt ke
    volatile hisse me guidance + memory/user blocks, commitTurn, har
    10ve user turn par nudge (asal `_tick_memory_nudge`, interval 10).
  - `memory/MemoryTool.kt` (naya): `memory` tool — add/replace/remove/
    batch/resolve_batch (dry-run), JSON string natija. Write-approval
    default off hai (asal config), isliye seedha likhta hai; staged
    path Kadam 5 ke ApprovalGate se judenge.
  - `memory/MemoryMigration.kt` (naya): purani MEMORY.md/USER.md import
    (InputStream se — Android par dusri app ki private files seedha
    nahi milti, user share/export karke dega; UI Kadam 7 settings me).
    Kabhi reset nahi, dedupe, over-budget entries chhodi jati hain.
  - `core/SessionDB.kt`: FTS5 `messagesFts` (contentEntity=messages;
    tokenizer unicode61 — asal trigram se farak note hai), WAL mode,
    DAO me updateTitle/deleteSession/countMessages/searchMessages/
    searchMessagesInSession. **Schema version abhi bhi 1** — v1 DB kisi
    phone par bana hi nahi (koi APK release nahi), isliye v1 me hi FTS
    joda; pehli release ke baad Migration zaroori hoga.
  - `core/SessionManager.kt` (naya): fork/branch (messages copy,
    parentSessionId), rename, end, delete, FTS5 search (saare sessions
    + ek session me).
  - `agent/HermesAgent.kt`: turn me memory wiring — beginTurn, memory
    blocks + guidance + nudge effective system prompt me (session hash
    sirf base prompt par), commitTurn finalize me. Memory ki gadbad turn
    ko kabhi nahi rokti (try/catch → base prompt).
  - `HermesApp.kt`: memoryStore + memoryManager + sessionManager lazy;
    `memory` tool registry me registered; agent ko memoryManager diya.
  - Khud jaanch: saari nayi/badli files dobara padhi — MemoryStore ki
    pehli draft me do galti pakdi aur file dobara saaf likhi (Pair/
    Triple wala mutate natija, edit ka galat return type); braces
    balanced; grep se pakka kiya code me koi baked key nahi hai, aur
    Kadam 4 ka koi TODO baaki nahi. **Local compile nahi ho sakta (VM
    par Gradle daemon nahi chalta — pakki baat); compile ki jaanch CI
    par hogi jab workflow lagega.**
  - Raat ka run — user ko update nahi bheja (21:30–06:30 chup); subah
    wala run raat ki pragati ek saath batayega.

- **Chal raha kadam: Kadam 3** — Agent loop (dimag) — code poora, phone-saboot baaki.
- **Is run (2026-12-08 ~02:00 IST) — Kadam 3 poora (code):**
  - `agent/RetryPolicy.kt` (naya): retry neeti data ke roop me — 429 par
    2s/5s/10s backoff (3 baar), 401/403/400 par turant rukna, 5xx/network
    par 2 retry, khaali jawab par 1 retry; kata hua jawab (length) par
    retry nahi, `truncated` nishan.
  - `agent/ModelSelection.kt` (naya): precedence jaali hu-ba-hu —
    request > session override (metadataJson) > config; route lock nahi
    (ek-process app); kahin se bhi provider/model na mile toh saaf
    galti, chupke se default nahi. Reasoning config profile se.
  - `agent/TurnCompressor.kt` (naya): compression Tier 1, bina kharche —
    24k tokens ya 40 messages se upar ho toh purane tool results kaate
    jate hain; system prompt aur aakhri 12 messages kabhi nahi kat-te.
  - `agent/HermesAgent.kt` (dobara likha): poora turn loop — session
    Mutex lock (ek session, ek turn), session banana + system prompt
    hash, user message turant bachana, history DB se, model call (retry
    ke saath), tool round (local dispatch; anjaana/band tool par galti
    ka text model ko wapas), finalize (usage hisaab + TurnResult:
    Completed/Partial/Failed). `cancelTurn` bhi hai (InterruptBus ka
    chhota roop; poora Kadam 5 me). Purana chhota `runConversation`
    darwaza bhi barkarar hai.
  - `providers/OpenAiClient.kt`: `ChatCompletionRequest` me `tools`
    field + `ToolDefinitionDto`/`FunctionDefinitionDto` jode.
  - `tools/ToolRegistry.kt`: `definitions()` — model ko bhejne wale
    function-calling definitions; `ToolHandler.description` joda.
  - `gateway/HermesApiServer.kt`: `/v1/chat/completions` ka 501 hatakar
    asal handler — body se aakhri user message + model + session_id
    (ya `X-Hermes-Session-Id` header, ya naya UUID); stream:true par
    saaf 400 (streaming BAAD ME); chunav ki kami par 400, baaki fail
    par 502; jawab OpenAI-andaaz (choices + usage).
  - `HermesApp.kt`: `toolRegistry` + `hermesAgent` lazy, server ko diye.
  - Khud jaanch: saari 8 files dobara padhi — do galti pakdi aur
    sudhaari (duplicate `Json` import; `Job?` nullability); braces
    balanced; grep se pakka kiya code me koi baked key nahi hai, aur
    Kadam 3 ka koi TODO baaki nahi. **Local compile nahi ho sakta (VM
    par Gradle daemon nahi chalta — pakki baat); compile ki jaanch CI
    par hogi jab workflow lagega.**
  - Raat ka run — user ko update nahi bheja (21:30–06:30 chup); subah
    wala run raat ki pragati ek saath batayega.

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
| 3 — Agent loop (dimag) | 🔶 Chal raha | **Code poora** — turn loop, retry neeti, compression Tier 1, precedence jaali, `/v1/chat/completions` asal handler. Bacha: **phone par asal saboot** (mock model se poora turn test + asal model se tool maangne wala sawal + lambi baat par compression) — CI build ke baad. Streaming abhi nahi (stream:true par saaf 400). |
| 4 — Memory + Session poora roop | 🔶 Chal raha | **Code poora** — file-backed MEMORY.md/USER.md store (khula sawal #2/#5 pakke: file-backed; default built-in only), memory_guidance hu-ba-hu, turn-chakkar (prefetch → prompt → commit), `memory` tool, migration, FTS5 search + WAL, session fork/rename/search. Bacha: **phone par asal saboot** (restart par yaadein wapas + ek session ki yaad dusre me na ghuse + FTS5 search) — CI build ke baad. **Agli baari ka kaam Kadam 5 hai.** |
| 5 — Tools (auzaar) | ⬜ Shuru nahi | ToolRegistry + 6 Android tools (CameraManager torch — PowerManager NAHI), ApprovalGate, InterruptBus. Display tool NAHI banega. **Agli baari ka kaam.** |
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

- Kadam 5 shuru karo: ToolRegistry + toolsets wali chhaant; file wala
  tool; Android ke 6 tools seedhe APIs se (torch → CameraManager,
  PowerManager NAHI; display tool NAHI banega); ApprovalGate ka Android
  roop (memory tool ki staged writes yahi se judengi); InterruptBus
  (chal rahe turn ko rokna — HermesAgent me `cancelTurn` ka chhota roop
  pehle se hai).
- Kadam 1–4 ka phone-saboot WAITING_USER #1 (workflow) par atka rahega —
  uska intezaar kiye bina Kadam 5 aage badhega.
- Kadam 4 ka phone-saboot bhi wahi atka hai (upar dekho).

## Run log (chhota)

- 2026-12-08 ~00:30 IST — FINAL_PLAN pakka (commit `955d1eb`).
- 2026-12-08 ~00:46 IST — Kadam 1 skeleton push (commit `5b64535`, 18 files).
- 2026-12-08 ~00:47 IST — Kadam 1 auth hissa: ServerKeyStore + /v1/* 401
  jaanch + key copy button (is run).
- 2026-12-08 ~00:55 IST — Kadam 2 code poora: ProviderProfile contract +
  custom/freellmapi/openrouter profiles + OpenAiClient + ProviderKeyStore
  + /v1/models wiring (is run). Raat ka run — user ko update nahi bheja
  (21:30–06:30 chup); subah wala run raat ki pragati ek saath batayega.
- 2026-12-08 ~02:00 IST — Kadam 3 code poora: agent loop (turn context
  → retry wali model call → tool round → compression Tier 1 → finalize)
  + precedence jaali + `/v1/chat/completions` asal handler (is run).
  Raat ka run — user ko update nahi bheja; subah wala run batayega.
- 2026-12-08 ~03:55 IST — Kadam 4 code poora: khula sawal #2/#5 pakke
  (memory file-backed MEMORY.md/USER.md hai; default provider built-in
  only) + file-backed MemoryStore + memory_guidance hu-ba-hu + turn-
  chakkar + `memory` tool + migration + FTS5 search/WAL + session
  fork/rename/search (is run). Raat ka run — user ko update nahi bheja;
  subah wala run batayega.
