# FINAL PLAN — Android Hermes Agent

*Do plans ka mila hua antim roop: hamara RE plan (Phase 0–3 ki padhai par
bana) + Claude Code ka plan (CLAUDE_CODE_PLAN.md). Jaha dono mile, ek faisla.
Jaha alag hue, behtar wala liya hai aur wajah saath likhi hai. Saare daave
Phase 0–3 ki reports se hain — HERMES_MAP.md, HERMES_VERSION_MAP.md,
HERMES_PHONE_FIT.md aur notes/ wali 7 module notes.*

---

## 1. Antim faisla — kya banega

- **Ek native Android app, Kotlin me** — Hermes agent ka pura dimag
  (chat loop, providers, tools, skills, memory, persona) Android ke andar
  dobara banega. App khud Hermes hogi, seedha phone ke system par chalegi.
- **Koi Termux nahi, koi Ubuntu/proot nahi, koi Python nahi.** Python wala
  poora bojh (Python 3.14, uv, lockfile, 328 packages, 13 compiled
  packages ke 15–40 minute ke source builds) ek saath khatam
  (saboot: HERMES_PHONE_FIT §0, §4, §7).
- App ke andar ek **chhota HTTP server (port 8642, OpenAI-compatible)**
  bhi hoga — taaki Jenna jaisi koi bhi app/chat-screen is dimag se usi
  purane tareeke se baat kar sake (`/v1/chat/completions`, `/v1/models`,
  `/health`).
- **App ka naam aur package abhi khula hai** — yeh user tay karega.
  Is plan me koi naam pakka nahi kiya gaya (Claude Code ne apne plan me
  `com.hermes` package sujhaya tha — woh sirf uska udaharan tha, faisla
  nahi).

---

## 2. Mila hua naksha — har Hermes hisse ka Kotlin badlav

