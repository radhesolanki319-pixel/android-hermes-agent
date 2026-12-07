# HERMES_MAP — Phase 1: Hermes ka Poora Naksha

*Har baat ke peeche woh file hai jo asal me padhi gayi. Jaha padhai se
baat saaf nahi hui, waha saaf likha hai "pakka nahi". Aakar/file-ginti
`ls`/`du` se li gayi hai. Root ka naksha `repo/AGENTS.md` ke structure
wale hisse se milaya gaya hai.*

**Pehle ek badi sachai:** Hermes ek program nahi, ek **poora pariwar**
hai — ek hi dimag (agent core) ke upar CLI, messaging gateway, TUI,
desktop app aur web dashboard chalte hain. Phone-native (Kotlin) rebuild
ke liye isme se sirf kuch hisse chahiye; baaki bojh hai. Har hisse ke
aage wahi faisla likha hai: **ZAROORI / BAAD ME / NAHI CHAHIYE**.

---

## 1. `hermes_cli/` — Bahar ka darwaza (command aur settings)

- **Kaam:** `hermes` command yahi se chalta hai — chat, gateway, setup,
  model chunna, tools ki settings, config padhna-likhna, profiles,
  plugins ka loader, khud ko update karna, aur web dashboard ka server.
  User ki saari settings (`~/.hermes/config.yaml`) ka malik yahi hai.
- **Entry points:** `hermes_cli/main.py` (`pyproject.toml`:
  `hermes = "hermes_cli.main:main"`); gateway subcommand
  `hermes_cli/subcommands/gateway.py` (main.py me import dekha).
- **Kisse baat:** lagbhag sabse — gateway ko chalu karta hai, CLI chat
  me agent ko, dashboard ke liye `web/` ko, packages ke liye `pm/` ko.
- **Faisla: BAAD ME (naksha zaroori, code nahi).** Android app ka apna
  UI/settings hoga; par config ka matlab, profiles aur provider chunne
  ka tareeka samajhne ke liye yeh hissa reference hai.
  *(15 MB, 678 files — saboot: ls/du)*

## 2. `gateway/` — Sandesh wala darwaza (Telegram, Discord, aur phone ka api_server)

- **Kaam:** Ek hi process kai jagah se message leta hai aur jawab
  bhejta hai. Session sambhalna, kis ko jawab dena hai (authorization),
  streaming jawab, aur delivery ka hisaab yahi hota hai.
- **Entry points:** `gateway/run.py` (facade; andar ke hisse
  `gateway/run_*.py` me — startup, inbound, turn, shutdown;
  saboot: `gateway/AGENTS.md`). Platform adapters
  `gateway/platforms/` me hain — Telegram aadi zyada tar adapters
  `plugins/platforms/` me bhi hain (neeche plugins dekho).
- **⭐ Phone ke liye sabse khaas file:** `gateway/platforms/api_server.py`
  — OpenAI-compatible HTTP server, **default port 8642**
  (`DEFAULT_PORT = 8642`, line 218; docstring khud padha). Routes:
  `/v1/chat/completions`, `/v1/models`, `/api/sessions`, `/health`
  aadi. **Jenna ke andar Hermes se baat isi darwaze se hoti hai** —
  aur pichhli jaanch me gateway ka atka hua hissa bhi yahi ilaaka hai.
  Dhyaan: yeh server **aiohttp** par bana hai (file ke docstring me
  likha hai) — Phase 2 ki phone-fit jaanch ka pehla naam yahi hoga.
- **Kisse baat:** agent ko (`run_agent.py` ka AIAgent), state ko
  (sessions), cron ko (scheduled delivery), plugins ko (adapters).
- **Faisla: HISA-HISA.** api_server wala rasta **ZAROORI** (apni app me
  iska Kotlin roop chahiye — app ke andar ka chat darwaza). Gateway ka
  session/delivery wala dhancha **reference ke liye ZAROORI**. Telegram/
  Discord jaise bahari adapters **BAAD ME** (user ka Telegram remote
  wala plan Hissa 4 me tha). Baaki platforms **NAHI CHAHIYE** pehle.
  *(5.5 MB, 187 files)*

## 3. `agent/` — Dimag (asal sochne wala hissa)

