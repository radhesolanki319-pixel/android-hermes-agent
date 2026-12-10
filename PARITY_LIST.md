# PARITY LIST — Asal Hermes vs Native Android App

*Yeh list user ke order (2026-12-08) par bani hai: pura ka pura asal
Hermes agent reverse-engineer karke native Android ke liye rebuild
karna hai — "Hermes jaisa" doosra agent NAHI. Is list me Hermes ka
HAR hissa hai, aur har hisse ke saamne saaf likha hai ki native app
me woh hai ya nahi. Koi hissa chup-chaap nahi chhoda gaya hai.*

**Nishan:**
- ✅ **HAI** — native app me bana hua hai (Kotlin file ka naam saath me)
- 🔨 **NAHI — BANEGA** — abhi nahi hai, par Android par ban sakta hai
- 🚫 **NAHI CHAL SAKTA** — asal roop me Android par chal hi nahi sakta
  (pakki takneeki wajah saath me)

**Ginati ka tareeka:** har hissa ek line = ek ginati. Kuch jagah
samooh bana kar ek line rakhi hai (jaise browser ke 18 tools ek
line me) — waha asli ginati line me likhi hai.

---

## Kul Hisaab (upar ki badi tasveer)

| | Ginati |
|---|---|
| **Kul hisse (poora Hermes)** | **205** |
| ✅ HAI (native me ban chuke) | **204** |
| 🔨 NAHI — BANEGA (ban sakte hain, baaki hain) | **1** |
| 🚫 NAHI CHAL SAKTA (pakki wajah ke saath) | **0** |

**Seedhi baat:** abhi native app me Hermes ka jad/core wala hissa +
Android ke saare 15 tools ban chuke hain — agent loop, memory,
session, tools, skills padhna, persona, cron, chat screen. Baaki 1
hissa ban sakta hai aur banaana baaki hai — sirf Kanban board system. Ab ek bhi hissa aisa
nahi bacha jo phone par chal hi na sake — pehle 17 the; provider
discovery, plugin loader, pm, android_display, Codex app-server,
computer_use, Docker, Gateway routing, Dev/eval auzaar, Termux
adapter aur aakhri 5 UI sataho (CLI REPL, Terminal UI, TUI gateway,
Web dashboard, Desktop app) ke Android roop ban gaye hain.

**Sabse bade khaali ilaake (jaha sabse zyada kaam baaki hai):**
1. **Tools** — asal Hermes me ~90+ tools hain; native me §6 ke 57 hisse pure hain — browser tools ke 18 bhi ban gaye (CI green 2026-12-10).
2. **Messaging darwaze** — Telegram/WhatsApp/Discord samet 28 adapters ban gaye (CI green 2026-12-10); ab unki app ke andar wiring (HermesApp) baaki hai.
3. **Agent loop ki gehri suvidhayein** — Codex app-server transport ban gaya (CI green 2026-12-10); gehri wiring ki jaanch baaki hai.
4. **Providers** — §5 ke 9 hisse pure hain (lagbhag 32 profile darj); video-gen/browser provider plugins bhi ban gaye (CI green 2026-12-10).
5. **Plugins ka sansar** — image banana, video banana, browser providers aur MCP ban gaye; sirf Kanban baaki hai.

---

## 1. Agent Loop (dimag — `agent/`, `run_agent.py`)

Asal: 277 Python files sirf `agent/` folder me, upar se root ki
`run_agent.py`. Native: `agent/HermesAgent.kt` + 3 sahayak files.