| Hermes hissa (Python) | Kotlin badlav | Kya mile / kya alag |
|---|---|---|
| `gateway/platforms/api_server.py` (aiohttp, port 8642) | **Ktor server** app ke andar, wahi routes, wahi JSON andaaz | Dono plans ek — Ktor hi chuna gaya. Routes ki list asal file ke `_CAPABILITY_ENDPOINTS` se pakki hai (notes/gateway §2). |
| `agent/` + root `run_agent.py` (AIAgent, conversation loop) | **Agent loop** Kotlin coroutines me — phase-dhancha: context banana → model bulana → tool round → retry/compression → finalize | Dono plans ek. Claude Code ne isey `HermesAgent`/`TurnLoop` kaha; naam se farak nahi, dhancha wahi hai jo asal loop ka hai (notes/agent §3). Pehle sirf **OpenAI-compatible (chat_completions) rasta**; Codex/Anthropic-native raaste BAAD ME (notes/agent §5). |
| `hermes_core/` (turn engine, persistence, compressor, interrupt) | **Core contracts** — TurnEngine ki soch, chhota SessionDB schema (Room), compressor Tier 1, ApprovalGate/InterruptBus | Claude Code ne bhi Room + WAL + FTS5 kaha — mila. Par schema ka faisla Phase 3 ki khoj se badla hai — dekho §3(c). |
| Root `hermes_state.py` + 30+ `hermes_state_*.py` (asal production SessionDB) | **NAHI uthega** — sirf reference | Phase 3 me pakka hua: asal wala DB multi-process gateway ki pareshaaniyon (routing, heartbeats, leases) se bhara hai; ek-process wali app ko woh nahi chahiye (notes/hermes_core §2 ⭐). |
| `providers/` + `plugins/model-providers/` (40+ profiles) | **Band registry** Kotlin me — pehle sirf 3 profiles: `custom` (OpenAI-compatible), `freellmapi`, chaaho toh `openrouter` | Claude Code ne aam OpenAI client sujhaya; hamari padhai kehti hai profile-contract (base_url, reasoning andaaz, model list ki fallback-soch) bhi utaarna hoga, warna model ka vyavhaar badlega (notes/providers §5). Folder-scan/import wali discovery NAHI hogi — compile-time band list, suraksha ke liye bhi sahi. |
| Model ko bulana (openai SDK + httpx + requests) | **OkHttp + kotlinx-serialization** ek hi client | Dono plans ek (HERMES_PHONE_FIT §7 bhi yahi kehta hai). |
| `tools/registry.py` + `model_tools.py` + `toolsets.py` | **ToolRegistry** Kotlin me — naam + JSON schema + handler + uplabdhata-jaanch (check_fn) wala wahi khayal, toolset wali chhaant ke saath | Claude Code ne registry ke dispatch ko "OkHttp ke through" likha tha — **galat**; dispatch asal me local handler chalata hai (notes/tools §3). OkHttp sirf network wale tools ke andar lagega. |
| `tools/android_tools.py` (7 tools, Termux-API commands par) | **Android ke seedhe APIs** — torch → CameraManager, battery → BatteryManager, clipboard → ClipboardManager, vibrate → Vibrator, camera → CameraX/intent, media → MediaPlayer/ExoPlayer | Dono plans ka lakshya ek (Termux-API khatam). Par Claude Code ki ek galti sudhaari gayi hai — dekho §3(a). Aur 7va tool (display) **nahi banega** — dekho §3(d). |
| Terminal tool (`tools/environments/local.py` aadi) | **Seemit in-app shell** — app ke apne sandbox ke andar hi | Claude Code ne "TextView + InputConnection wala TerminalEmulator" sujhaya tha; hamari padhai kehti hai yeh poore project ka **sabse kathin** hissa hai aur Android app ko asal shell nahi milta — seemit shell hi mumkin hai (notes/tools §5). Isiliye yeh kadam baad me, apni seema ke saath. Baaki environments (docker/ssh/modal/daytona) drop. |
| `skills/` (SKILL.md format, agentskills.io standard) | **Skill reader** — folder scan, frontmatter (YAML) padhna, index bana kar prompt me jodna, `skill_view` tool | Dono plans ek. Sabse aasan module: format nahi badlega, is repo ki skills aur Rin ki 3,786 skills **waise ki waise chalengi** (notes/skills §5). Pehle sirf **padhna**; skill khud banana/sudhaarna BAAD ME, user ki saaf anumati ke saath. |
| Persona (`persona_config.py` + `SOUL.md`) | **Persona settings** app me — naam, user ka naam, tone, bhasha; `persona.yaml` wala roop bhi chalega taaki bani hui pehchan waisi aa jaye | Claude Code ne sirf SOUL.md-assets sujhaya; asal system env + `persona.yaml` par tika hai (notes/memory-persona §2) — dono liye gaye. Gemini-3-only wala chhupa niyam (`agent/agent_init.py`) Kotlin me **saaf config-niyam** hoga, code me chhupa nahi — user chahe toh band kar sake (notes/agent §5). |
| Memory (`tools/memory_tool.py`, `agent/memory_manager.py`, memory providers) | **Built-in memory store** Room/SQLite par ek saaf table; turn-chakkar wahi: prefetch → prompt → commit. Bahari memory providers (holographic aadi) **NAHI** | Claude Code ne aam "memory table" kahi; hamari padhai do baatein jodti hai: (1) yaad-rakhne ki hidayat (memory_guidance) prompt me hu-ba-hu chahiye, warna yaado ka swabhaav badlega; (2) purani yaadein **migration** se aayengi, reset se nahi (notes/memory-persona §5). Bahari provider = data phone se bahar — is project ke vaade ke khilaf. |
| `cron/` (Python tick-loop scheduler) | **WorkManager / AlarmManager** se background kaam | Dono plans ek (Claude Code ne bhi cron ko drop karke WorkManager kaha). Par yeh **BAAD ME** hai — pehle chat wala core (HERMES_MAP §9). |
| `hermes_platform/` (machine ki pehchan, Termux adapter) | Android ke apne APIs se seedha — chhota sahayak hissa | HERMES_MAP §5: soch ZAROORI, code naya banega. Termux adapter ka koi kaam nahi. |
| `hermes_cli/` (settings, config, profiles) | App ki apni **settings screen**; config ka matlab reference se | HERMES_MAP §1: naksha zaroori, code nahi. |

---

## 3. Pakke sudhaar — jo dono plans se upar hain

Yeh chaar baatein kisi ek plan ki raay nahi — Phase 3 ki padhai se nikli
pakki khojein hain, aur antim plan inpar hi khada hai:

**(a) Torch = CameraManager, PowerManager NAHI.**
Claude Code ke plan me torch ke liye PowerManager likha tha — woh galat
hai. Android me torch `CameraManager.setTorchMode` se chalta hai.
Sudhaar karke plan me CameraManager rakha hai (notes/tools §5 ki
seedhe-API wali list ke saath).