- **Kaam:** Ek message ko jawab me badalne wala loop yahi hai —
  context jodna, model ko bulana, tool chalana, galti par dobara
  koshish, lambi baat ko chhota karna (compression), memory bulana,
  aur aakhri jawab taiyaar karna. Saath me provider-ke-khaas adapters
  (Anthropic aadi) aur chhote sahayak kaam (auxiliary) bhi yahi hain.
- **Entry points:** upar ka darwaza root ki `run_agent.py` hai
  (AIAgent facade — uski docstring khud padhi); loop ke hisse
  `agent/turn_facade.py`, `agent/conversation_loop.py` aur baaki
  `agent/turn_*.py` files me bante hain (ls saboot). Purana CLI
  darwaza: `agent/legacy_cli.py` (`hermes-agent` command).
  Customization: `agent/agent_init.py` me Gemini-3-only niyam hai.
- **Kisse baat:** providers se (model bulana), `model_tools.py` →
  `tools/` se (auzaar chalana), `hermes_state` se (session bachaana),
  `hermes_core/` se (turn/persistence ke sajhe hisse).
- **Faisla: ZAROORI — yahi poori app ki jaan hai.** Kotlin rebuild ka
  sabse bada aur sabse mehnat wala hissa yahi hoga. Provider-ke-khaas
  adapters me se sirf OpenAI-compatible rasta pehle chahiye, baaki
  **BAAD ME**.
  *(7.3 MB, 339 files)*

## 4. `hermes_core/` — Chhota sajha khazana

- **Kaam:** Sirf 4 chhote hisse: `turn/` (engine + context),
  `persistence/` (session DB, schema, WAL), `compressor/` (baat
  chhoti karna), `interrupt/` (beech me rokna). Yeh woh saaf contracts
  hain jinpar agent khada hai.
- **Entry points:** `hermes_core/turn/engine.py`,
  `hermes_core/persistence/session_db.py` (find saboot).
- **Ek uljhan, saaf likhi hai:** root me `hermes_state.py` + uske
  `hermes_state_*.py` bhai bhi SessionDB ka facade kehte hain
  (`repo/AGENTS.md`). `hermes_core/persistence/` aur `hermes_state_*`
  ka aapas ka rishta maine gehrai se NAHI padha — **pakka nahi**,
  Phase 3 ka sawal hai.
- **Faisla: ZAROORI.** Chhota hai, saaf hai — Kotlin me iska roop
  sabse pehle banna chahiye kyunki session/memory ki neev yahi hai.
  *(72 KB, sirf 12 files)*

## 5. `hermes_platform/` — Machine ki pehchan

- **Kaam:** "Main kis machine par hu" ka ek hi jawab — OS, Android
  hai ya nahi, Termux hai ya nahi, program kaha milega (resolver).
  Custom hissa: `termux_adapter.py` — battery/storage ki jaankari aur
  zero-background policy ke sahayak (khud padha).
- **Entry points:** `hermes_platform/host/` (facts),
  `hermes_platform/resolver/` (lookup), `hermes_platform/termux_adapter.py`.
- **Kisse baat:** jo bhi machine ki baat poochhe — khaas taur par
  `tools/android_tools.py` (`hermes_platform.host.facts` import
  karta hai, khud dekha).
- **Faisla: ZAROORI (soch ke roop me).** Kotlin rebuild me yeh hissa
  Android ke apne APIs se seedha banega — chhota hai, par har dusra
  hissa ispar tika hai.
  *(104 KB, 15 files)*

## 6. `providers/` + `plugins/model-providers/` — Model wali companies se baat

- **Kaam:** Har model-company (OpenAI, Anthropic, Gemini, OpenRouter,
  FreeLLMAPI, apna custom endpoint...) ka ek saaf "profile" — address,
  key ka tareeka, uski khaasiyat. Agent ko company badalne par code
  nahi badalna padta.
- **Entry points:** `providers/base.py` (`ProviderProfile` — khud
  padha: profile sirf bayan karta hai, client banana agent ka kaam
  hai); asal profiles `plugins/model-providers/` me hain — **40 se
  zyada** folders (ls saboot), unme `custom/` (phone ki config yahi
  istemal karti hai) aur user ka apna `freellmapi/` bhi hai.
  Khoj (discovery) `providers/__init__.py` se lazy hoti hai
  (saboot: `plugins/AGENTS.md` ki table).
