# FINAL PLAN — Android Hermes Agent (Native Kotlin Rebuild)

*Dono plans ko mila kar ek pakka antim plan. Muse ki Phases 0–3 ki padhai
(HERMES_VERSION_MAP, HERMES_MAP, HERMES_PHONE_FIT, notes/) + Claude Code
ki doosri rai (CLAUDE_CODE_PLAN.md). Jaha dono mile, wahi faisla pakka.
Jaha farak tha, waha neeche §2 me kaun sa chuna aur kyun — likha hai.*

**Date:** 2026-12-08 · **Lakshya (user ki pakki hidayat):** koi Termux nahi,
koi Ubuntu nahi. Hermes ke pure code ko reverse engineer karke Android ke
liye native dobara banana hai. App khud Hermes hogi, seedha phone par chalegi.

---

## 1. Dono plans me kya-kya mila (pakke faisle)

| Baat | Dono ne kya kaha |
|---|---|
| 8642 server (aiohttp ki jagah) | **Ktor** server, wahi routes |
| Session/memory DB | **Room** (SQLite, WAL + FTS5) |
| Model se baat | **OkHttp + kotlinx-serialization**, OpenAI-compatible |
| Android ke 6–7 auzaar | Android ke seedhe APIs, Termux-API nahi |
| Skills | Markdown waisi ki waisi, `assets/skills/`, parser Kotlin me |
| Persona | SOUL.md / config se |
| Drop karna hai | `pm/`, `tui_gateway/`, `web/`, `ui-tui/`, `acp_adapter/`, `native/fts5_cjk/`, cloud sandboxes, Windows-only, desktop |
| Cron (Python) | **WorkManager / AlarmManager** (Android wala) |
| Turn loop | Coroutines se, wahi kadam: context → model → tool round → final jawab |

Do alag soch ka ek hi natija aana achha sanket hai — buniyaad pakki hai.

---

## 2. Jaha farak tha — antim faisla

### (a) Torch ka API — Claude Code galat tha, Muse sahi
- Claude Code ne likha: torch ke liye `PowerManager`.
- **Sahi: `CameraManager.setTorchMode()` + `FLASHLIGHT` permission.**
  PowerManager ka torch se koi lena-dena nahi hai.
- Banane ke samay yahi lagega. (Muse ne jaanch me pakda tha.)

### (b) Terminal tool — Claude Code ka jawab kamzor hai
- Claude Code ne likha: `TextView + InputConnection`.
- Yeh sirf screen dikhane ka tareeka hai, asal shell nahi.
- **Antim faisla:** terminal tool is project ka sabse kathin hissa hai.
  Android app ke andar asal shell sirf app ke apne sandbox me seemit
  chalega. Iska design Phase 4 ke pehle kadam me alag se tay hoga —
  pehle core (chat + server + tools) bane, terminal tool uske baad.
  Koi jaldi wala jugaad nahi.

### (c) Kaun sa SessionDB — chhota saaf wala ya asal production wala
- `hermes_core/persistence/session_db.py` (12 files, ~1,111 lines) saaf
  aur chhota hai — Claude Code ne isi ko liya.
- Par asal production wala root me hai: `hermes_state.py` (1,720 lines)
  + 30+ `hermes_state_*.py` bhai — zyada tables, saalo ki parat.
- **Antim faisla:** Room entities **chhote wale schema se shuru** hongi
  (sessions, messages, system_prompts SHA-256 dedupe, FTS5) — par
  production wale ke extra fields (usage hisaab, portability, telegram
  wale columns) ko build se pehle ek baar mila kar dekhna hoga, taaki
  purani yaadein (phone par bani sessions) naye DB me aa sakein.
  Yeh milaan build ka pehla chhota kaam hai.

### (d) Zero-daemon wali gutthi — Claude Code ke plan me hai hi nahi
- Phase 3 ki khoj: purane code me `if is_android() ...` dekhte hi
  gateway khud ko band kar deta hai (`gateway/run.py`, `ZERO_DAEMON_MODE`).
  Isiliye phone par server chalta kaise hai — yeh ab bhi aadha khula hai.