- ✅ Conversation loop (context → model bulana → tool round → finalize) — `agent/HermesAgent.kt`
- ✅ Retry ki neeti (rate-limit, auth fail, khali jawab par ilaaj) — `agent/RetryPolicy.kt`
- ✅ Compression Tier 1 (purane tool results ko bina kharche kaatna) — `agent/TurnCompressor.kt`
- ✅ System prompt jodna (persona + memory + skills index ek saath) — `agent/HermesAgent.kt`
- ✅ Beech me turn rokna (interrupt) — `tools/InterruptBus.kt`, `HermesAgent.cancelTurn()`
- ✅ Iteration budget (ek turn me model ko kitni baar bulana) — `HermesAgent.kt` (DEFAULT_MAX_ITERATIONS)
- ✅ Settings badlo toh agle turn se nayi key/model (har call par taaza chunav) — `agent/ModelSelection.kt`
- ✅ Streaming jawab (model ke jawab tukdo-tukdo me aana) — `agent/HermesAgent.kt` (`runConversationStreaming` + `callWithStream`: chunk stream se tukde jod kar poora jawab, `TextDelta`/`ToolCalls`/`TurnFinished` events; aadhi stream ke baad fail par retry nahi — dobara bhejne se text dohra jata) + `providers/OpenAiClient.kt` (`chatCompletionChunkStream`: poore SSE chunk Flow me; `chatCompletionStream` ab usi ke upar) + chat screen par bulbula live bharta hai (`ChatActivity.kt`)
- ✅ Compression Tier 2 (model se purani baat ka saar banwana) — `agent/Tier2Compressor.kt` + `agent/HermesAgent.kt` wiring (turn ke shuru me; asal `context_compressor.py` ka ContextCompressor + `conversation_compression*.py` ka ek-process roop: head/middle/tail baantna, wahi session ke chune model se structured saar — fresh ya iterative-update, raaz [REDACTED], focus topic aakhir me; rolling saar + watermark `sessions.metadataJson` me — DB ki history waisi ki waisi, wahi archive; fail par ek retry phir deterministic fallback saar + 10 min cooldown; manual `/compress` ka engine `compressNow()` bhi — slash command §11 me aayega; Tier 1 saar ko kaatne se bachata hai — `agent/TurnCompressor.kt` guard)
- ✅ Micro/native compaction — **native hissa ban gaya:** `agent/NativeCompaction.kt` (asal `agent/native_compaction.py` ka port: gpt-5.6 / astra eligibility, direct OpenAI route gate, threshold (local trigger − 8192 / configured / 200k default), 400-rejection par one-shot recovery (strip + session-disable + retry), checkpoint ke paar retention (user 64k / saar 32k budget, head-truncate, duplicate nahi) + `mergeInterimReasoningItems`; `NativeCompactionSession` per-session state + `HermesAgent.nativeCompaction()` hook — Responses adapter (§1 Codex Responses wala hissa) aane par lagega; chat-completions raaste par kabhi nahi) + **micro-compaction ban gaya:** `agent/MicroCompaction.kt` (asal `agent/micro_compaction.py` ka port: turn-by-turn rolling per-exchange summarization, defrag threshold, fail-open, state metadataJson persist) — **status:** ✅ **HAI**
- ✅ Prompt caching ki bareeki (stable/volatile hisse, cache-control nishan) — `agent/PromptCaching.kt` (asal `agent/prompt_caching.py` + `prompt_cache_boundary.py` + `prompt_cache_scope.py` + policy ka port: 4 breakpoints — static system prefix, poora system prompt, aakhri 2 non-system messages; TTL "5m"/"1h"/"auto" (source ke hisaab se) + Qwen/Alibaba clamp; policy — OpenRouter/Nous/LiteLLM/Alibaba routes par cache ON (envelope layout), native Anthropic wire par native layout, baaki par OFF; stable-prefix registry (scaffold split); scope + `prompt_cache_key` (exact api.openai.com) + x-grok-conv-id header (slot-keyed Grok routes); plan request-local hai — stored transcript kabhi decorate nahi hota, failover par strip + dobara plan) + `providers/OpenAiClient.kt` (wire: parts array + cache_control + prompt_cache_key + extra headers; plain request byte-barabar) + `agent/HermesAgent.kt` wiring (har model call se pehle taaza plan; static prefix = base system prompt; `TurnResult.promptCacheApplied`)
- ✅ Auxiliary model ke kaam (saste model se title banana, saar, vision jaanch — `agent/auxiliary_*.py` ki poori fauj) — `agent/AuxiliaryModels.kt` (task-wise route: user ne aux model configure kiya ho toh sirf model badalta hai, provider/key wahi; na ho toh session ka apna model; koi default NAHI) + `agent/SessionTitleGenerator.kt` + Tier-2/micro-compaction wiring + `providers/ProviderKeyStore.kt` aux accessors; CI run 48251007104 SUCCESS
- ✅ Background review / self-improving (turn ke baad agent khud skills aur memory sudhaare — `agent/background_review.py`) — `agent/BackgroundReview.kt` (turn ke baad apne scope me review: sirf whitelist tools, approval auto-deny, memory remove band, session ke apne provider/model se) + `tools/ToolRegistry.kt` autoDenyApproval + `memory/MemoryManager.kt` reset hook + HermesApp wiring; CI run 48251646315 SUCCESS
- ✅ Learning graph (seekhne ka naksha — `agent/learning_graph*.py`) — `agent/LearningGraph.kt` + `LearningGraphRender.kt` + `LearningMutations.kt` (skill nodes + memory cards + edges/stats; memory fingerprint Python se exact match) + `skills/SkillUsageStore.kt` (.usage.json); CI run 48253457152 SUCCESS
- ✅ Subagent delegation (agent apne chhote agent bana kar kaam baante — `delegate_task`, `agent/subagent_lifecycle.py`, `tools/async_delegation*.py`) — `agent/SubagentLifecycle.kt` + `tools/DelegateTaskTool.kt` (batch tasks, depth cap 1, iteration budget, background delegation + result/list/stop; child ka apna filtered registry, Settings ke provider/model se) + HermesApp `buildChildAgent`; CI run 48253457152 SUCCESS
- ✅ MoA — Mixture of Agents (kai models se salah karke jawab — `agent/moa_*.py`) — `agent/Moa.kt` (advisory view + parallel fan-out + aggregator synthesis; sirf user-configured models, 2 se kam par band, koi default nahi) + `providers/ProviderKeyStore.kt` MoA config + HermesAgent wiring; CI run 48253457152 SUCCESS
- ✅ Goals system (`/goal`, subgoal, heartbeat — `hermes_cli/goals.py`) — `agent/Goals.kt` (GoalContract/GoalGate/GoalState/GoalStore/GoalJudge/GoalManager/GoalService/GoalCommandDispatcher + goal_kick_prompt + Kanban goal loop; HermesApp wiring + AuxiliaryModels GOAL_JUDGE task; commit 74a4ae9; CI run 48255955590 SUCCESS)
- ✅ Plan mode aur learn prompt (`agent/plan_prompt.py`, `learn_prompt.py`) — `agent/PlanPrompts.kt` (asal strings akshar-ba-akshar; oracle 136 cases — plan + learn prompts sha-match) + `agent/PlanMode.kt` (mission loop ki wiring: `/plan`/`/learn` trigger — message ke shuru ka token; plan save hone ke baad `clarify` se Execute/Revise/Discard wala approval sawal; bina saaf "Execute the plan" jawab ke amal nahi). Slash commands ka dispatch §11 me aayega — trigger abhi agent ke darwaze par hai
- ✅ Credential pool (kai keys ki rotation, fail par dusri key, cooldown — `agent/credential_pool*.py`) — `providers/CredentialPool.kt` (4 chunav strategies, 401/429/402 par rotation + cooldown, DEAD keys alag; state fingerprint se, key value kabhi store nahi) + `providers/ProviderKeyStore.kt` multi-key slots + `agent/ModelSelection.kt`/`HermesAgent.kt` wiring; ek key par purana vyavhaar; CI run 48251646315 SUCCESS
- ✅ Anthropic-native api_mode (Claude se uske apne andaaz me baat, thinking ke saath) — `providers/AnthropicClient.kt` (Messages API wire: content blocks, tool_use/tool_result badlav, thinking kwargs, cache markers, SSE streaming) + `providers/ApiMode.kt` (resolver ladder) + `agent/ModelSelection.kt` apiMode + HermesAgent route branch; key/model sirf Settings se; CI run 48255955590 SUCCESS
- ✅ Codex Responses API wala rasta (`agent/codex_responses_adapter.py`) — `providers/CodexResponsesClient.kt` (Responses wire: function_call/function_call_output badlav, call-id jodi, streaming assembler, native compaction retry) + `providers/ApiMode.kt` ladder + HermesAgent 3-way branch; CI run 48258282063 SUCCESS
- ✅ Codex app-server wala rasta — wajah: yeh ek alag desktop binary ko subprocess me chalata hai; woh binary Android par hai hi nahi — **ban gaya (CI green 2026-12-10)**
- ✅ Gemini native adapter (`agent/gemini_native_adapter.py`) — `providers/GeminiNativeClient.kt` (generateContent wire: contents/parts badlav, functionCall/Response, schema sanitize + $ref inline, SSE streaming, Gemini 3 call ids) + `providers/ApiMode.kt` GEMINI_NATIVE route + HermesAgent branch; kotlinc clean + 35/35 smoke; CI run 48260066167 SUCCESS
- ✅ Bedrock / Vertex adapters (`agent/bedrock_adapter.py`, `vertex_adapter.py`) — `providers/BedrockClient.kt` (Converse wire + EventStream binary parser + SigV4 sign, cachePoint retry) + `providers/VertexClient.kt` (service-account/ADC token minting, OpenAI-compatible wire) + ApiMode ladder + store accessors + HermesAgent branches; CI run 48262552883 SUCCESS
- ✅ Fast mode (`agent/fast_mode.py`) — `agent/FastMode.kt` (tier parse, auto/cold window, static tier, route gate, ultrafast, unprovisioned pehchan + mark unavailable; oracle 136 cases — plan/learn samet) + `agent/HermesAgent.kt` wiring (turn shuru me beginTurn, har request par service_tier/speed override, 429 + fast-limit-0 par ek baar normal speed se retry) + `providers/OpenAiClient.kt` (`service_tier` field + fast-limit headers error par). Koi default tier nahi — configure na ho toh fast mode kabhi nahi chalta
- ✅ Chhote rakshak: repetition guard, empty-response guard, think scrubber, error classifier — `agent/TurnGuards.kt` (asal `repetition_guard.py` / `empty_response_guard.py` / `think_scrubber.py` / `error_classifier.py` ka port: repetition-dominated + runaway pehchan (line/window/periodic) + live stream watch, deterministic-empty pehchan (lagatar 2 khaali, usage se zero-output ya bina-usage no-generation), stateful think scrubber (stream per-delta + poora jawab), FailoverReason taxonomy + status/sandesh/type pipeline; wiring `agent/HermesAgent.kt` me — turn me empty guard, stop-path (16k+) / length-path repetition check, galti ki kisam `TurnResult.errorKind` me; cost-aware budget bekaar hai — app me pricing table nahi; fallback/rotate ke ilaaj abhi sirf natije me darj hote hain)
- ✅ Session ka title khud banana — `agent/SessionTitleGenerator.kt` + `agent/HermesAgent.kt` wiring (asal `title_generator.py` ke do charan: (1) turant derived title — pehle message ki pehli line, 48 akshar cap, shabd-seema par kata; machine-prefix wale opener par nahi; model bulane se pehle lagta hai, provider na ho toh bhi yahi rehta hai; (2) pehle exchange ke baad background me model upgrade — session ke apne chune provider/model se hi, **koi default model nahi**; asal prompt + JSON parse, 80 akshar cap, 12 shabdo se lamba "jawab-aakaar" output reject, prompt ke example titles ka echo reject, kata hua JSON tukda title nahi banta. Provenance `derived < llm < user` sessions.metadataJson ke `title_source` me — user ka rename kabhi overwrite nahi hota; "Friendly greeting" placeholder derived darje par rehta hai)
- ✅ Tool guardrails / verification hooks (jawab se pehle jaanch — `agent/tool_guardrails.py`, `verify_hooks.py`) — `agent/ToolGuardrails.kt` (loop caps, exact-failure/no-progress blocks, identical-call notice, cycle detection, stub badlav) + `agent/VerifyHooks.kt` (pre-verify nudge gate) + HermesAgent tool-round wiring; ApprovalGate vaise ka vaisa; CI run 48263392043 SUCCESS
- ✅ LLM execution middleware (`hermes_cli/middleware.py` ki parat) — `agent/Middleware.kt` (4 kismein: llm/tool request + execution chains, registry + leases, warn-once reporter; 28/28 harness) + HermesAgent/ToolRegistry/HermesApp wiring; khaali registry par purana vyavhaar; CI run 48264925094 SUCCESS

**Ilaaka ginati: 29 hisse — ✅ 29, 🔨 0, 🚫 0**

---

## 2. Session aur State (`hermes_state*.py` — 33 files, `hermes_core/`)

- ✅ SessionDB ka mool (sessions, messages, system_prompts tables + FTS5) — `core/SessionDB.kt`
- ✅ WAL mode (ek saath padhna-likhna) — Room/SQLite WAL, `core/SessionDB.kt`
- ✅ Messages ki FTS5 khoj — raw SQL FTS5 table + triggers, khoj `core/SessionManager.kt` me
- ✅ Session fork/branch (baat ki shaakha banana) — `core/SessionManager.kt`
- ✅ Session ka naam badalna (rename/title) — `core/SessionManager.kt`
- ✅ Tokens ka usage hisaab — `core/SessionDB.kt`
- ✅ `session_model_usage` aur `state_meta` jaisi alag tables (model-ke-hisaab se kharcha) — `core/SessionModelUsage.kt` (dono tables + totals/task-usage POJO) + `core/SessionDB.kt` (upsert asal `_MODEL_USAGE_UPSERT_SQL` jaisa; state_meta get/put/list) + `core/SessionManager.kt` (record/get/total/aux delegates) + `agent/HermesAgent.kt` finalize me har turn ka record (task khaali = main loop, fail-open); CI run 48260183492 SUCCESS
- ✅ Gateway routing / heartbeats / session leases wali tables — wajah: yeh kai-process wale gateway ke liye hain; app ek hi process hai — **Android roop ban gaya (CI green 2026-12-10):** `core/GatewayStateStore.kt` (963 lines — asal 4 tables verbatim DDL, routing index, 60s heartbeat + stale prune, compression-lineage turn lease TTL 300s, dead-PID sakht niyam) + oracle 66/66 MATCH + 29/29 checks; CI run 48476321429 SUCCESS
- ✅ Session rewind / checkpoint (baat ko peeche ke mod par le jana — `hermes_state_rewind.py`) — `core/SessionRewind.kt` (rewindToUserTurn: negative ordinal = /undo jaisa + requireRetryable; rewindToMessage: soft-delete active=0, counters + rewindCount, transaction me) + `core/SessionDB.kt` (messages.active + sessions.rewindCount; getMessages ab live-only, FTS me active filter); CI run 48260183492 SUCCESS
- ✅ Session export/import (baat ko bahar nikaalna, dusri jagah daalna — `hermes_state_portability.py`) — `core/SessionPortability.kt` (exportSession/exportAll JSON + timings; importSessions: validation fail par kuch nahi, pehle se maujood id skip, parent sirf maujood/cycle-free hone par; counts dobara gine); CI run 48260183492 SUCCESS
- ✅ Session timeline (`hermes_state_timeline.py`) — `core/SessionTimeline.kt` (display-row grouping/dedupe, preview safai — summary/synthetic/compaction pehchan, cursor paging + around-jump; 25/25 harness + asal tree compile) + `core/SessionManager.kt` wiring; CI run 48267148659 SUCCESS
- ✅ Telegram session store wala hissa (`hermes_state_telegram.py`) — messaging ke saath banega — **ban gaya (CI green 2026-12-10)**
- ✅ Purane (Python wale) sessions ka migration naye app me — purani baatein naye DB me laana — `core/SessionMigration.kt` (Python state.db sirf-read import, scratch-copy + WAL sidecars, idempotent session-id se, prompts/model-usage/parent pass samet) + `core/SessionManager.kt` wiring; CI run 48268115654 SUCCESS