- **Kisse baat:** agent (model bulate waqt profile padhta hai),
  `hermes_cli` (key/auth ke commands).
- **Faisla: ZAROORI.** User ka pakka niyam — provider/model/key kabhi
  reset nahi hoga — isi hisse ke design se bacha rahega. Pehle sirf
  OpenAI-compatible + custom + freellmapi roop chahiye; 40 providers
  ka bojh **NAHI CHAHIYE**.
  *(providers/ 60 KB, 3 files; profiles plugins ke andar)*

## 7. `tools/` + `toolsets.py` + `model_tools.py` — Auzaar (haath-pair)

- **Kaam:** Agent ke saare auzaar — file padhna-likhna, terminal
  chalana, web khojna, photo samajhna, aur phone wale khaas auzaar.
  Har tool `tools/registry.py` me khud ko darj karta hai;
  `model_tools.py` sabko ikattha karke model ke saamne rakhta hai
  aur bulawa aane par chalata hai (`handle_function_call()`);
  `toolsets.py` batata hai ki kis jagah kaun se auzaar dikhenge
  (saboot: `tools/AGENTS.md`, root `AGENTS.md`).
- **Khaas files:** `tools/android_tools.py` — user ke apne 6 phone
  auzaar (torch, battery, clipboard, vibrate, camera, media),
  Termux-API commands se chalte hain (khud padha).
  `tools/environments/` — terminal ke peeche ke maahaul: local,
  docker, ssh, modal, daytona, singularity (ls saboot).
- **Kisse baat:** agent (bulawa), registry ke through har tool file,
  `hermes_platform` (machine pehchan).
- **Faisla: HISA-HISA.** File, terminal (local), memory, skills wale
  auzaar **ZAROORI**. Android wale 6 auzaar **ZAROORI** — par Kotlin
  me ye Termux-API ki jagah Android ke seedhe APIs se banenge, aur
  behtar banenge. Browser ke bhari auzaar aur cloud-sandbox
  (docker/modal/daytona) backends **BAAD ME / NAHI CHAHIYE**.
  *(7.4 MB, 356 files)*

## 8. `skills/` (+ `optional-skills/`) — Seekhi hui kalaayein

- **Kaam:** Markdown me likhi hui kaam-karne-ki-vidhi wali files —
  agent kaam ke samay padh kar wohi tareeka apnata hai. Andar
  13 samoohe hain: apple, autonomous-ai-agents, creative, devops,
  email, media, note-taking, productivity, research, social-media,
  software-development, web + index-cache (ls saboot). Format
  agentskills.io khule standard par hai (saboot: `repo/README.md`).
  `optional-skills/` = saath aati hain par sakriya nahi hoti.
- **Kisse baat:** agent (kaam ke samay padhta hai), skills wala tool
  (`tools/` ke toolsets me `skills` toolset — `tools/AGENTS.md`).
- **Faisla: ZAROORI.** Format aur padhne-wala dhancha Kotlin me
  chahiye; andar ki skills waise ki waise chalengi. (Phone par Rin ki
  3,786 skills alag se seed hui thi — project records; woh is repo ki
  331 files se alag khazana hai.)
  *(3.7 MB, 331 files)*

## 9. `cron/` — Samay par khud chalne wale kaam

- **Kaam:** Ghadi wala naukar — tay samay par kaam uthana, chalana,
  aur jawab sahi jagah pahunchaana. Files: `cron/jobs.py`,
  `cron/scheduler.py` + `scheduler_*` bhai, `delivery_queue.py`,
  `executions.py` (ls saboot; root `AGENTS.md`). Customization:
  phone par lagatar background tick roknे wala guard
  (`cron/scheduler_thread.py` — naam verification dastavej se mila,
  file khud nahi kholi).
- **Kisse baat:** gateway (delivery ke liye), agent (kaam chalane ke
  liye).
- **Faisla: BAAD ME.** Zaroori hai (subah ki briefing, Render watch
  jaise kaam isi par honge) par pehle chat wala core bane. Android me
  iska roop phone ke apne alarm/work system jaisa hoga — Python wala
  tick-loop waisa ka waisa NAHI uthega.
  *(952 KB, 41 files)*

## 10. `native/` — Sirf ek C wala tukda