- **Antim faisla:** Kotlin app me aisa koi guard **hoga hi nahi**.
  8642 server app ka apna hissa hoga, foreground service se chalega.
  Phone par server band hone ka purana dard is design se khatam.
  (Baked zip wale phone version ka raaz — guard waha kaise bacha — ab
  bekaar hai, kyunki naya roop us code ko istemal hi nahi karega.)

### (e) Andar-likhi key — Phase 3 ki suraksha wali khoj
- Purane code ke andar ek **hardcoded fallback API key** mili hai
  (providers note §2 — value kahi nahi likhi gayi hai).
- **Antim faisla (pakka niyam): naye roop me koi andar-likhi key nahi
  hogi.** Key sirf user ki save ki hui — EncryptedSharedPreferences /
  Android Keystore me — aur kabhi reset nahi hogi. Fresh install par
  bhi default key nahi; pehli baar key user se lekar save hogi.
- API_SERVER_KEY ki shart waisi hi rahegi jaisi purane code me thi:
  16 characters se chhoti ya placeholder ho toh server shuru hi na ho.

### (f) Compression — do compressor, ek faisla
- `hermes_core` me chhota compactor (Tier 1: purane tool results kaatna;
  Tier 2: model se saar) aur `agent/` me bada production compressor.
- **Antim faisla:** chhote wale ka dhancha (two-tier) base hoga;
  production wale ka vyavhaar (kab kaatna, kab saar banana) reference
  hoga. Pehle version me Tier 1 hi kaafi hai; Tier 2 (model se saar)
  baad me.

### (g) Skills: padhna pehle, likhna baad me
- Skills ka format **nahi badlega** — ek bhi skill dobara nahi likhni
  padegi. Rin ki 3,786 skills bhi isi format ki ummeed hai (milaan
  build se pehle).
- **Antim faisla:** pehle version me agent skills sirf **padhega aur
  chaleyega**. Skills khud banana/sudhaarna (likhne wala hissa) pehle
  NAHI uthega — suraksha aur background-review ka vyavhaar pehle
  samajhna baaki hai. Likhne wala hissa baad me, user ki saaf anumati se.
- `prerequisites.commands` (jaise `memo`, `brew`) phone par matlab-hiin
  hai — Android ke liye "kis skill ko kaun sa Android tool chahiye"
  wala naya tag banana padega, warna model aisi vidhi apnayega jo phone
  par hai hi nahi.

---

## 3. Antim architecture — Kotlin me kya banega

```
app/
├── src/main/java/com/hermes/
│   ├── agent/        # TurnLoop.kt, HermesAgent.kt (facade)
│   │                 # turn ke kadam: context → api call → tool round
│   │                 #   → retry/recovery → finalizer (conversation_loop
│   │                 #   ke phase-dar-phase dhanche jaisa)
│   ├── core/         # TurnContext, TurnBudget, ContextCompressor
│   │                 #   (hermes_core ka saaf contract)
│   ├── gateway/      # HermesApiServer.kt (Ktor, port 8642)
│   │                 #   routes pehle: /v1/chat/completions,
│   │                 #   /v1/models, /health
│   │                 #   baad me: /v1/responses, /v1/runs (SSE),
│   │                 #   /api/sessions, /v1/skills
│   ├── providers/    # ModelProvider.kt, OpenAIClient.kt (OkHttp)
│   │                 #   profiles: custom + freellmapi pehle;
│   │                 #   40 providers ka bojh NAHI
│   ├── tools/        # ToolRegistry.kt, ModelTools.kt
│   │                 #   (handle_function_call jaisa dispatch)
│   │                 #   + AndroidHardwareTools.kt (7 auzaar, §4)
│   ├── skills/       # SkillManager.kt, Skill.kt (Markdown parser)
│   ├── persistence/  # SessionDB.kt (Room), SessionDao.kt
│   │                 #   sessions / messages / system_prompts / FTS5
│   ├── persona/      # PersonaManager.kt (SOUL.md / config.yaml)
│   ├── memory/       # MemoryTool.kt (Room memory table)
│   ├── scheduler/    # BackgroundScheduler.kt (WorkManager — BAAD ME)
│   └── HermesApp.kt  # Entry point
├── src/main/assets/  # SOUL.md, skills/
└── build.gradle.kts  # Ktor, Room, OkHttp, kotlinx-serialization,
                      #   coroutines, Markwon (versions build ke samay
                      #   taaza check karke pin karna — Claude Code ke
                      #   2.3.7 / 2.6.1 starting pins hain, antim nahi)
```