**(b) Koi baked/hardcoded key NAHI.**
Asal freellmapi plugin ke code ke andar ek hardcoded fallback API key
mili hai (`FREELLM_DEFAULT_API_KEY` — notes/providers §2 ⭐; value kahi
nahi likhi gayi). Naye app me aisi key **bilkul nahi hogi**. Key sirf
**Android Keystore / EncryptedSharedPreferences** se aayegi. Aur user ka
pakka purana niyam is plan ka sabse upar wala niyam hai: **user ki saved
provider/model/key kabhi reset nahi hogi** — naye roop me bhi, update par
bhi nahi. Gateway wala `API_SERVER_KEY` bhi config-file se nahi,
Keystore se aayega (notes/gateway §5).

**(c) SessionDB chhote saaf schema se shuru hoga.**
Do SessionDB wali sachai Phase 3 me pakki hui: `hermes_core/persistence`
wala chhota saaf schema (sessions, messages, system_prompts + FTS5)
asal production wala **nahi** hai — asal wala root ke `hermes_state_*`
me hai, zyada tables ke saath. Faisla: **chhote schema se shuru**
(Room me hu-ba-hu utrega), asal wale ki extra tables (gateway_routing,
gateway_heartbeats, session_turn_leases, compression_locks aadi)
**nahi chahiye** — woh multi-process gateway ki pareshaaniyan hain,
app me ek hi process hoga (notes/hermes_core §2, §5). Ek session par
ek samay ek hi turn — yeh app ke andar ek saada lock se hoga.

**(d) Display tool (7va Android tool) NAHI banega.**
`tools/android_tools.py` me 6 nahi, **7 tools** hain — 7va `android_display`
ek `screen-boost` script par tika hai jo Termux ka poora path hardcode
karta hai (`/data/data/com.termux/files/usr/bin/screen-boost`). Woh
sirf user ke phone ki khaas taiyaari par chalta hai, aam Android par
ban hi nahi sakta (aur aam app ko display calibration badalne ki
anumati bhi nahi milti). Isiliye woh drop hai (notes/tools §2 ⭐, §5).

---

## 4. Banane ka kram — kadam-dar-kadam

Har kadam ke saath: kya banega, khatm hone ka **saboot** kya hoga,
aur kya **deliver** hoga. Ek kadam ka saboot mile bina agla kadam
"khatm" nahi maana jayega.

### Kadam 1 — Dhaancha + 8642 server + pehla chat round-trip (sabse badi gutthi pehle)

- **Kya banega:** Kotlin/Gradle project ka dhaancha (GitHub repo
  `android-hermes-agent` me); core contracts ki neev (chhota SessionDB
  schema Room me, TurnEngine wali soch); **Ktor server port 8642 par**
  — routes: `/v1/chat/completions`, `/v1/models`, `/health`; server ki
  key Keystore se.
- **Kyun pehle yahi:** Phone par gateway ka atka hua hissa yahi ilaaka
  hai — aiohttp phone wale install me aata hi nahi, isiliye 8642 wala
  server chupchaap band rehta tha (HERMES_PHONE_FIT §2). Aur
  zero-daemon guard (`gateway/run.py` Android dekhte hi `start_gateway()`
  ko False lautata hai — notes/gateway §3 ⭐) native app me **hoga hi
  nahi** — server app ka apna hissa hai. Sabse badi gutthi pehle suljhe
  toh aage ka saara kaam pakki neev par hoga.
- **Saboot:** Phone par app chale; `curl` (ya Jenna chat) se
  `POST localhost:8642/v1/chat/completions` par jawab aaye (streaming
  ke saath); `/health` jawab de; galat key par server saaf mana kare.
- **Deliver:** Chalta hua pehla APK (jaanch ke baad — §6) + test ka
  natija likha hua.

### Kadam 2 — Provider layer

- **Kya banega:** `ProviderProfile` wala contract Kotlin me; band
  registry me pehle `custom` + `freellmapi` profiles; OkHttp +
  kotlinx-serialization wala OpenAI-compatible client; `fetch_models`
  ki fallback-soch (server se list, na mile toh rakhi hui list);
  FreeLLMAPI ke liye `reasoning_effort` top-level wala andaaz
  hu-ba-hu; key sirf Keystore se (§3b).