- **Kaam:** Poore `native/` me ek hi cheez hai: `fts5_cjk/` — SQLite
  ke FTS5 search ke liye C me likha extension, jo Cheeni/Japani/
  Koriyai aksharon ko search ke liye todta hai. Saath me uske
  `fts5_cjk.c`, bane hue sqlite headers aur `build.sh` (find saboot).
- **Faisla: NAHI CHAHIYE (abhi).** Hamari baat-cheet Hinglish/English
  me hai; SQLite ka built-in FTS5 uske liye kaafi hai. CJK zaroorat
  kabhi aayi toh **BAAD ME**.
  *(708 KB, 5 files)*

## 11. `plugins/` — Bahari judav ka system

- **Kaam:** Nayi taakat bina core chhuye jodne ka darwaza. Kinds:
  model-providers (upar), memory providers (`plugins/memory/`),
  platform adapters (`plugins/platforms/` — telegram, whatsapp,
  slack, discord, matrix samet ~22, ls saboot), context_engine,
  image_gen, video_gen, browser, computer_use, kanban,
  observability... Khoj ka malik `hermes_cli/plugins.py` ka
  PluginManager hai; plugins core files ko chhoo NAHI sakte
  (saboot: `plugins/AGENTS.md`).
- **Entry point:** `plugins/plugin_loader.py`.
- **Faisla: Design ZAROORI, samaan BAAD ME.** Apni app me bhi
  aage naye hisse jodne ka yahi saaf tareeka kaam aayega; par pehle
  core bane, plugins ka bojh baad me. Zyada tar andar ke plugins
  **NAHI CHAHIYE**.
  *(8.1 MB, 370 files)*

## 12. `acp_adapter/` — Editor se jodne wala darwaza

- **Kaam:** ACP (Agent Client Protocol) — code-editor jaise bahari
  program Hermes ko apna agent bana saken. Files: `entry.py`
  (`hermes-acp` command), `server.py`, `session.py` (ls +
  `pyproject.toml` scripts saboot).
- **Faisla: NAHI CHAHIYE.** Phone app ko editor se judna nahi hai.
  *(244 KB, 14 files)*

## 13. `tui_gateway/` — TUI/Desktop ke peeche ka server