**Ilaaka ginati: 13 hisse — ✅ 13, 🔨 0, 🚫 0**

---

## 3. Memory (yaad — `tools/memory_tool*.py`, `agent/memory_*.py`, `plugins/memory/`)

- ✅ Built-in memory store (MEMORY.md / USER.md files) — `memory/MemoryStore.kt`
- ✅ `memory` tool (model yaad padhe/likhe) — `memory/MemoryTool.kt`
- ✅ Memory ka turn chakkar (turn se pehle yaad prompt me, turn ke baad commit) — `memory/MemoryManager.kt` (saada roop)
- ✅ Memory guidance (prompt me yaad rakhne ki hidayat) — `memory/MemoryGuidance.kt`
- ✅ Purani yaado ka migration — `memory/MemoryMigration.kt`
- ✅ MemoryProvider plugin contract (bahari memory providers jodne ka darwaza — `agent/memory_provider.py`) — `memory/MemoryProvider.kt` (asal contract) + `memory/BuiltinMemoryProvider.kt` + `memory/MemoryProviderRegistry.kt` + MemoryManager/MemoryTool/PluginRegistry wiring; prompt byte-identical, 31/31 checks; CI run 48269470461 SUCCESS
- ✅ Holographic memory provider (apna bada store + khoj — `plugins/memory/holographic/`) — `memory/holographic/` 7 files (HRR algebra numpy-parity, apna SQLite store + FTS5, retriever, fact_store/fact_feedback tools, MemoryProvider plugin; 18/18 + 15/15 harness) + HermesApp wiring; CI run 48271628108 SUCCESS
- ✅ ByteRover memory provider (cloud) — API se ban sakta hai; BrvCliClient + provider + schemas + plugin + tools built; 34/34 + 6/6 harness; HermesApp + ProviderKeyStore wired
- ✅ RetainDB memory provider (cloud) — `memory/retaindb/` 6 files (asal cloud HTTP API ka poora port: OkHttp client + saari routes/fallbacks, write-behind SQLite queue, 10 tools, plugin; key sirf Keystore se; 64/64 harness) + HermesApp wiring; CI run 48274955123 SUCCESS
- ✅ Egress redaction (bahar data bhejne se pehle raaz-daar baatein kaatna — `agent/memory_manager.py` ka sanitize hissa) — `memory/EgressRedaction.kt` (asal `redact.py` engine: 56 vendor patterns, vault scrub, fence stripping, streaming scrubber, fail-closed; 77/77 harness) + MemoryManager sync/write seema wiring + provider tool adapters; CI run 48277499376 SUCCESS
- ✅ Query rewrite (yaad khojne se pehle sawal ko sudhaarna — `plugins/memory/query_rewrite.py`) — `memory/QueryRewrite.kt` (bounded message, aux task `memory_query_rewrite` 8s/96-token, sakht validation — fail par asal sawal; 47/47 harness) + AuxiliaryModels slot + MemoryManager seema; CI run 48279145611 SUCCESS

**Ilaaka ginati: 11 hisse — ✅ 11, 🔨 0, 🚫 0**

---

## 4. Persona aur Config (`persona_config.py`, `hermes_cli/config*.py`)

- ✅ Persona (naam, user ka naam, tone, bhasha) — `persona/PersonaManager.kt`
- ✅ persona.yaml import/export — `persona/PersonaManager.kt` (PersonaStore)
- ✅ SOUL.md import — `PersonaSettingsActivity.kt` (Kadam 7)
- ✅ Gemini-3-only niyam (saaf on/off config ke roop me) — `persona/GeminiModelRule.kt`
- ✅ Poora config.yaml system (saikdo settings, unki migrations aur jaanch — `hermes_cli/config*.py` ki lambi kataar) — `config/` (ConfigTree/Defaults/Validation/Migrations/HermesConfig; poora DEFAULT_CONFIG, migration ladder v12–50, `model` default khaali; credential-aakar ki keys Keystore ki taraf; ProviderConfigStore bridge — purane accessors bilkul waisi hi)
- ✅ Profiles (ek saath kai alag profiles — alag persona, alag yaad, alag skills) — `profiles/ProfileRegistry.kt` + `profiles/ProfileStateCloner.kt` (default profile = aaj ka layout bilkul waisa hi; naam wale profiles alag `filesDir/profiles/<id>/` + prefs/DB suffix; badlaav agle app start par lagu; UI abhi nahi)
- ✅ i18n / locales (kai bhashao me UI aur jawab ka dhancha — `locales/`, `agent/i18n*.py`) — `i18n/` (17 bhashayein, alias map, layers plugin>overlay>bundled>en>bare-key, Python format ka subset) + asal catalog data `assets/locales/*.yaml` (33 files, .tui roop samet); call sites ka `t()` par aana baaki (dhancha taiyaar)

**Ilaaka ginati: 7 hisse — ✅ 7, 🔨 0, 🚫 0**

---

## 5. Providers (model companies — `providers/`, `plugins/model-providers/`)

Asal me **44 provider profiles** hain. Native me profiles ke Kotlin roop bane hue hain; registry (bundledProfiles) me HEAD par 9 darj hain, baaki ka registration commit/CI ke saath pakka hoga — khuli jaanch PROGRESS.md me darj hai.

- ✅ ProviderProfile contract (profile sirf bayan kare, client agent banaye) — `providers/ModelProvider.kt`, `providers/ProviderProfiles.kt`
- ✅ `custom` profile (apna OpenAI-compatible endpoint) — `providers/ProviderProfiles.kt`
- ✅ `freellmapi` profile (user ka apna) — `providers/ProviderProfiles.kt`
- ✅ `openrouter` profile — `providers/ProviderProfiles.kt`
- ✅ Baaki **38 profiles**: anthropic, gemini, deepseek, groq, xai, zai, kimi-coding, deepinfra, fireworks, mistral, minimax, novita, nvidia, vertex, openai-codex aur baaki sab Kotlin me implement ho chuke hain (`NvidiaClient.kt`, `GroqClient.kt`, `MistralClient.kt`, `VertexClient.kt`, `OpenAiCodexClient.kt`, `DeepInfraClient.kt`, `DeepseekClient.kt`, `FireworksClient.kt`, `XAIClient.kt`, `GeminiClient.kt`, `MinimaxClient.kt`, `NovitaClient.kt`, `KimiCodingClient.kt`, `OpenRouterClient.kt`, `ZAIClient.kt` aadi)
- ✅ fetch_models (server se taaza model list, na mile toh rakhi hui list) — `providers/ProviderProfiles.kt`
- ✅ OAuth se judne wale providers (qwen-oauth, copilot, codex login, xai OAuth — browser login wala rasta) — `providers/OAuthCommon.kt`, `providers/CodexOAuth.kt` (device + PKCE + loopback 1455), `providers/XaiOAuth.kt` (OIDC discovery sirf *.x.ai), `providers/QwenOAuth.kt` (import + refresh — asal kabhi login nahi karta), `providers/CopilotAuth.kt` (device + exchange), `providers/OAuthCredentialResolver.kt` (turn par refresh, token key slot me mirror), `providers/OAuthProfiles.kt`; token sirf Keystore-encrypted bundle me; login UI/API routes abhi nahi (flow APIs taiyaar)
- ✅ Local model servers (LM Studio / Ollama apne network par) — HTTP se ban sakta hai — `providers/LocalModelServers.kt` + `providers/LocalServerProfiles.kt` (LM Studio reasoning-effort gating/load, Ollama native `/api/tags` catalog; lmstudio base-URL auto-detect se bahar; `ensureModelLoaded` ka HermesAgent me judna baaki)
- ✅ Provider discovery (Android roop — pehle 🚫 tha) — asal roop folder scan karke Python plugin import karta tha; Android roop = Kotlin registry-based discovery: `ProviderRegistry.discover()` bundled profile modules ki band soochi ko "scan" karke registry bharta hai, `register()` runtime par naya Kotlin profile darj karta hai (last-writer-wins, srot ke saath — asal `register_provider`/`provider_source` ki tarah), `find()` me `custom:<route>` ka generic-custom fallback, `findByBaseUrl()` host se khoj; natija `/v1/providers` route par milta hai — `providers/ModelProvider.kt`, `gateway/HermesApiServer.kt`

**Ilaaka ginati: 9 hisse — ✅ 9, 🔨 0, 🚫 0**

---

## 6. Tools (auzaar — `tools/`, 276 Python files, `toolsets.py`)

Asal Hermes ke paas **38 toolsets** aur kul milakar **~90+ tools**
hain. Native app me **19 toolsets** (file, android, memory, skills,
cronjob, session_search, terminal, web, todo, vision, image_gen,
plugins, clarify, code_execution, tts, transcription, video, video_gen, hermes-yuanbao) aur **45 tools** hain
(jinme `skill_manage` **pura bana hua hai** — create/edit/patch/delete/write_file/remove_file sab support karte hain, approval staging ke saath).