- **Saboot:** App se FreeLLMAPI par asal model list aaye; user ki
  rakhi provider/model/key bina chhede chat ka model-call safal ho;
  key kahin code/file me plain na mile (jaanch report).
- **Deliver:** Provider wala hissa + uski jaanch report.

### Kadam 3 — Agent loop (dimag)

- **Kya banega:** Conversation loop ka core gol coroutines me:
  turn context (system prompt + history) → API call (retry ki neeti
  ke saath — rate-limit/auth-fail/khali-jawab ke alag ilaaj) → tool
  round → compression ka Tier 1 (purane tool results ka bina-kharche
  kaatna) → finalize (jawab + session save). Model/provider chunne
  ki precedence wali jaali (request > session > config) hu-ba-hu —
  yahi woh jaali hai jis se "model apne aap badal gaya" wali shikayat
  rukegi (notes/gateway §5).
- **Saboot:** Mock model ke saath poora turn test me chale; asal
  model ke saath tool maangne wala sawal sahi tool chala kar jawab
  de; lambi baat par compression chal kar baat aage badhe.
- **Deliver:** Agent loop + turn-loop test report.

### Kadam 4 — Memory + Session poora roop

- **Kya banega:** Kadam 1 ke SessionDB par poora session jeevan
  (banana, branch/fork, search FTS5 se, usage hisaab); built-in
  memory store (Room table) + memory tool; turn-chakkar: prefetch →
  prompt ke volatile hisse me memory/user blocks → turn ke baad
  commit; memory_guidance wali hidayat prompt me hu-ba-hu.
- **Saboot:** App band karke dobara kholne par purani baat aur
  yaadein wapas milein; ek session ki yaad dusre session me na ghuse;
  search se purana message mile.
- **Deliver:** Memory/session hissa + restart-persistence test report.

### Kadam 5 — Tools (auzaar)

- **Kya banega:** ToolRegistry + toolsets wali chhaant; file wala
  tool; Android ke 6 tools seedhe APIs se (§3a, §3d — display nahi);
  ApprovalGate ka Android roop (asal dialog/notification se anumati);
  InterruptBus (chal rahe turn ko rokna).
- **Saboot:** Har tool ka alag test — torch jale, battery % sahi
  aaye, clipboard set/get ho, photo bane; khatarnak kaam par anumati
  ka dialog aaye aur "na" par kaam ruke; beech me roka hua turn
  saaf ruke.
- **Deliver:** Tools wala hissa + tool-wise test report.

### Kadam 6 — Skills (sirf padhna)

- **Kya banega:** Skills reader — app ke skills folder ka scan,
  frontmatter padhna, index bana kar system prompt me
  `<available_skills>` block, `skill_view` tool. Platforms/
  prerequisites wali chhaant ka Android roop (jo skill phone par
  chal hi nahi sakti, woh model ko dikhe hi nahi).
- **Saboot:** Is repo ki ek asal skill aur Rin ki skills me se kuch
  chuninda skills load hokar sahi kaam par istemal hon; index prompt
  me sahi dikhe; na-chalne-wali skill chhaant me bahar ho.
- **Deliver:** Skills reader + load-test report.

### Kadam 7 — Persona

- **Kya banega:** Persona settings (naam, user ka naam, tone,
  bhasha) app ki settings se; `persona.yaml`/SOUL.md wala roop
  import ho sake; pehchan wala prompt-block; Gemini-3-only niyam
  ek **saaf on/off config** ke roop me (chhupa hua nahi).
- **Saboot:** Settings se naam/tone badalne par agle turn ke jawab
  me badlaav dikhe; purani persona file import karke pehchan
  hu-ba-hu aaye.
- **Deliver:** Persona hissa + import test report.

### Kadam 8 — Background kaam (cron ka badlav)

- **Kya banega:** WorkManager/AlarmManager se tay-samay wale kaam
  (cron expression parse karke); kaam ka nateeja app ke andar
  (notification/session me) pahunchaana. Python wala tick-loop
  nahi uthega.
- **Saboot:** Ek tay-samay wala chhota kaam asal me samay par chale
  aur nateeja sahi jagah mile; phone band/restart ke baad bhi
  schedule bacha rahe.
- **Deliver:** Background hissa + schedule test report.

### Kadam 9 — Aakhri jaanch (Phase 5 wala saboot-test)