- **Kaam:** Terminal UI aur desktop app ke liye JSON-RPC wala peeche
  ka hissa — UI jo kahe, yeh agent se karwa kar deta hai. Files:
  `entry.py`, `methods_*.py`, `event_publisher.py` (ls saboot;
  root `AGENTS.md`: "Ink terminal UI + its Python JSON-RPC backend
  (also serves Desktop)").
- **Faisla: NAHI CHAHIYE.** Apni app ka apna Android UI hoga; is
  RPC-contract ka design chaaho toh reference, code nahi.
  *(2.2 MB, 107 files)*

## 14. `web/` — Dashboard ki website

- **Kaam:** Browser me khulne wala dashboard (Vite + TypeScript SPA):
  settings, jaanch, aur andar asal TUI ka roop. Server
  `hermes_cli/web_server.py` + `hermes_cli/web_routers/` se chalta
  hai (root `AGENTS.md` routing table).
- **Faisla: NAHI CHAHIYE.** Phone par app khud hi dashboard hai.
  *(3.3 MB, 242 files)*

## 15. `ui-tui/` — Terminal wali screen

- **Kaam:** Terminal ke andar chalti hui rang-birangi chat screen
  (Ink/TypeScript). Peeche `tui_gateway/` se baat karti hai.
- **Faisla: NAHI CHAHIYE.** Android app ki screen iski jagah legi —
  bas iske saaf-chat wale anubhav se seekh lena hai.
  *(4.9 MB, 540 files)*

## 16. Root ki badi files (kisi folder me nahi)

| File | Kaam | Faisla |
|---|---|---|
| `run_agent.py` | AIAgent facade — asal turn loop ka darwaza (`agent/` ke peeche) | ZAROORI (agent ke saath) |
| `cli.py` | Terminal chat (REPL) + slash commands | BAAD ME (reference) |
| `hermes_state.py` + `hermes_state_*.py` (30+ files) | SessionDB — SQLite WAL + FTS5 search me sessions/yaadein (root `AGENTS.md`) | ZAROORI (hermes_core ke saath rishta Phase 3 me pakka karna hai) |
| `model_tools.py` / `toolsets.py` | Tools ki ikattha-soochi aur samoohe | ZAROORI (tools ke saath) |
| `hermes_constants.py` | `get_hermes_home()` — saari jagah ka ek pata | ZAROORI (soch) |
| `persona_config.py` | User ki customization: persona (JARVIS/Boss) | ZAROORI (apni app ki persona yahi se banegi) |
| `pm/` (696 KB, 57 files) | Apna package/environment manager (uv/python sambhalna) | NAHI CHAHIYE — Android app apna install/update khud sambhalegi |
| `hermes_bootstrap.py` | Har start par pehla chalne wala hissa | BAAD ME (reference) |

---

## Data Flow — Ek chat message, aane se jawab tak

Phone/Jenna wale raaste par (api_server wala), kadam-dar-kadam:

1. **Message aaya:** Koi OpenAI-compatible client (Jenna chat) →
   `POST http://localhost:8642/v1/chat/completions`, saath me
   `API_SERVER_KEY` → darwaza: `gateway/platforms/api_server.py`
   (docstring saboot).
2. **Gateway ne sambhala:** Adapter request ko gateway runner ko
   deta hai — `gateway/run.py` + uske `run_*.py` hisse: pehchan
   (kaun si profile/session), session ka purana hisaab load
   (saboot: `gateway/AGENTS.md` "Shape").
3. **Dimag ko bulaya:** Runner `run_agent.py` ke **AIAgent** ko
   kaam deta hai (`run_conversation` — AIAgent ki docstring aur
   run.py me naam mila; **theek-thaak hand-off wali line maine
   khol kar nahi dekhi — yeh kadam naksha-star par pakka hai,
   line-star par nahi**).
4. **Turn loop chala:** `agent/turn_facade.py` /
   `agent/conversation_loop.py` + `turn_*` hisse: pehle context
   jodta hai (system prompt + persona — `persona_config.py` /
   SOUL.md, memory ka bulawa), phir `agent/turn_api_call.py` se
   model ko bulata hai.
5. **Model se baat:** Provider profile `providers/__init__.py` ki
   khoj se milta hai (`plugins/model-providers/<naam>/`) — phone
   par profile = `custom`, address = FreeLLMAPI `/v1`, model =
   `qwen3-235b` (saboot: install script Step 8 ki config). Asal
   HTTP bulawa OpenAI-compatible tareeke se jata hai
   (`pyproject.toml` me `openai` SDK core dependency hai).
6. **Tool ka bulawa aaya toh:** Model auzaar mange toh
   `model_tools.py` ka `handle_function_call()` →
   `tools/registry.py` → sahi `tools/*.py` handler chalta hai
   (jaise `tools/android_tools.py` phone par Termux-API command
   chalata hai, ya file/terminal `tools/environments/local.py`
   se). Nateeja wapas loop me — **yeh gol chakkar tab tak chalta
   hai jab tak model aakhri jawab na de de** (`agent/turn_finalizer.py`
   / `turn_final_response.py`).
7. **Yaad bachi:** Session aur messages `hermes_state.py` wale
   SessionDB me (SQLite, WAL mode, FTS5 search) `~/.hermes` ke
   andar surakshit hote hain (root `AGENTS.md` saboot).
8. **Jawab gaya:** Aakhri text wapas kadam 2 → 1 ke raaste
   api_server ke HTTP response (ya streaming) se client tak.

**Dusra raasta (messaging):** Telegram/WhatsApp se message aaye toh
kadam 1 par api_server ki jagah `plugins/platforms/<naam>/adapter.py`
ya `gateway/platforms/` ka adapter hota hai; kadam 2 ke baad ka
rasta **bilkul wahi** hai — yahi Hermes ki taakat hai: ek dimag,
kai darwaze.

---

## Kul mila kar — Kotlin rebuild ka bhoj

- **ZAROORI (pehle):** agent loop, hermes_core, hermes_state,
  providers (sirf OpenAI-compatible/custom/freellmapi), tools ke
  chuninda hisse (file, local terminal, memory, skills, android),
  skills format, api_server ka Kotlin roop, hermes_platform ki soch,
  persona.
- **BAAD ME:** gateway ke baaki adapters (Telegram aadi), cron,
  plugins ka system, CLI ke settings-wale hisse.
- **NAHI CHAHIYE:** acp_adapter, tui_gateway, web, ui-tui, pm,
  native/fts5_cjk, cloud-sandbox backends, desktop (`apps/`).