**Kotlin me badli-list (Phase 2 §7 se, dono plans se mili hui):**

| Python cheez | Kotlin/Android badli |
|---|---|
| Python 3.14 + uv + lockfile (328 pkg) | Kuch nahi — Gradle + version catalog |
| aiohttp (api_server, 8642) | Ktor server, wahi routes |
| openai SDK + httpx + requests | OkHttp + kotlinx-serialization |
| pydantic + pydantic-core (Rust) | kotlinx-serialization data classes |
| jiter (Rust JSON) | kotlinx-serialization |
| cryptography + PyJWT | Android Keystore + java.security + JWT lib |
| SQLite stdlib + aiosqlite | Room (WAL + FTS5 built-in) |
| psutil (git-pin, C build) | ActivityManager + /proc |
| nemo-relay (Android par band) | Android lifecycle + WorkManager |
| uvloop (Android par band) | Kotlin coroutines |
| Pillow + pillow-heif (C build) | BitmapFactory + ImageDecoder + Coil |
| croniter | Cron parser + WorkManager/AlarmManager |
| python-dotenv + truststore + certifi | EncryptedSharedPreferences + system trust store |
| Termux-API wale android tools | Android ke seedhe APIs (§4) |
| 13 compiled packages ke 15–40 min builds | Kuch nahi — Gradle se seedha APK |

---

## 4. Android ke auzaar — pakki list

| Auzaar | Android API (antim) |
|---|---|
| torch | **CameraManager.setTorchMode()** (FLASHLIGHT) — PowerManager NAHI |
| battery | BatteryManager |
| clipboard | ClipboardManager |
| vibrate | Vibrator |
| camera | CameraX / intent |
| media | MediaPlayer / ExoPlayer |
| display (screen-boost) | **NAHI banega** — Android aam app ko display calibration badalne nahi deta |

File, local terminal (seemit sandbox — §2b), memory, skills wale auzaar
bhi ZAROORI. Browser wale auzaar BAAD ME (WebView roop me).

---

## 5. Banane ka order — kadam-dar-kadam

1. **Project skeleton + Room DB** — Gradle project, Room entities
   (sessions/messages/system_prompts/FTS5), production `hermes_state`
   se field-milaan pehle.
2. **Provider client** — OkHttp + kotlinx-serialization, OpenAI-compatible;
   FreeLLMAPI (backup `/v1`, model qwen3-235b) sirf fresh-install default
   ke roop me — stored provider/model/key kabhi override nahi.
3. **Turn loop** — HermesAgent + TurnLoop, conversation_loop ke phases
   jaisa; retry/recovery aur Tier-1 compression ke saath.
4. **Ktor server (8642)** — pehle `/v1/chat/completions`, `/v1/models`,
   `/health`; streaming (SSE) ke saath. API_SERVER_KEY guard (16+ chars).
5. **Tools + Skills + Persona + Memory** — 7 Android auzaar, SkillManager,
   PersonaManager, memory table. Terminal tool ka design isi kadam me
   alag se tay hoga.
6. **Jenna se jodna** — Jenna ka chat darwaza Kotlin app ke 8642 ki taraf;
   pehla saboot: chat round-trip (Phase 5, case 1).