- **Kya banega:** Poori app ki end-to-end jaanch — wahi pehla case
  study jo RE plan me tha: **8642 par chat round-trip** asal phone
  par, Jenna chat ko is naye app se jod kar; provider jawab, skill
  chalti hai, memory banti hai, tool chalta hai — har hisse ka
  chhota test.
- **Saboot:** `HERMES_TEST_REPORT.md` — kya chala, kya nahi,
  saboot ke saath.
- **Deliver:** Aakhri jaanch-wala APK + test report.

---

## 5. Khule sawal — banane ke samay saamne aayenge

1. **Phone par asal api_server chalu kaise hota hai?** Repo ke code
   me `start_gateway()` Android par turant False lautata hai, aur
   APIServerAdapter ko chalu karne ka koi dusra production rasta
   grep se nahi mila (notes/gateway §3 ⭐, §6). Mumkin wajah: phone
   par gaya snapshot is repo copy se alag hai (Phase 0 me lock-star
   par farak pehle bhi mila tha — HERMES_VERSION_MAP §3), ya Android
   pehchan waha lagti hi nahi. **Native app ke liye yeh sawal
   irrelevant hai** — naya server app ka apna hissa hoga, koi daemon
   guard nahi hoga. Phir bhi note rakha hai, taaki purani haalat se
   kuch seekhna ho toh sawal haath me rahe.
2. **Built-in memory store asal me file hai ya DB?**
   `tools/memory_tool_store.py` gehrai se nahi padha gaya;
   system_prompt me "USER.md" ke naam se file-roop ki bhaari
   sambhaavna hai, pakka saboot nahi (notes/memory-persona §6).
   **Purani yaado ka migration isi jawab par tikega** — Kadam 4 se
   pehle yeh pakka karna hoga.
3. **"Self-improving" dawa asal me kya badalta hai?**
   `agent/background_review.py` kab chalta hai aur skills/memory me
   asal me kya badlaav karta hai — comments padhe, poora vyavhaar
   pakka nahi (notes/agent §6, notes/skills §6). Skill **likhne**
   wala hissa (Kadam 6 ke baad ka BAAD ME kaam) isi jaanch ke baad
   hi uthega.
4. **Rin ki 3,786 skills ka format** is repo ke SKILL.md format se
   hu-ba-hu milta hai ya unme apne nishan hain — Kadam 6 ki pehli
   jaanch yahi hogi (notes/skills §6).
5. **Phone par kaun sa memory provider sakriya tha** (built-in hi,
   ya holographic bhi) — config jaanch baaki hai
   (notes/memory-persona §6). Migration ke liye jaanna hoga.
6. **Terminal ki asal seema** — app ke sandbox me seemit shell
   kitna kaam ka hoga, yeh Kadam 5 se pehle ki design-jaanch hai;
   tools note ki "sabse kathin hissa" wali baat abhi ek andaza hai,
   pakki jaanch nahi (notes/tools §6 — waha saaf nishan hai).
7. **Baked zip ke andar ka lock** kabhi khola nahi gaya (safety
   niyam) — isiliye phone par gaye snapshot ke baare me kuch baatein
   pakki nahi hain (HERMES_PHONE_FIT §8). Native rebuild ke liye
   iski zaroorat nahi padegi; sirf purani-yaad migration (sawal 2, 5)
   ke samay phone ki asal haalat bridge se jaanchni hogi.

---

## 6. Build route — pakki baat

- **Build GitHub Actions par hoga.** Muse ki apni machine (VM) par
  Gradle daemon nahi chalta — yeh pakki, pehle se jaanchi hui baat
  hai (fork hue daemon ki registry ~10 second me gayab ho jati hai;
  saaf state aur kam heap par bhi wahi natija). Isiliye local build
  ki koshish me samay nahi jayega — har build CI (GitHub Actions)
  se hoga, repo `radhesolanki319-pixel/android-hermes-agent`.
- **APK user ko jaanch ke baad hi jayega** — build safal hona kaafi
  nahi: version bump, signer ki jaanch, aur us kadam ka saboot-test
  (§4) pass hone ke baad hi delivery. Bina saboot ke "ho gaya" nahi.
- Coding ka kaam pakke niyam se: pehle Muse khud jaanch karegi,
  phir user ko dikhayegi — summary par andha bharosa nahi.

---

## 7. Jo NAHI banega — mili hui drop list