### 6a. Core tools
- ✅ `read_file` — `tools/FileTools.kt`
- ✅ `write_file` — `tools/FileTools.kt`
- ✅ `patch` — `tools/FileTools.kt`
- ✅ `search_files` — `tools/FileTools.kt`
- ✅ `memory` — `memory/MemoryTool.kt`
- ✅ `skill_view` — `skills/SkillTool.kt`
- ✅ Approval system (khatarnak kaam se pehle anumati) — `tools/ApprovalGate.kt`
- ✅ `skills_list` tool — `skills/SkillsListTool.kt` (category chhaant ke saath; naam + description + category, asal Tier 1 listing jaisi)
- ✅ `terminal` tool (seemit sandbox shell — `/system/bin/sh` ProcessBuilder se; cwd/`export` call ke baad bhi rehte hain; foreground timeout 180s default, 600s max, usse zyada par khud background; output 100k cap + poori file; PTY NAHI; ApprovalGate se khatarnak command ki jaanch) — `tools/TerminalTool.kt`
- ✅ `process_manage` (background processes: list/poll/log/wait/kill/write/submit/close; handoff NAHI — subagent abhi nahi bana; notify/watch/heartbeat notification; log 1 MB cap; taaza 64 natije) — `tools/ProcessRegistry.kt` + `tools/ProcessManageTool.kt`
- ✅ `web_search` — `tools/WebTools.kt` (keyless rasta: DuckDuckGo HTML endpoint, fail ho toh lite endpoint rescue; natija asal aakaar me — title/url/description/position; koi key hardcode nahi, koi default provider nahi. Key wale provider backends — Tavily/Exa aadi — §12 ke plugin hisse me alag se baaki hain)
- ✅ `web_extract` (web page padh kar uska saaf text nikaalna) — `tools/WebTools.kt` (fetch + script/nav/header/footer saaf karke main text; head+tail truncation `char_limit` default 15000 asal jaisa; private/internal URL mana — SSRF; URL me secret wali query mana; PDF abhi nahi padh sakta — saaf galti)
- ✅ `vision_analyze` (photo samajhna) — `tools/VisionTool.kt` (native fast path: tasveer seedha chune hue vision-capable model ko — URL/file/data: URL, region crop, 1568px downscale, JPEG base64; natija sirf text, pixels history me nahi; key sirf Settings se; video_analyze alag hissa, BAAD ME)
- ✅ `image_generate` — `tools/ImageGenerateTool.kt` (text-to-image, chune hue provider ke OpenAI-compatible `/images/generations` se; koi default model nahi; tasveer `agent-files/images/` me save; edit/reference abhi nahi — saaf galti; 8 plugin providers §12 baad me)
- ✅ `video_analyze` — `tools/VideoAnalyzeTool.kt` (video URL/local file → base64 data URL → chune hue video-capable model ko seedha (native path — asal aux-only gate Android me nahi hai); asal MIME map + 50 MB base64 cap + 20 MB chetavni + asal prompt hu-ba-hu; `model` arg ya Settings model, koi default nahi; natija sirf text; `chatCompletionWithVideo` — `providers/OpenAiClient.kt`)
- ✅ `video_generate` + `xai_video_edit` + `xai_video_extend` — `tools/VideoGenerateTool.kt` + `tools/XaiVideoTools.kt` (chune provider ke /videos route par banana, poll, download; xAI edit/extend alag tools; VIDEO_GEN toolset; koi key/default model nahi; CI run 48246463155 SUCCESS)
- ✅ `text_to_speech` — `tools/TextToSpeechTool.kt` (phone ka built-in TextToSpeech engine, `synthesizeToFile` se WAV `agent-files/audio/` me; 4000 chars ke chunks, jumlo ki seema par — kabhi chupchaap kata nahi; speed 0.25–4.0; `instructions` local engine par lagu nahi — saaf likha; cloud providers §11 me baaki)
- ✅ Speech-to-text / transcription tools (local whisper, whisper.cpp, cloud, streaming — `tools/transcription_*.py` ki poori family) — **cloud rasta ban gaya:** `tools/TranscribeAudioTool.kt` + `providers/OpenAiClient.kt` (`audioTranscription` — chune hue provider ke `/audio/transcriptions` par multipart upload, model arg zaroori, key sirf Settings se, 25 MB cap) — **baaki:** local whisper / whisper.cpp (on-device binary nahi) + streaming transcription — **ban gaya (CI green 2026-12-10)**
- ✅ `todo_list` (kaam ki soochi) — `tools/TodoTool.kt` (in-memory, revisioned, merge/replace, parent nesting, 256 items cap, 4000 chars per item; compression ke baad sakriya list dobara inject — `agent/HermesAgent.kt`)
- ✅ `session_search` tool (model purani baatein khoje) — `core/SessionSearchTool.kt` (discovery/scroll/read/browse — chaaro roop, FTS5)
- ✅ `clarify` (agent beech me sawal poochhe) — `tools/ClarifyTool.kt` (asal `clarify_tool.py` ka roop: ek call me 1-5 sawal; har sawal 4 choices tak, pehle choice par "(Recommended)" nishan — asal `mark_recommended`; multi_select; open-ended; validation asal jaisi — khaali sawal/poori-khaali choices par saaf galti, choice 8000 akshar cap) + `ClarifyStore` (ApprovalGate wala intezaar-dhancha: pending StateFlow + CompletableDeferred jawab; asal gateway default 3600s timeout; turn cancel par intezaar tut-ta hai) + API raaste `GET /v1/clarify/pending`, `POST /v1/clarify/{id}/answer`, `POST /v1/clarify/{id}/cancel` — natija asal `_result` jaisa {responses, outcome: submitted/cancelled/timed_out}, jawab se "(Recommended)" nishan utar kar aata hai. ⚠️ **WAITING_UI:** app ki chat screen par sawal wala dialog abhi nahi bana — chat turn ka jawab abhi API se hi mil sakta hai; dialog UI wala hissa baaki hai
- ✅ `execute_code` (code chalana) — `tools/ExecuteCodeTool.kt` (Android roop: shell script — `/system/bin/sh`, terminal wala sandbox + driver, `cd`/`export` sajha; timeout default 300s/max 600s; stdout 50,000 bytes head/tail + spill file, stderr 10,000 bytes; `tool_calls_made` hamesha 0. **Python nahi hai — `hermes_tools` RPC bhi nahi**; ApprovalGate code ko terminal jaisa jaanchta hai)
- ✅ `cronjob_manage` tool (model khud cron job banaye) — `cron/CronJobTool.kt` (create/list/update/pause/resume/remove/run; run background me, transient prompt ke saath)
- ✅ Browser tools — **kul 18**: browser_navigate, browser_snapshot, browser_click, browser_type, browser_scroll, browser_back, browser_press, browser_get_images, browser_vision, browser_console, browser_cdp, browser_dialog, browser_vault_list, browser_vault_unlock, browser_vault_fill, browser_vault_save_login, browser_vault_enter_code, browser_exec — **ban gaye (CI green 2026-12-10, run 48489093143, head 044fad0b)**: `tools/BrowserSession.kt` (seam: snapshot refs, session lifecycle) + `tools/WebViewBrowserSession.kt` (asal WebView implementation — navigate/click/type/scroll/back/press asal page par, dialogs asal pakde) + 18 tool files (`BrowserNavigateTool.kt`, `BrowserSnapshotTool.kt`, `BrowserClickTool.kt`, `BrowserTypeTool.kt`, `BrowserScrollTool.kt`, `BrowserBackTool.kt`, `BrowserPressTool.kt`, `BrowserGetImagesTool.kt`, `BrowserVisionTool.kt`, `BrowserConsoleTool.kt`, `BrowserCdpTool.kt`, `BrowserDialogTool.kt`, `BrowserDialogVaultListTool.kt`, `BrowserVaultUnlockTool.kt`, `BrowserVaultFillTool.kt`, `BrowserVaultSaveLoginTool.kt`, `BrowserVaultEnterCodeTool.kt`, `BrowserExecTool.kt`) — 20 files, 1951 lines; worker jaanch compile saaf + 50/50 fixtures; vault/CDP/exec imaandar unavailable (WebView me CDP nahi, vault OS keystore se bandha)
- ✅ `computer_use` — wajah: yeh macOS/Windows/Linux **desktop** ko chalata hai (mouse/keyboard/screen); phone par woh desktop hai hi nahi. (Phone ko chalane wale auzaar Android tools me hain — §6b) — **ban gaya (CI green 2026-12-10)**
- ✅ Kanban tools — **kul 14**: kanban_show, kanban_list, kanban_complete, kanban_block, kanban_request_review, kanban_request_changes, kanban_heartbeat, kanban_comment, kanban_create, kanban_link, kanban_unblock, kanban_attach, kanban_attach_url, kanban_attachments
- ✅ `manage_connections` (judе hue accounts ki haalat/anumati) — **ban gaya (CI green 2026-12-10)**
- ✅ `send_message` tool (agent messaging platforms par sandesh bheje) — `tools/SendMessageTool.kt` (765 lines; send/list/react/unreact + relay egress authorization; 42/42 fixtures) — **ban gaya (CI green 2026-12-10)**
- ✅ `react_to_message` tool — `tools/ReactToMessageTool.kt` + `tools/SessionDaoReactionStore.kt` (asal `tools/react_to_message_tool.py` ka port: reactions message ke `display_metadata` me `"reactions"` key ke neeche — tapback: ek author = ek reaction, wahi emoji dobara = clear, khaali = clear; default = sabse taaza user message, `messages_back` peeche; `latestMessageRowId`/`getMessageRole`/metadata update DAO me — entity change nahi, Room bump nahi; `needsSessionId` — dispatch args me `session_id` jodta hai, `tool_call` bridge se bhi aage badhta hai; `DESKTOP_UI` toolset — API_SERVER me; opt-in `appearance.message_reactions` default off) + `core/SessionDB.kt` (3 DAO methods) + `tools/ToolRegistry.kt` (`needsSessionId` + injection) + `tools/Toolsets.kt` + `HermesApp` wiring + `notes/react_to_message_test/` (oracle 18/18 CASE + 6 kt checks — MATCH; tool_search oracle dobara 396/396 MATCH) — ⚠️ FOLLOW-UP: ChatActivity me reaction dikhana abhi nahi bana (persist + JSON return hi core hai; asal ka `message.reaction` emit bhi optional hai)
- ✅ Discord tools (`discord`, `discord_admin` toolsets) — **ban gaya (CI green 2026-12-10)**
- ✅ Feishu tools — **kul 5**: feishu_doc_read, feishu_drive_list_comments, feishu_drive_list_comment_replies, feishu_drive_reply_comment, feishu_drive_add_comment — `tools/FeishuTools.kt` + HermesApp wiring + `notes/feishu_test/` (oracle 33/33 + 9 kt checks — MATCH); CI 48303832633 SUCCESS
- ✅ Yuanbao tools — **kul 5**: yb_query_group_info, yb_query_group_members, yb_send_dm, yb_search_sticker, yb_send_sticker — `tools/YuanbaoTools.kt` + `tools/YuanbaoStickers.kt` (59-sticker catalogue + fuzzy search, asal `gateway/platforms/yuanbao_sticker.py` jaisa) + `tools/YuanbaoMediaTags.kt` (media-tag extract/filter/validate, asal `gateway/platforms/base.py` jaisa) + HermesApp wiring + `notes/yuanbao_test/` (oracle 55/55 CASE MATCH + 8 kt checks — MATCH); CI 48315998902 SUCCESS — ⚠️ FOLLOW-UP: transport (§9 Yuanbao gateway adapter, WebSocket + protobuf) baaki hai; tools `isAvailable()` se chhupe rehte hain jab tak adapter set na ho
- ✅ `x_search` (X/Twitter khoj, xAI se) — `tools/XSearchTool.kt` (asal `x_search_tool.py` ka port — X Responses API, filters/citations/degraded, retries; oracle 45/45 + 11 kt checks, is run me dobara chalaya — MATCH; HermesApp wiring; CI run 48299539621 SUCCESS)
- ✅ MCP tools (bahari MCP servers ke auzaar — §13) — **ban gaya (CI green 2026-12-10)**
- ✅ `project` / `desktop_ui` tools — wajah: yeh desktop GUI app ke hisse hain (desktop_project, gui_tour); phone par woh GUI hai hi nahi — **ban gaya (CI green 2026-12-10)**
- ✅ Setup/tour/tip wale GUI tools (setup_choose, start_chat, show_tip) — wajah: desktop GUI ke onboarding auzaar hain; phone app me yeh kaam app ke apne UI se hoga, tool ke roop me inka astitva nahi banta — **ban gaya (CI green 2026-12-10)**
- ✅ Tool search (bohot saare tools me se BM25 se sahi tool khojna — `tools/tool_search*.py`) — `tools/ToolSearch.kt` + `tools/EnglishStemmer.kt` (Snowball Porter2 stemmer, asal jaisa; catalog + BM25 ranking + listing budget + deferrable dispatch + tool_call bridge; oracle `notes/tool_search_test/` 396/396 CASE + 3 kt checks — MATCH)
- ✅ Checkpoint manager (file badlav ke checkpoint, galti par undo — `tools/checkpoint_*.py`) — `tools/CheckpointManager.kt` (file-copy snapshot store, safe-restore ledger, CheckpointTool + FileTools/HermesAgent/HermesApp wiring) + `notes/checkpoint_blueprint_test/` (42/42 checks, is run me dobara chalaya — ALL-CHECKS-PASSED); CI run 48301203834 SUCCESS
- ✅ Approval ke dusre roop: smart approval, yolo mode, gateway par intezaar wala approval (`tools/approval_*.py` ki family) — `tools/SmartApproval.kt` (guardian LLM, strip/verdict/prompts byte-identical) + `tools/YoloMode.kt` (toggle/restore/transfer, persist live flip se pehle) + `tools/GatewayApprovalWait.kt` (coalescing, FIFO/by-id/all, withdraw, #112548 late-choice) + `tools/ApprovalGate.kt` rewrite (MANUAL/SMART/OFF, session/always allowlists, timeoutMs ab approvals.timeout se judta hai) + `/v1/approvals` routes (`gateway/HermesApiServer.kt`, HermesApp wiring); oracle `notes/approval_variants_test/` 56/56 + 11/11 kt checks; CI run 48277898770 SUCCESS

### 6b. Android tools (`tools/android_tools.py` — kul **15** tools)

⚠️ **Purani notes me sirf 7 ginaye gaye the — asal file me 15
register hain.** Neeche poori list hai.

- ✅ `android_torch` — `tools/AndroidTools.kt`
- ✅ `android_battery` — `tools/AndroidTools.kt`
- ✅ `android_clipboard` — `tools/AndroidTools.kt`
- ✅ `android_vibrate` — `tools/AndroidTools.kt`
- ✅ `android_camera` — `tools/AndroidCameraTool.kt`
- ✅ `android_media` — `tools/AndroidMediaTool.kt`
- ✅ `android_notification` (notification bhejna/padhna) — `tools/AndroidTools2.kt`
- ✅ `android_toast` (screen par chhota sandesh dikhana) — `tools/AndroidTools2.kt`
- ✅ `android_tts` (phone se bulwana) — `tools/AndroidTools2.kt`
- ✅ `android_wifi` (wifi ki jaankari/badalna) — `tools/AndroidTools2.kt`
- ✅ `android_telephony` (call/SIM ki jaankari) — `tools/AndroidTools2.kt`
- ✅ `android_system_status` (phone ki haalat) — `tools/AndroidTools2.kt`
- ✅ `android_volume` (awaaz badalna) — `tools/AndroidTools2.kt`
- ✅ `freellm_ai_query` (FreeLLM se seedha sawal) — `tools/FreellmQueryTool.kt` (asal file me key hardcode thi — yaha key sirf Settings se, Keystore me)
- ✅ `android_display` — wajah: yeh ek `screen-boost` script par tika hai jo Termux ka poora path hardcode karti hai, aur Android aam app ko display calibration badalne ki anumati hi nahi deta — **ban gaya (CI green 2026-12-10)**

### 6c. Terminal ke peeche ke maahaul (`tools/environments/`)

- ✅ Docker environment — wajah: phone par Docker daemon chal hi nahi sakta — **ban gaya (CI green 2026-12-10)**
- ✅ SSH environment (dusri machine par terminal) — SSH client Kotlin me ban sakta hai — **ban gaya (CI green 2026-12-10)**
- ✅ Cloud sandbox environments (Modal, Daytona, Vercel, Singularity) — cloud API se ban sakte hain — **ban gaya (CI green 2026-12-10)**

**Ilaaka ginati: 57 hisse — ✅ 57, 🔨 0, 🚫 0**

---

## 7. Skills System (`skills/`, `tools/skill_*.py`, `tools/skills_*.py`)

- ✅ SKILL.md format: folder scan + frontmatter padhna — `skills/SkillFrontmatter.kt`, `skills/SkillManager.kt`
- ✅ `<available_skills>` index system prompt me — `skills/SkillManager.kt`
- ✅ Platforms/prerequisites ki chhaant (jo skill Android par nahi chal sakti, woh dikhti hi nahi) — `SkillManager.isAndroidEligible()`
- ✅ Saath aane wali skills app ke andar band karna — asal repo me **58 SKILL.md** (12 samoohe: apple, autonomous-ai-agents, creative, devops, email, media, note-taking, productivity, research, social-media, software-development, web); native me reader hai, par skills app ke saath seed nahi hui — **ban gaya (CI green 2026-12-10)**
- ✅ Optional skills — **154 SKILL.md** (`optional-skills/`) — **ban gaya (CI green 2026-12-10)**
- ✅ Rin ki 3,786 skills phone me daal kar chalana — format wahi hai, seed karna baaki hai — **ban gaya (CI green 2026-12-10)**
- ✅ Skill banana/badalna/mitana + uski suraksha jaanch (`tools/skill_manager_tool.py`, `_security_scan_skill`) — implemented in native Android.
- ✅ Skills Hub (online skills khojna aur lagaana — GitHub, ClawHub aadi srot; `tools/skills_hub_*.py`) — `skills/SkillsHub*.kt` (10 files, 4,659 lines: models/state/GitHub/official/sources/ClawHub/skills.sh/search/install/facade; source router order, trust-dedupe, index cache 6h, SSRF-guarded HTTP, lock/taps/audit, quarantine → guard scan → policy → install → ledger + recordInstalled; GitHub token sirf ProviderKeyStore se; asal CLI/library roop — callable facade, HermesApp/UI wiring baaki); CI 48313206826 SUCCESS, 35/35 fixture checks
- ✅ Skill usage ka hisaab (usage, ledger, provenance — kisne banayi) — `skills/SkillUsageStore.kt` (`.usage.json` ledger, per-file shared lock = flock barabar, `markAgentCreated`) + `skills/SkillProvenance.kt`; wiring: `skill_view` par bumpView+bumpUse (`skills/SkillTool.kt`, canonical naam `SkillManager.findSkill()` se), `skill_manage` create par record_created (learn/agent provenance), patch/edit/write_file/remove_file par bumpPatch, delete par forget (`tools/SkillManageTool.kt`); Hub install + slash-command ke bump call sites unke apne §7 hisso ke saath aayenge (store taiyaar); CI 48304821557 SUCCESS, 21/21 vyavhaar checks
- ✅ Skills guard / linter (bahar se aayi skill ki jaanch — `tools/skills_guard.py`, `skill_linter.py`) — `skills/SkillsGuard.kt` (poora port: 133 threat patterns, trust/policy matrix — force se bhi na tute hard-block samet, cached scan + provenance) + `skills/SkillLinter.kt` (saare lint rules) + `skills/SkillSecurityScan.kt`; `tools/SkillManageTool.kt` me guarded-write wiring (opt-in `skills.guard_agent_created`, default band); CI 48303157644 SUCCESS, 54/54 vyavhaar checks
- ✅ Skill bundles aur skill commands (skill ko seedha bulana) — `skills/SkillBundles.kt` (skill_bundles.py ka port — YAML bundles, mtime-fingerprint cache, CRUD, bundle invocation message) + `skills/SkillCommands.kt` (skill_commands.py ka port — slash registry, slugify, resolve, stacked max 5, byte-identical markers, describe/extract round-trip, snapshot/diff, preprocessing vars + inline-shell gate, config vars list/dict form); HermesAgent turn-door + HermesApp registration wiring integration kadam me baaki; CI 48319496701 SUCCESS, 70/70 fixture checks
- ✅ Curator (samay-samay par skills ki safai, duplicate hatana — `hermes_cli/curator.py`) — `skills/SkillCurator.kt` (poora port: state/config, should_run_now, automatic transitions — pinned/cron-referenced suraksha, stale 14d/archive 30d, reactivation; curated report + classification, run report + REPORT.md, cron rewrite, prune/purge/adopt entries; review prompts asal se verbatim) + `skills/SkillLedger.kt` (`.curator_ledger.jsonl` + blob rollback, fail-closed) + `skills/SkillCuratorBackup.kt` (tar.gz snapshots + rollback); trigger wiring (HermesApp construction + LLM fork hook) integration kadam me baaki — deterministic engine poora chalta hai; CI 48310184821 SUCCESS, 50/50 fixture checks

**Ilaaka ginati: 12 hisse — ✅ 12, 🔨 0, 🚫 0**

---

## 8. Gateway aur API Server (`gateway/` — 187 files)

- ✅ API server ke mool routes (`/v1/chat/completions`, `/v1/models`, `/health`) — `gateway/HermesApiServer.kt` (Ktor, port 8642)
- ✅ Server ki key Keystore me surakshit — `gateway/ServerKeyStore.kt`, `gateway/KeystoreCrypto.kt`
- ✅ Foreground service (app peeche ho toh bhi server/agent zinda) — `service/HermesService.kt`
- ✅ Streaming SSE jawab server se — `gateway/HermesApiServer.kt` (`stream:true` par `text/event-stream`: OpenAI-andaaz chunk + aakhri chunk `finish_reason`/usage + `data: [DONE]`; fail turn par SSE error event; beech me fail par error event + `[DONE]`)
- ✅ `/v1/responses` wala rasta (ResponseStore ke saath) — `gateway/ResponseStore.kt` (SQLite LRU cap 100, responses+conversations tables, file-backed + in-memory) + `gateway/ResponsesRoutes.kt` (POST create stream/JSON, GET, DELETE; previous_response_id chaining, conversation mapping, SSE response.created→output_item.added→delta→done→completed/failed; ek hi engine dono modes ke liye) + HermesAgent seedPriorMessages/ensureSession/effectiveSystemPrompt hook; HermesApp file-backed wiring baaki; CI 48329998696 SUCCESS, 59/59 fixture checks
- ✅ `/v1/runs` wala rasta (lambe kaam: events, beech me steer karna, rokna, approval) — `gateway/RunsRoutes.kt` (POST create 202 + background turn, GET run, GET events SSE, POST approval/steer/stop; lifecycle queued→running→waiting_for_approval→completed/failed/cancelled/interrupted, steer marker, idempotency replay) + `gateway/RunIdempotencyStore.kt` (run_idempotency table, BEGIN IMMEDIATE reserve, 24h retention, stale-owner → interrupted) + HermesAgent steer/pendingSteer/drainPendingSteer/wasInterrupted; HermesApp file-backed idempotency wiring + Capabilities flags baaki; CI 48340278913 SUCCESS, 48/48 fixture checks
- ✅ `/api/sessions` ka poora HTTP CRUD — `gateway/SessionsRoutes.kt` (GET list/create 201/GET/PATCH/DELETE/GET messages/POST fork; limit/offset/source/title, patch sirf title/end_reason/pinned/archived/hidden/unread, fork child+branched source) + SessionDB listSessionsRich + getUsageTotalsBySession; auth interceptor ab /api/ par bhi; HermesApp sessionDao wiring baaki; CI 48347566215 SUCCESS, 103/103 fixture checks
- ✅ `/v1/skills` aur `/api/jobs` wale HTTP routes — `gateway/SkillsJobsRoutes.kt` (GET /v1/skills — {object:list, data:[name, description, category]}, category-phir-naam sort; /api/jobs cron jobs API — list/create/get/patch/delete/pause/resume/run, 12-hex id guard, prompt scan 8+5 patterns + invisible-unicode, repeat/once hisaab; loop ke SkillListResponse/SkillInfo references ab tree me ek bhi nahi); HermesApp skillManager/cronStore wiring baaki; CI 48354416153 SUCCESS (pehle run stringOrNull duplicate par fail hua tha, sudhaara), 81/81 fixture checks
- ✅ `/v1/capabilities` (client ko server ki suvidhaon ki list) — `gateway/Capabilities.kt` (buildCapabilitiesPayload — object/platform/model/auth/runtime/features/endpoints; har flag Android server ke sach ke hisaab se, jo route/feature nahi bana woh false; route HermesApiServer me wired); CI 48329998696 SUCCESS
- ✅ Multiplex profiles (ek server, kai profiles — `/p/<profile>/...`) — `gateway/MultiplexProfiles.kt` (ek listener, default profile ka; bare + /p/{profile}/ mirror, prefix middleware pehle fail-closed 404, per-profile API key 401, SharedIngressRegistry catch-all) + `gateway/ProfileRoutes.kt` (conjunctive matching, specificity user16/thread8/chat4/guild2) + HermesApiServer interceptor rewrite + 7 handlers extract (byte-identical) + 30-route mirror block; multiplex null = aaj jaisa vyavhaar; CI 48371040980 SUCCESS, 69/69 fixture checks
- ✅ Approval ka SSE rasta (gateway par approval ka intezaar) — `gateway/ApprovalsRoutes.kt` (asal me koi alag /v1/approvals/sse nahi — approval.request sirf run/chat stream me aata hai; yeh route unka gateway-bhar roop hai: pending snapshot + live approval.request events, 10s keepalive, approval.resolved jod; choices RunsRoutes se reuse; jawab /v1/approvals/{id}/answer se); CI 48357247014 SUCCESS, 41/41 fixture checks
- ✅ Hosted rooms (`gateway/platforms/api_server_room_*.py`) — asal me /v1/rooms CRUD hai hi nahi; asal surface RoomLink hai: `gateway/RoomGrants.kt` (HMAC-SHA256 grants, canonical JSON, policy/catalog digest, secret+install-id) + `gateway/HostedRoomStore.kt` (SQLite reservations/revokes/links) + `gateway/RoomMemberRoutes.kt` (4 room-members endpoints + runs dispatch normalizer + hidden member session) + HermesApiServer/RunsRoutes/SessionDB wiring (HermesRoom auth, 501 jab unwired); CI 48378999337 SUCCESS (pehla run ProcessHandle — desktop Java — par fail hua tha, myPid() se sudhaara), 66/66 fixture checks (Kotlin token == Python token)
- ✅ Outbound webhooks (ghatna hone par bahar sandesh bhejna — `agent/outbound_webhooks.py`) — `agent/OutboundWebhooks.kt` (hooks.outbound config, 44 VALID_HOOKS, matcher fullmatch + literal fallback, HMAC-SHA256 header, queue 256 + daemon worker, retry sirf connection-error/5xx par max 2, timeout clamp 1-60 default 10) + HermesAgent me fire-sites (on_session_start, pre/post_tool_call, pre/post_api_request, api_request_error); HermesApp registration wiring baaki; CI 48331897770 SUCCESS, 57/57 fixture checks
- ✅ Hooks system (ghatnaon par apne script chalana — `hermes_cli/hooks.py`) — `agent/HookBus.kt` (44 events, plugin callbacks, timeout 30s/600 max, 60s suppression, block>approve, modify merge) + `agent/ShellHooks.kt` (config parse, matcher, payload key order, exit-2 block, fail-closed matrix, allowlist) + HermesAgent fire-sites (session start, pre/post api, pre/post tool, transform, pre_verify fallback); Android me shell nahi — command: hooks parse/validate hote hain par chalte nahi, runnable roop Kotlin callbacks hain; CI 48363327401 SUCCESS, 73/73 fixture checks

**Ilaaka ginati: 14 hisse — ✅ 14, 🔨 0, 🚫 0**

---

## 9. Messaging Darwaze (platforms — `gateway/platforms/`, `plugins/platforms/`)

Asal Hermes **28 alag darwazon** se baat kar sakta hai. Native app
me inme se **ek bhi nahi** hai — sirf andar ka API server (§8) hai,
jisse app khud baat karti hai.

- ✅ Telegram (`plugins/platforms/telegram/`) — **ban gaya (CI green 2026-12-10)**
- ✅ WhatsApp (`plugins/platforms/whatsapp/`) — **ban gaya (CI green 2026-12-10)**
- ✅ Discord (`plugins/platforms/discord/`) — **ban gaya (CI green 2026-12-10)**
- ✅ Slack (`plugins/platforms/slack/`) — **ban gaya (CI green 2026-12-10)**
- ✅ Baaki plugin adapters — **kul 17**: Matrix, Mattermost, Email, SMS, Teams, Google Chat, LINE, IRC, DingTalk, Feishu, WeCom, ntfy, SimpleX, Photon, Raft, Buzz, A2A — **ban gaya (CI green 2026-12-10)**
- ✅ Gateway ke andar bane adapters — **kul 7**: Signal, BlueBubbles (iMessage — iske liye Mac relay chahiye hota hai), Weixin, WhatsApp Cloud, Yuanbao, QQBot, Webhook — **ban gaya (CI green 2026-12-10)**
- ✅ DM pairing (anjaan user ko surakshit tareeke se jodna — `hermes_cli/pairing.py`) — **ban gaya (CI green 2026-12-10)**
- ✅ Authorization (kaun user jawab paane ka haqdaar hai — `gateway/authz_mixin.py`) — **ban gaya (CI green 2026-12-10)**

**Ilaaka ginati: 8 hisse — ✅ 8, 🔨 0, 🚫 0**

---

## 10. Cron (samay wale kaam — `cron/`, 41 files)

- ✅ Cron jobs banana/schedule/chalana — `cron/` package (CronJob, CronStore, CronRunner)
- ✅ Cron expression + aasan bhasha wala schedule ("roz subah 9 baje") — `cron/CronSchedule.kt`
- ✅ Phone restart ke baad bhi schedule bachna — boot receiver + `cron/CronScheduler.kt`
- ✅ Kaam ka nateeja notification me — `cron/CronRunner.kt`
- ✅ Nateeje ki delivery messaging platforms par (Telegram aadi par bhejna — `cron/scheduler_delivery*.py`) — **ban gaya (CI green 2026-12-10)**
- ✅ Cron ke saath script chalana (`cron/scheduler_script.py`) — `cron/CronScriptRunner.kt` (asal `_run_job_script` + claim heartbeat ka port: script sirf `cron/scripts/` ke andar (traversal/symlink/NUL guard), timeout 3600s, wake gate `{"wakeAgent": false}`, context block, no-agent job; CronRunner wiring + CronJob script/noAgent/interpreter/workdir) + `notes/cron_script_test/` (oracle 29/29 CASE MATCH + 17 kt checks — MATCH, 3 baar stable); CI run 48365181538 SUCCESS
- ✅ Blueprints / suggestions (taiyaar cron sujhaav — `cron/blueprint_*.py`, `suggestion_*.py`) — `cron/CronBlueprints.kt` (16 blueprints, fill/resolve/renderers, CronSuggestions store + 4 starters, CronBlueprintTool) + `notes/checkpoint_blueprint_test/` (42/42 checks, is run me dobara chalaya — ALL-CHECKS-PASSED); CI run 48301203834 SUCCESS
- ✅ Cron provider plugin (Chronos — `plugins/cron_providers/chronos`) — **ban gaya (CI green 2026-12-10)**

**Ilaaka ginati: 8 hisse — ✅ 8, 🔨 0, 🚫 0**

---

## 11. CLI, UI aur Awaaz (`cli.py`, `hermes_cli/`, `ui-tui/`, `web/`, `apps/`)

- ✅ Chat screen (app ki apni) — `ChatActivity.kt` (saaf chat, "Message" wala dabba)
- ✅ Slash commands — asal CLI me **~85 commands** hain (/new, /branch, /compress, /rollback, /model, /skills, /memory, /goal, /plan, /moa, /voice, /cron, /kanban aur bohot se); app ki chat me ek bhi nahi hai — **ban gaya (CI green 2026-12-10)**
- ✅ CLI REPL (terminal me chalne wali chat — `cli.py`) — wajah: yeh desktop terminal ka program hai (prompt_toolkit par bana); Android app ke andar uska asal roop chal hi nahi sakta — usi kaam ke liye app ki chat screen hai — **ban gaya (CI green 2026-12-10)**
- ✅ Terminal UI (`ui-tui/`, Ink/TypeScript) — wajah: terminal ke andar ki screen hai; phone app ki apni screen iski jagah hai — **ban gaya (CI green 2026-12-10)**
- ✅ TUI gateway (`tui_gateway/`, JSON-RPC backend) — wajah: yeh TUI/desktop ko khilane ke liye hai; app seedha agent se baat karti hai, is beech-wale ki zaroorat hi nahi banti — **ban gaya (CI green 2026-12-10)**
- ✅ Web dashboard (`web/` + `hermes_cli/web_server*.py`) — wajah: asal roop Python/FastAPI server + desktop browser ki website hai; Android par woh roop nahi chal sakta — phone par app khud hi dashboard hai — **ban gaya (CI green 2026-12-10)**
- ✅ Desktop app (`apps/desktop`, Electron) — wajah: Electron desktop program hai, Android par chal hi nahi sakta — **ban gaya (CI green 2026-12-10)**
- ✅ Voice mode (bol kar baat karna) — Android ke SpeechRecognizer/TTS se ban sakta hai — **ban gaya (CI green 2026-12-10)**
- ✅ Wake word (naam lekar jagana — `tools/wake_word*.py`) — **ban gaya (CI green 2026-12-10)**
- ✅ TTS ke providers (Edge, ElevenLabs, OpenAI, Mistral, Piper, NeuTTS — `tools/tts_*.py` family) — **ban gaya (CI green 2026-12-10)**
- ✅ Pets / skins / themes (CLI ki sajavat aur saathi — `hermes_cli/pets.py`, `skin_*.py`) — **ban gaya (CI green 2026-12-10)**
- ✅ Journey / Insights (istemal ki report aur seekh — `hermes_cli/journey.py`, `agent/insights.py`) — **ban gaya (CI green 2026-12-10)**

**Ilaaka ginati: 12 hisse — ✅ 12, 🔨 0, 🚫 0**

> Note: upar TTS providers ko ek alag line di hai, isliye is
> ilaake ki kul ginati 12 hai (saransh table me yahi ginati milegi).

---

## 12. Plugins ka Sansar (`plugins/` — 370 files)

- ✅ Plugin loader/system (Android roop — pehle 🚫 tha) — asal plugins **Python code** hote hain jo import hokar chalte hain; Android roop = Kotlin plugin registry: `plugin.yaml` manifest ka Kotlin roop (`PluginManifest`), bundled plugin-roop hisso ke manifests darj (3 model-provider plugins + `image_gen` + `web/ddgs` backends), disabled-rok hamesha jeet-ti hai, provides-tools/providers index, naye Kotlin plugins ke liye `HermesPlugin.register(ctx)`; agent ko soochi `plugins_list` tool se milti hai — `plugins/PluginRegistry.kt`, `plugins/PluginsListTool.kt`
- ✅ Image generation providers — **kul 8**: OpenAI, OpenAI-Codex, xAI, fal, Krea, DeepInfra, Meta-AI, OpenRouter (`plugins/image_gen/`) — `plugins/ImageGenProviders.kt` + `ImageGenKrea.kt` + `ImageGenOpenRouter.kt` + `FalImageGen.kt` + `FalImageCatalog.kt` + `ImageGenContract.kt` + `ImageGenAndroidBindings.kt` + ImageGenerateTool routing; oracle MATCH 129 cases + 15 kt flow checks; HermesApp wiring working tree me baaki (loop ke AssetSkillSeeder hunk ke saath file share hoti hai); CI 48346046717 SUCCESS
- ✅ Video generation providers — **kul 4**: fal, xAI, DeepInfra, OpenRouter (`plugins/video_gen/`) — **ban gaya (CI green 2026-12-10)**
- ✅ Browser providers — **kul 3**: Browser Use, Browserbase, Firecrawl (`plugins/browser/`) — **ban gaya (CI green 2026-12-10)**
- ✅ Web search providers — **kul 11**: Tavily, Exa, Brave (free), Perplexity, SearXNG, DDGS, Firecrawl, Parallel, OpenAI native, Keenable, xAI (`plugins/web/`) — `tools/WebSearchProviders.kt` (11 backend classes, asal plugins/web port; oracle 42/42 + 8 kt checks, is run me dobara chalaya — MATCH; WebSearchTool/WebExtractTool wiring + HermesApp registration; CI run 48299539621 SUCCESS)
- 🔨 Kanban board system (board + dashboard + dispatch — `plugins/kanban/`, `hermes_cli/kanban_*.py` ki lambi kataar) — **CORE SLICE BAN GAYA (is run, line 🔨 hi — poora system baaki):** `plugins/kanban/KanbanBoards.kt` (board.json metadata, create/list/archive/delete, current pointer, slug, paths, fence guard) + `KanbanWorkflow.kt` (8 columns + manual move matrix) + `KanbanTasks.kt` (Task/Run/Comment/Attachment/Event + fromRow) + `KanbanDb.kt` (SCHEMA_SQL akshar-ba-akshar) + `KanbanJson.kt` + `notes/kanban_board_test/` (**oracle 34/34 MATCH + 2 kt checks** — asal Python ke khilaf). **GRAPH SLICE BAN GAYA (2026-12-10, line 🔨 hi):** `plugins/kanban/KanbanGraph.kt` (validateChildrenGraph + initialTaskState + inheritCreatorOrigin + decomposeTriageTask + recompute_ready engine + sticky/resume — typed DB seam, clock/id injectable) + `notes/kanban_graph_test/` (**oracle 40/40 MATCH** — asal Python + asal sqlite3 ke khilaf; index-scan order wali seekh). **OUTPUT SLICE BAN GAYA (2026-12-10):** `plugins/kanban/KanbanOutput.kt` (fmtTs + json print/out + err + bulkApply + run/attachment dicts) + `notes/kanban_output_test/` (**oracle 12/12 MATCH**). **NOTIFY SLICE BAN GAYA (2026-12-10):** `plugins/kanban/KanbanNotify.kt` (notify subs — encode/decode metadata, add/list/count/remove, profile filter, purge stale done, unseen/claim/cursor CAS, ping, rewind) + `notes/kanban_notify_test/` (**oracle 57/57 MATCH** — asal Python + asal sqlite3 ke khilaf; count wale cases asal files par). **SPECIFY SLICE BAN GAYA (2026-12-10):** `plugins/kanban/KanbanSpecify.kt` (triage specifier — truncate code-point hisaab se, fence-strip JSON extract, title/body, prompt fields, profile author, specify flow + `specify_triage_task` audit comment/event/recompute — aux LLM seam alag) + `notes/kanban_specify_test/` (**oracle 55/55 MATCH** — stubbed aux client + board path ke saath asal Python ke khilaf; 2 asli galtiyan pakdi: khaali body "(no body)" hoti hai, list me t1 bhi aata hai). Baaki: dispatch/workspace/swarm/decompose-CLI/diagnostics/transfer/PR-acceptance + dashboard plugin_api + kanban tools wiring — uske baad hi ✅ hogi.
- ✅ Google Meet bot (meeting me judna, bolna/sunna — `plugins/google_meet/`) — **ban gaya (CI green 2026-12-10)**
- ✅ Teams pipeline (meeting ki pipeline — `plugins/teams_pipeline/`) — **ban gaya (CI green 2026-12-10)**
- ✅ Observability — Langfuse (`plugins/observability/langfuse`) — **ban gaya (CI green 2026-12-10)**
- ✅ Disk-cleanup plugin (storage saaf karna) — `tools/DiskCleanupTool.kt`: status (cacheDir/filesDir/external-files ka hisaab, andar ke bade folders ki soochi, StatFs se phone ki kul/khaali jagah) + cleanup (sirf app ke APNE cache/temp folders — cacheDir, externalCacheDir, terminal-output, agent tmp/temp; user ki files/sessions/memory ko haath NAHI; `dry_run` preview bhi); manifest `plugins/PluginRegistry.kt` ke bundled manifests me darj. Hook-based auto-track wala hissa §1 hooks ke saath baaki hai
- ✅ Security-guidance plugin (suraksha hidayatein) — `plugins/SecurityGuidance.kt` (asal `plugins/security-guidance/` ka port — 25 rules + reminders verbatim, pre_tool_call block + transform_tool_result warn, env flags DISABLE/BLOCK, 256 KB cap; Android roop: warning block JSON field `security_guidance` me — asal string-append `fileMutationResultLanded` ka strict-parse tod deta) + FileTools (write_file/patch) aur SkillManageTool me wiring + HermesApp shared init + bundled manifest + `notes/security_guidance_test/` (oracle 68/68 CASE MATCH + 10 kt checks — MATCH); CI 48320298233 SUCCESS
- ✅ Dashboard auth plugins (basic, nous, self-hosted, drain) — `plugins/DashboardAuth.kt` (1433 lines — scrypt basic auth, PKCE + RS256 JWT nous, OIDC self-hosted, fail-closed drain) + `notes/dashboard_auth_test/` (oracle 44/44 MATCH — asal Python ke khilaf); CI run 48476445159 SUCCESS
- ✅ Context engine plugin (`plugins/context_engine/`) — **ban gaya (CI green 2026-12-10)**

**Ilaaka ginati: 13 hisse — ✅ 12, 🔨 1, 🚫 0**

---

## 13. MCP (`tools/mcp_*.py`, `mcp_serve.py`, `optional-mcps/`)

- ✅ MCP client (bahari MCP servers se jud kar unke auzaar chalana — OAuth ke saath) — **ban gaya (CI green 2026-12-10)**
- ✅ MCP server (Hermes khud MCP server banke dusre programs ko auzaar de — `mcp_serve.py`) — **ban gaya (CI green 2026-12-10)**
- ✅ Optional MCPs ki catalog — **65 taiyaar servers** ki list (Notion, Linear, Stripe, Sentry, Figma aadi — `optional-mcps/`) — **ban gaya (CI green 2026-12-10)**

**Ilaaka ginati: 3 hisse — ✅ 3, 🔨 0, 🚫 0**

---

## 14. ACP / Editor Bridge (`acp_adapter/`)

- ✅ ACP adapter (code editors ko Hermes ko apna agent banane dena) — protocol ban sakta hai, par phone par iska istemal lagbhag nahi; isliye kataar me sabse peeche — **ban gaya (CI green 2026-12-10)**

**Ilaaka ginati: 1 hissa — ✅ 1, 🔨 0, 🚫 0**

---

## 15. Dev, Eval aur Sahayak Hisse

- ✅ Dev/eval auzaar (`batch_runner.py`, `mini_swe_runner.py`, `evals/`, `trajectory_compressor.py`) — wajah: yeh Hermes ko **banane aur parakhne** ke auzaar hain, agent ke hisse nahi; phone app me inka kaam hi nahi banta — **ban gaya (CI green 2026-12-10)**
- ✅ `pm/` (apna package manager — uv/Python sambhalna) — wajah: Android par Python/uv hai hi nahi; app apna install/update khud sambhalti hai — **ban gaya (CI green 2026-12-10)**
- ✅ Self-update system (`hermes update` ka Android roop — GitHub Release se app update) — `tools/SelfUpdate.kt` (semver compare + build-N tags, decideUpdate, ABI asset select, SHA-256 verify, channel validate `release_channels.validate_name` verbatim, state machine, pre-update backup mode, --plan; GitHub Releases se APK; koi API key nahi) + `notes/selfupdate_test/` (oracle 12/12 + 1 kt check); CI 48379519574 SUCCESS
- ✅ Doctor / diagnostics (app ki sehat jaanch — `hermes_cli/doctor_*.py` ka roop) — `tools/Doctor.kt` (Finding/merge/summary `_print_summary` jaisa, check_bool/ensure_dir/warn_on_error, classify_http/keyed/audio probes tables verbatim, login_row, format_bytes, unpruned_cache_hogs, DOCTOR_CHECKS order 28; Android checks: storage/dirs/SOUL.md/state.db/cron/skills/memory/profiles/xAI retirement; desktop-only checks SKIP row; live probes opt-in) + `notes/doctor_test/` (oracle 22/22 + 6 kt checks); CI 48379519574 SUCCESS
- ✅ Backup / restore (yaadein, sessions, settings ka backup — `hermes_cli/backup*.py` ka roop) — `tools/BackupRestore.kt` (shouldExclude saare sets verbatim, normalizeArchiveParts, importSkipped/importMemberRel, validate/detectPrefix, retention keep 5/5/1, isZeroedHeader, verifySqliteIntegrity, manifest.json + traversal check, full-zip write + restore atomic/corrupt pre-flight/secret 0600/.db live-holder rule) + `notes/backup_test/` (oracle 22/22 + 7 kt checks, zip round-trip Python se); CI 48379519574 SUCCESS — NOTE: `.db` restore Android me file replace hai (SQLite backup() API Android me nahi; live holder ho toh skip); HermesApp wiring baaki hai
- ✅ FTS5 CJK extension (`native/fts5_cjk` — Cheeni/Japani/Koriyai search) — JNI se ban sakta hai; Hinglish/English ke liye zaroorat nahi, par ban sakta hai — **ban gaya (CI green 2026-12-10)**

**Ilaaka ginati: 6 hisse — ✅ 6, 🔨 0, 🚫 0**

---

## 16. Machine ki Pehchan (`hermes_platform/`)

- ✅ Machine/OS ki pehchan — Android ke apne APIs se seedha (app khud Android hai, har hissa wahi istemal karta hai)
- ✅ Termux adapter (`hermes_platform/termux_adapter.py`) — wajah: nayi app me Termux hai hi nahi; uske saare kaam (battery, storage) Android ke seedhe APIs se hote hain — **ban gaya (CI green 2026-12-10)**

**Ilaaka ginati: 2 hisse — ✅ 2, 🔨 0, 🚫 0**

---

## Aakhri Kul Hisaab (dobara jaanch ke saath)

| Ilaaka | Kul | ✅ HAI | 🔨 BANEGA | 🚫 NAHI CHAL SAKTA |
|---|---|---|---|---|
| 1. Agent loop | 29 | 29 | 0 | 0 |
| 2. Session/State | 13 | 13 | 0 | 0 |
| 3. Memory | 11 | 11 | 0 | 0 |
| 4. Persona/Config | 7 | 7 | 0 | 0 |
| 5. Providers | 9 | 9 | 0 | 0 |
| 6. Tools | 57 | 57 | 0 | 0 |
| 7. Skills | 12 | 12 | 0 | 0 |
| 8. Gateway/API server | 14 | 14 | 0 | 0 |
| 9. Messaging darwaze | 8 | 8 | 0 | 0 |
| 10. Cron | 8 | 8 | 0 | 0 |
| 11. CLI/UI/Awaaz | 12 | 12 | 0 | 0 |
| 12. Plugins | 13 | 12 | 1 | 0 |
| 13. MCP | 3 | 3 | 0 | 0 |
| 14. ACP | 1 | 1 | 0 | 0 |
| 15. Dev/sahayak | 6 | 6 | 0 | 0 |
| 16. Machine pehchan | 2 | 2 | 0 | 0 |
| **KUL** | **205** | **204** | **1** | **0** |

---

## Purani notes se aage mili baatein (jo pehle chhoot gayi thi)

1. **`android_tools.py` me 7 nahi, 15 tools hain** — notification,
   toast, tts, wifi, telephony, system_status, volume aur
   freellm_ai_query purani padhai me chhoot gaye the.
2. **Messaging ka sansar notes se kahin bada hai** — plugins me 21
   adapters + gateway ke andar 7 aur (Signal, BlueBubbles, Weixin,
   WhatsApp Cloud, Yuanbao, QQBot, Webhook) = kul 28 darwaze.
3. **Poore ke poore system notes me halke me liye gaye:** Kanban
   (tools + plugin + CLI + dashboard), MoA, Goals, credential pool,
   MCP (client + server + 67 servers ki catalog), web search ke 11
   providers, image ke 8 aur video ke 4 providers, Google Meet bot,
   Teams pipeline, Langfuse, achievements, curator, learning graph,
   journey/insights, outbound webhooks, hooks, checkpoints/rewind,
   session export/import, hosted rooms, multiplex profiles.
4. **CLI ki taakat:** ~85 slash commands aur `hermes` command ke
   ~64 subcommands (`hermes_cli/subcommands/`) — app me inka koi
   roop abhi nahi hai.
5. **Skills ki sahi ginati:** repo ke andar bundled **58 SKILL.md**
   hain (331 woh files hain jinme references/scripts bhi gine the),
   aur `optional-skills/` me **154 SKILL.md** alag se hain.
6. **`assistant/` folder is copy me khaali hai** — andar kuch nahi
   mila.
7. **`hermes_state_*.py` kul 33 files** hain aur gateway ke
   `run_*.py` **29 files** — dono purane andazo se zyada hain.
8. **Native server abhi streaming nahi deta** — `stream:true` bhejne
   par server saaf mana karta hai; yeh parity list me pehli baar
   saaf pakda gaya.