7. **BAAD ME** — cron/WorkManager, Telegram aadi adapters, MCP client,
   voice stack, browser automation, doc extraction, skills likhne wala hissa.

**Koi build tab tak nahi jab tak kadam 1–4 ka core taiyaar na ho.**
Har kadam ke baad user ko natija — EK BAAR ME SAB wala niyam builds par
hai, plan par nahi.

---

## 6. Pakke niyam (dono plans + user ke purane niyam)

- Koi Termux / Ubuntu nahi — pure native Android.
- User ka provider / model / key **kabhi reset nahi** hoga; koi andar-likhi
  key nahi; key sirf Keystore/EncryptedSharedPreferences me.
- Fresh install par bhi default key nahi — key pehli baar user se lekar
  save hogi.
- Har daave ke saath saboot (file, test) — bina saboot "ho gaya" nahi.
- Agent ki summary par andha bharosa nahi — har report Muse khud file
  khol kar jaanchegi (purani seekh).
- Chat screen saaf rahegi — agent ka jawab saada text, code/file-naam
  chat me nahi (Jenna wala saaf-chat niyam yaha bhi).
- Koi chibi/bacchi-style character nahi — adult proportions hi (agar
  character kabhi bane toh).

---

## 7. Saboot ke test (Phase 5) — pehle se tay

1. **Chat round-trip via 8642** — Jenna → Kotlin app → Jenna; yahi
   atke hue gateway ka pehla saboot hoga.
2. **Android tools bina Termux** — torch, battery, clipboard seedha chalenge.
3. **Skills execution** — `assets/skills/` se sample skill chalegi.
4. **Memory persistence** — app band karke kholo, session yaad rahe.
5. **Provider jawab** — FreeLLMAPI se model ka jawab, retry ke saath.
6. **Unit + integration** — Robolectric (Android APIs), Ktor Testing
   (HTTP server), Room Testing (DB, in-memory).

---

## 8. Khule sawal (build se pehle / build ke dauraan suljhane hain)

1. Production `hermes_state_*` ke extra fields ka Room se milaan (§2c).
2. Terminal tool ka asal design — sandbox me kitna shell mumkin hai (§2b).
3. `hermes_state` vs `hermes_core` — gateway sessions asal me kaunsa DB
   istemal karta hai (notes se: gateway asal `hermes_state` wala DB
   istemal karta hai — build me pakka karna).
4. Background review / "self-improving" dawa kitna sach hai — poori file
   abhi nahi padhi; skills likhne wale hisse se pehle jaanch.
5. Rin ki 3,786 skills ka format-milaan — ummeed hai ek jaisa hai,
   saboot nahi.
6. `~/.hermes/skills/` vs repo wali skills — `get_skills_dir()` ka poora
   rasta abhi nahi khola.
7. Ktor/Room/OkHttp ke versions build ke samay taaza check karke pin karna.

---

## 9. Sources (is plan ki neev)

- `HERMES_VERSION_MAP.md` (Phase 0) — repo copy vs baked zip, 3 farak.
- `HERMES_MAP.md` (Phase 1) — 16 hisse, data flow, ZAROORI/BAAD ME/NAHI.
- `HERMES_PHONE_FIT.md` (Phase 2) — aiohttp ki kami hi gateway atka hone
  ki wajah; 328 packages → 78 termux closure → Kotlin me sab khatam.
- `notes/` (Phase 3) — agent, gateway, hermes_core, memory-persona,
  providers, skills, tools — 7 zaroori modules ki gehri padhai.
- `CLAUDE_CODE_PLAN.md` — Claude Code ki doosri rai (FreeLLM par
  claude-sonnet-4.5), Muse ne jaanch karke rakha; torch wali galti
  note karke sudhaari gayi.
- `HERMES_RE_PLAN.md` — asal plan; Phase 4 ka roop user ki nayi hidayat
  se Kotlin rebuild hai.