Dono plans aur Phase 1–3 ke faislo ki mili hui soochi:

| Hissa | Kyun nahi |
|---|---|
| Termux / Ubuntu / proot / Python runtime | User ki pakki hidayat — app khud native hogi |
| `pm/` (apna package manager, uv/lockfile) | Android app apna install/update khud sambhalegi (HERMES_MAP §16) |
| `web/` dashboard, `ui-tui/`, `tui_gateway/` | App khud hi screen/dashboard hai (HERMES_MAP §13–15) |
| `acp_adapter/` (editor bridge) | Phone app ko editor se judna nahi (HERMES_MAP §12) |
| `apps/desktop` (Electron desktop app) | Phone ke liye nahi (Claude Code drop list se mila) |
| `native/fts5_cjk` (C wala CJK search extension) | Hinglish/English ke liye SQLite ka built-in FTS5 kaafi hai (HERMES_MAP §10) |
| Asal `hermes_state_*` ki extra tables (routing, heartbeats, leases aadi) | Multi-process gateway ki pareshaaniyan; app ek-process hai (§3c) |
| `android_display` tool (7va) | Termux path hardcode; aam Android par ban hi nahi sakta (§3d) |
| Code ke andar baked/hardcoded API key | Suraksha — key sirf Keystore se (§3b) |
| Bahari memory providers (holographic, byterover, retaindb) | Data phone se bahar jayega; built-in store pehle kaafi hai (notes/memory-persona §5) |
| Cloud-sandbox terminal backends (docker, modal, daytona, vercel, singularity) | Phone ke core se bahar (HERMES_MAP §7) |
| 40+ provider profiles ka bojh | Pehle sirf custom + freellmapi (+ openrouter); baaki app update se aayenge (notes/providers §5) |
| Anthropic-native / Codex app-server wale api_mode raaste | Pehle sirf OpenAI-compatible rasta; baaki BAAD ME (notes/agent §5) |
| Plugins ka aam system (andar ke zyada tar plugins) | Design ka khayal rahega, samaan BAAD ME — pehle core (HERMES_MAP §11) |
| Gateway ke messaging adapters (Telegram, Discord, WhatsApp aadi) | BAAD ME — pehle sirf api_server wala darwaza (HERMES_MAP §2) |
| Skill khud banana/sudhaarna (likhne wala hissa) | BAAD ME — pehle sirf padhna; background review ki jaanch aur user ki saaf anumati ke baad (notes/skills §5) |
| Voice/local-ML ka bhari bojh (torch, sherpa-onnx, whisper extras) | Phone par itna bhari ML nahi; voice ke liye Android ke apne SpeechRecognizer/TextToSpeech (HERMES_PHONE_FIT §4) |
| Windows-only hisse (pywin32, tzdata aadi), dev/test auzaar | Matlab hi nahi (HERMES_PHONE_FIT §6) |

---

## Aakhri baat

Plan ka kram ek soch par tika hai: **sabse badi gutthi pehle**
(8642 wala server — jaha purana Hermes atka tha), phir dimag, phir
haath-pair, phir kalaayein aur pehchan, aur background sabse baad.
Har kadam saboot ke saath band hoga — aur user ki provider/model/key
aur uski yaadein, har kadam par, bina reset ke aage badhengi.

---

## ⚠️ SCOPE CORRECTION (2026-12-08 ~13:38 IST, user order — sabse upar)

User ne saaf kaha: use **pura ka pura asal Hermes agent** reverse-engineer
karke native Android ke liye rebuild chahiye tha — "Hermes jaisa" doosra
agent NAHI. Is plan ke chhote-scope wale faisle (chhota schema, TUI/web/
dashboard chodna, terminal seemit) user ki asal maang ke khilaf gaye —
woh scope ab **RAD** hai.

Naya niyam:
1. Hermes ke HAR module/tool ki poori parity list banegi (kya hai, native
   me hai ya nahi, nahi hai toh kab banega).
2. Jo hissa phone par chal sakta hai, woh native banega — bina chhante.
3. Jo hissa asal me phone par chal hi nahi sakta, woh list me saaf
   wajah ke saath likha jayega — chup chaap nahi chhodega.
4. Kaam tab tak "poora" nahi mana jayega jab tak parity list ke saare
   "ban sakta hai" wale hisse ban na jayein aur chat test pass na ho.
