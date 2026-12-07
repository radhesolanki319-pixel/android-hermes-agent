# HERMES_PHONE_FIT — Phase 2: Phone par chalne ki jaanch (runtime sach)

*Padhai sirf text par hui hai — `pyproject.toml` aur `uv.lock` padhe gaye,
gateway/api_server aur install script ke hisse padhe gaye. Kuch chalaya,
install ya build NAHI kiya gaya. Jo baat saboot se nahi mili, woh saaf
"pakka nahi" likhi hai. Lakshya wahi hai jo plan me likha hai: **koi Termux
nahi, koi Ubuntu nahi — Kotlin me native Android rebuild**. Isliye har
dependency ka faisla isi nazar se likha hai: uska **role** Kotlin me
rakhna hai / Android equivalent chahiye / chhod dena hai.*

**Date:** 2026-12-07 · **Source:** `~/workspace/antigem-personal/hermes-agent-repo/`
(`pyproject.toml` 932 lines, `uv.lock` 7,387 lines, 328 packages)

---

## 0. Upar ki 5 badi baatein

1. **Atke hue gateway ki wajah mil gayi (sabse badi khoj).** Phone wali
   install (`uv sync --locked --extra termux`) me **aiohttp aata hi nahi**
   — lock ke hisaab se `[termux]` extra me aiohttp hai hi nahi. Aur
   `gateway/platforms/api_server.py` (port 8642) bina aiohttp ke chupchaap
   `connect()` se `False` lautata hai ("aiohttp not installed" warning).
   Matlab gateway ka darwaza isiliye band rehta hai — server ka code
   maujood hai, uska engine install hi nahi hota.
2. **Lock me sirf 5 packages ke Android wheels hain** (poore lock me):
   aiohttp, charset-normalizer, resvg-py, sherpa-onnx, sherpa-onnx-core.
   Phone wale install (termux closure = 78 packages) me **13 compiled
   (C/Rust) packages** hain jinhe phone par source se banana padta hai —
   install script khud kehta hai "Rust/C builds ki wajah se 15-40 minute
   lag sakte hain" (Step 7).
3. **psutil wala lock abhi bhi kharab hai.** Repo copy ke `uv.lock` me
   Android par psutil **git se pin hai (8.0.0, commit 380bd2b)** — koi
   wheel nahi, source build chahiye. Aur install script ki Step 6 wali
   jaanch aise lock ko dekhte hi **install rok deti hai**
   (`hermes-lock-psutil-git-pinned`). Yeh Phase 0 wali chetavni ka lock-
   star par saboot hai.
4. **nemo-relay aur uvloop phone par pehle se band hain** — pyproject ke
   markers khud kehte hain: nemo-relay ka marker Android ko saaf mana
   karta hai ("'android' not in platform_release"), uvloop `[termux]`
   se bahar hai (libuv Android/Termux par build nahi hota). Dono ka role
   Kotlin me dobara banana hoga, Python wala rasta nahi chalega.
5. **Kotlin rebuild me Python ka poora bojh khatam ho jata hai.**
   Python 3.14, uv, lockfile, 328 packages, Rust/C builds — yeh sab
   ek saath khatam. Badle me chahiye: HTTP client (OkHttp), JSON (kotlinx),
   SQLite (Room), HTTP server (Ktor), aur Android ke apne APIs (battery,
   torch, clipboard, alarm). Neeche §7 me poori badli-list hai.

---

## 1. Python version

- `pyproject.toml`: `requires-python = ">=3.11,<3.15"`, par comments saaf
  kehte hain — **asal me sirf Python 3.14 supported hai** ("we *only*
  support 3.14").
- `uv.lock` header: `requires-python = ">=3.11, <3.15"`, resolution
  sirf `python_full_version >= '3.14'` ke liye (do markers: android aur
  non-android).
- Install script (Step 7) shart rakhta hai: `PYVER = 3.14` nahi toh
  `fail "python-not-3.14-got-$PYVER"`.
- **Kotlin faisla:** Python version ka sawal hi khatam. Rebuild me koi
  Python runtime nahi hoga — yeh poori Phase 2 ki sabse badi raahat hai.

---

## 2. Dard point 1 — aiohttp aur atka hua gateway (8642)

### Kya mila (file-dar-file)

- `gateway/platforms/api_server.py` line 2: docstring — "OpenAI-compatible
  API server platform adapter **(aiohttp)**". Port 8642 default hai
  (Phase 1 me line 218 se pakka).
- Lines 130-135: import **lazy** hai —
  `try: from aiohttp import web; AIOHTTP_AVAILABLE = True` /
  `except ImportError: AIOHTTP_AVAILABLE = False`.
- Line 4454-4457, `connect()` ke andar:
  `if not AIOHTTP_AVAILABLE: logger.warning("aiohttp not installed");
  return False` — matlab aiohttp na ho toh server **bina shor kiye**
  shuru hi nahi hota; gateway us adapter ko band samajhta hai.
- Dusri rok (wahi function me): `API_SERVER_KEY` 16 characters se chhoti
  ya placeholder ho toh bhi `connect()` `False` lautata hai
  ("Refusing to start: API_SERVER_KEY ... too short"). Yeh config wali
  rok hai, dependency wali nahi — par gateway na chalne ki **dusri**
  mumkin wajah hai.

### aiohttp phone wale install me kyun nahi aata

- `uv.lock` ke `[package.optional-dependencies]` me **`termux` extra =
  agent-client-protocol, httpx2, mcp, python-telegram-bot[webhooks],
  starlette** — aiohttp is list me **nahi hai**.
- aiohttp sirf in extras me aata hai: `messaging`, `sms`, `slack`,
  `teams`, `matrix`, `all`, `termux-all`. Install script Step 7
  chalata hai `uv sync --locked --extra termux` — toh aiohttp is
  install me **kabhi nahi aata**.
- Lock se gin kar dekha (poora dependency graph chalaya): **termux
  closure = 78 packages, aur unme aiohttp NAHI hai.** aiohttp ke
  lock-wale dependents (discord-py, edge-tts, firecrawl-py, modal,
  mautrix, dingtalk-stream, daytona-async, alibabacloud-tea) me se
  **koi bhi** termux closure me nahi hai.
- Aiohttp ka wheel khud phone ke liye maujood hai — lock me
  `aiohttp-3.14.3-cp314-cp314-android_24_arm64_v8a.whl` hai. Matlab
  **wheel ki kami nahi hai, extra ki chuk hai**: `[termux]` me aiohttp
  jodna bhool gaye, ya jaan-bujh kar chhoda gaya — **kaun si baat sahi
  hai, yeh file se pakka nahi hua**.

### Kotlin faisla

- aiohttp ka **role** (andar ka HTTP server, 8642, OpenAI-compatible
  routes) **ZAROORI** hai — par Python wala aiohttp nahi chalega.
  Kotlin me iski jagah **Ktor server** (ya Android-local HTTP server)
  lega; routes (`/v1/chat/completions`, `/v1/models`, `/health`) wahi
  rahenge. Yeh Phase 4 ka pehla kaam hai, kyunki yahi woh darwaza hai
  jisse Jenna chat karti hai.

---

## 3. Dard point 2 — uv lockfile wali gadbad

### Lock ka aakar

- `uv.lock`: **328 packages** (saare extras + dev + test mila kar).
- Termux install ka asal closure (core + `[termux]` extra, Android
  markers lagakar): **78 packages**.
- Lock ke header me `resolution-markers` do hain — android aur
  non-android dono ke liye resolve kiya gaya hai. Matlab lock
  **Android ko dhyaan me rakh kar bana hai**, phir bhi neeche wali
  gadbadein hain.

### (a) psutil git-pin — install script ki jaanch par fail

- Lock me psutil **do baar** hai (Phase 0 se pakka, ab line-star saboot):
  - `psutil==7.2.2` (PyPI), marker `sys_platform != 'android'`
    (`uv.lock` line 4965).
  - `psutil==8.0.0`, **source = git**
    `github.com/giampaolo/psutil.git@380bd2b...`, marker
    `sys_platform == 'android'` (`uv.lock` line 4996). **Iska koi wheel
    nahi hai** — phone par C compiler se source build chahiye.
- Install script Step 6 (`baked/jenna-hissa2-install.sh` line 497-506):
  lock me psutil ka koi bhi block git source se ho toh
  `fail "hermes-lock-psutil-git-pinned"`. **Is repo copy ka lock is
  jaanch par FAIL hoga.**
- ⚠️ Dhyaan: yeh repo copy ka lock hai. Baked zip ke andar ka lock
  alag ho sakta hai (Phase 0 me zip khola nahi gaya) — isliye yeh
  **repo copy ke baare me pakka hai, phone par gaye zip ke baare me
  pakka nahi**.

### (b) Script ke ummeed kiye version, lock se mel nahi khate

Install script Step 7 me Termux ke apne packages tabhi reuse karta hai
jab version lock se "HU-BAHU" mile — par uske likhe version is repo
copy ke lock se alag hain:

| Package | Script kya ummeed karta hai | Is lock me kya hai |
|---|---|---|
| pillow | 13.0.0 (line 554) | **12.3.0** |
| resvg-py | 0.5.0 (android wheel try, line 563) | **0.4.0** |
| markupsafe | 3.0.4 (android wheel try, line 563) | **3.0.3** |
| charset-normalizer | 3.5.2 (android wheel try, line 563) | **3.5.1** |

Nateeja: reuse check fail hoga, uv apna wala banayega — matlab aur
lamba build. (Phir wahi caveat: script shayad baked zip ke lock ke
hisaab se likha hai, jo is repo copy se alag ho sakta hai — pakka nahi.)

### (c) exclude-newer — 14 din wali khidki

- `pyproject.toml` `[tool.uv]`: `exclude-newer = "14 days"` — naye
  release ke 14 din tak resolver use nahi dekhta.
- Comments me khud likha hai: yeh khidki **release-day brick** banati
  hai — 2026-08-29 ko v0.20.0 → v0.20.6 update par teen installs
  (ek Termux, do Linux server) brick hue the, kyunki naye pin kiye hue
  version khidki ke andar the. Isiliye har exact pin ke liye alag
  `exclude-newer-package = false` exemption likhni padi (lock me lambi
  list hai).
- **Kotlin faisla:** yeh poora dard khatam. Gradle version catalog me
  aisi time-khidki nahi hoti; dependencies seedha version se bante hain.

### (d) Termux closure me compiled bojh

78 packages ke termux closure me **13 packages compiled (C/Rust) hain**
— inka koi pure-Python wheel nahi, aur inme se **sirf 2 ke Android
wheel** hain (charset-normalizer, resvg-py). Baaki 11 ko phone par
source se banana padta hai (clang/rust/maturin — script Step 3 me
yeh toolchain pehle install karta hai, aur Step 7 kehta hai 15-40 min).
Poori list §4 me hai.

---

## 4. Dard point 3 — Compiled (C/Rust) hisse

### Termux closure ke 13 compiled packages

| Package | Version | Bhasha | Android wheel? | Kaam | Kotlin me kya hoga |
|---|---|---|---|---|---|
| pydantic-core | 2.46.4 | Rust | ❌ nahi | pydantic ki jaan (validation, JSON) | kotlinx-serialization — **sabse bada badlav**, kyunki pydantic har jagah hai |
| cryptography | 50.0.1 | Rust | ❌ nahi | TLS/JWT/crypto | Android Keystore + java.security |
| jiter | 0.16.0 | Rust | ❌ nahi | OpenAI/Anthropic SDK ka fast JSON parser | kotlinx-serialization (agent `jiter_preload.py` isko import-time load karta hai, par fail ho toh chupchaap `False` lautata hai — crash nahi karta) |
| httptools | 0.8.0 | C | ❌ nahi | uvicorn ka fast HTTP parser | Drop — uvicorn/dashboard ke saath jayega |
| watchfiles | 1.2.0 | Rust | ❌ nahi | uvicorn auto-reload | Drop — dev/dashboard ka hissa |
| pillow | 12.3.0 | C | ❌ nahi | Vision tools: image resize | Android BitmapFactory / Coil |
| pillow-heif | 1.6.0 | C | ❌ nahi | HEIF/HEIC decode (iPhone photos) | Android ImageDecoder (HEIF native support) |
| firecrawl-anydoc | 0.2.4 | Rust (abi3) | ❌ nahi | PDF/Office → Markdown (`read_file`) | BAAD ME — PDFBox/Apache POI ya server-side |
| cffi | 2.1.1 | C | ❌ nahi | cryptography/brotlicffi ki neev | Drop — cryptography ke saath jayega |
| markupsafe | 3.0.3 | C (+pure fallback) | ❌ nahi | Jinja2 templates | Drop/fallback — templates Kotlin me |
| rpds-py | 2026.6.3 | Rust | ❌ nahi | jsonschema (MCP extra) ki neev | Drop/BAAD ME — MCP ke saath |
| resvg-py | 0.4.0 | Rust (abi3) | ✅ **hai** (android_24) | SVG → icon render (dev tool) | Drop — sirf icon banane ka kaam |
| psutil | 8.0.0 | C | ❌ **wheel hi nahi (git source)** | Process/PID jaankari | Android APIs (ActivityManager, /proc) |

### Jo compiled hai par termux closure me NAHI hai (extras me)

- **uvloop 0.22.1** (C/libuv) — `[termux]` se bahar; pyproject kehta
  hai libuv Android/Termux par build nahi hota. Kotlin me iski jagah
  **coroutines** (koi event-loop library nahi chahiye).
- **nemo-relay 0.9.3** (Rust native runtime) — marker Android ko saaf
  mana karta hai; wheels sirf macOS/manylinux/musl/Windows ke hain.
  Code me lazy import hai (`agent/relay_runtime.py` line 1333-1335:
  `_load_nemo_relay()` tabhi bulata hai jab Relay chahiye). Iska role
  (managed calls, shared metrics, plugin lifecycle) Kotlin me
  **Android-native** banega.
- **torch 2.14.0, transformers, onnxruntime, ctranslate2, sherpa-onnx,
  tokenizers** — sirf voice/local-ML extras me; phone par itna bhari
  ML nahi chalega. Sherpa-onnx ke Android wheels lock me hain
  (cp314 android_24), par yeh `[wake]` extra me hai, termux closure
  me nahi. **Kotlin faisla: DROP** — voice ke liye Android ke apne
  SpeechRecognizer/TextToSpeech.
- **greenlet, asyncpg, python-olm, grpcio** — sirf Matrix/cloud extras
  me; phone ke core se bahar. **DROP.**
- **websockets 15.0.1** (C, par pure-Python wheel bhi hai) — browser
  control/CDP ke liye core me hai; Kotlin me **BAAD ME** (OkHttp
  WebSocket).
- **brotlicffi 1.2.0.2** (C) — sirf `[messaging]` extra me; termux
  closure me nahi. **DROP.**

### Ek saaf baat

Lock me **kul sirf 5 packages ke Android wheels** hain — aiohttp,
charset-normalizer, resvg-py, sherpa-onnx, sherpa-onnx-core. Baaki har
compiled package ke liye phone par **source build** hi ek rasta hai.
Yahi wajah hai ki phone install 15-40 minute ka kaam hai, aur yahi
wajah hai ki Kotlin rebuild is dard ko jad se khatam karta hai (koi
Python package hi nahi hoga).

---

## 5. Core dependencies — ek-ek karke, Kotlin faisla

`pyproject.toml` ke `[project] dependencies` (core, Python ≥ 3.14) ki
list. "Wheel" column lock se hai (pure = py3-none-any wheel maujood).

| Dependency | Version | Wheel | Kis kaam aati hai | Kotlin rebuild me |
|---|---|---|---|---|
| openai | 2.24.0 | pure | Model ko bulana (FreeLLMAPI/custom) | **Role rakhna** — OkHttp + kotlinx-serialization se OpenAI-compatible client dobara |
| httpx[socks] | 0.28.1 | pure | HTTP client (agent + providers) | **Role rakhna** — OkHttp |
| requests | 2.33.0 | pure | HTTP (tools, kai jagah) | **Role rakhna** — OkHttp (ek hi client) |
| urllib3 | 2.7.0 | pure | requests ke peeche | Drop — OkHttp ke andar |
| certifi | 2026.5.20 | pure | CA bundle | Drop — Android system trust store |
| truststore | 0.10.4 | pure | OS certificate store se TLS | Drop — Android system trust store |
| pydantic | 2.13.4 | pure (+Rust core §4) | Data validation, har jagah | **Role rakhna** — kotlinx-serialization |
| jinja2 | 3.1.6 | pure | Prompt/message templates | **Role rakhna** — Kotlin templates / simple string builder |
| Markdown | 3.10.2 | pure | Markdown → HTML (delivery) | **Role rakhna** — Markwon (Android) |
| ruamel.yaml | 0.18.16 | pure | YAML config/plugin manifests | **Role rakhna** — SnakeYAML / kotlinx |
| tomli-w | 1.2.0 | pure | TOML likhna (plugin metadata) | **Role rakhna** — kotlinx / chhota TOML |
| packaging | 26.0 | pure | Version checks | **Role rakhna** — chhota version compare |
| tenacity | 9.1.4 | pure | Retry (model calls) | **Role rakhna** — coroutines retry |
| python-dotenv | 1.2.2 | pure | `.env` secrets | **Role rakhna** — EncryptedSharedPreferences / Keystore |
| PyJWT[crypto] | 2.13.0 | pure | JWT (Skills Hub auth) | **Role rakhna** — JWT lib (java-jwt) / BAAD ME |
| cryptography | 50.0.1 | Rust §4 | Crypto, TLS | **Role rakhna** — Android Keystore + java.security |
| fire | 0.7.1 | pure | CLI commands | Drop — Android UI, CLI nahi |
| rich | 14.3.3 | pure | Terminal rang/sajavat | Drop — terminal nahi |
| prompt_toolkit | 3.0.52 | pure | Interactive CLI (cli.py) | Drop — terminal chat nahi |
| ptyprocess | 0.7.0 | pure | PTY (terminal tools) | Drop — terminal backend Kotlin me dobara |
| croniter | 6.0.0 | pure | Cron expression parse | **Role rakhna** — cron parser + WorkManager/AlarmManager |
| snowballstemmer | 3.1.1 | pure | Tool search BM25 stemming | **Role rakhna** — chhota pure-Kotlin stemming |
| pathspec | 1.1.1 | pure | .gitignore matching | **Role rakhna** — chhota matcher |
| python-multipart | 0.0.32 | pure | Dashboard file upload | Drop — dashboard nahi |
| fastapi | 0.133.1 | pure | Dashboard API server | Drop — dashboard nahi |
| uvicorn | 0.41.0 | pure | Dashboard server runner | Drop — dashboard nahi |
| starlette | 1.3.1 | pure (mcp extra) | FastAPI/MCP ke peeche | Drop — dashboard/MCP ke saath |
| httptools | 0.8.0 | C §4 | uvicorn fast parser | Drop |
| watchfiles | 1.2.0 | Rust §4 | uvicorn reload | Drop |
| websockets | 15.0.1 | pure+C | Browser control, CDP | BAAD ME — OkHttp WebSocket |
| browser-harness | 0.1.13 | pure | Browser tool engine | BAAD ME — Android WebView / CDP |
| Pillow | 12.3.0 | C §4 | Vision: image resize | **Role rakhna** — BitmapFactory / Coil |
| pillow-heif | 1.6.0 | C §4 | HEIF decode | **Role rakhna** — Android ImageDecoder |
| resvg-py | 0.4.0 | Rust §4 | SVG icon render (dev) | Drop |
| firecrawl-anydoc | 0.2.4 | Rust §4 | PDF/Office → Markdown | BAAD ME — PDFBox/POI ya server-side |
| psutil | 7.2.2 / 8.0.0-git | C §4 | Process/PID jaankari | **Role rakhna** — Android APIs |
| nemo-relay | 0.9.3 | Rust §4 | Native runtime, metrics | Drop — Android-native lifecycle |
| tzdata | 2025.3 | — | Windows-only timezone data | Drop — Windows-only |
| pywin32 / pywinpty / winrt-* / concurrent-log-handler | — | — | Windows-only | Drop — Windows-only |
| mcp / httpx2 | 2.0.0 / 2.7.0 | pure | MCP client ([termux] me hai) | BAAD ME — MCP client Kotlin me |
| agent-client-protocol | 0.9.0 | pure | ACP editor bridge ([termux] me hai) | Drop — editor bridge nahi chahiye (Phase 1 faisla) |
| python-telegram-bot | 22.8 | pure | Telegram adapter ([termux] me hai) | BAAD ME — Telegram remote plan ke liye |

---

## 6. Zaroori vs PC-only — alag-alag

### Asal me zaroori (Kotlin core me aayega)

HTTP client (OkHttp), OpenAI-compatible model layer, JSON/validation
(kotlinx), SQLite session/memory (Room), cron parse + Android alarms,
skills format (Markdown padhna), tools ke chuninda hisse (file, local
terminal, memory, android 6 tools — Android APIs se), persona/config,
api_server ka Kotlin roop (Ktor), image resize/HEIF (Android APIs).

### PC-only — Kotlin rebuild me DROP

- **Desktop/web/TUI:** FastAPI, uvicorn, starlette, httptools,
  watchfiles, python-multipart, rich, prompt_toolkit, fire, ptyprocess,
  `web/`, `ui-tui/`, `tui_gateway/`, `apps/desktop` (Electron).
- **Windows-only:** pywin32, pywinpty, winrt-*, tzdata,
  concurrent-log-handler.
- **Cloud sandboxes:** modal, daytona, vercel (terminal backends).
- **Editor bridge:** acp_adapter / agent-client-protocol.
- **Package manager khud:** `pm/` (uv/python sambhalna) — Android app
  apna install/update khud sambhalegi; uv/lockfile ka sawal hi khatam.
- **Dev/test:** pytest, pytest-asyncio, ruff, ty, debugpy, setuptools,
  wheel, distlib — runtime me nahi aate.

### BAAD ME (pehle core, phir yeh)

Telegram/Discord/Slack/Matrix adapters, MCP client, voice stack
(edge-tts, faster-whisper, sherpa-onnx, wake engines), Google Workspace
skill (google-api-python-client), browser automation (playwright,
browser-harness), doc extraction (firecrawl-anydoc), image/video-gen
plugins, observability (opentelemetry, langfuse).

---

## 7. Kotlin rebuild ko kya badalna hai — chhoti list

| Python cheez | Kotlin/Android badli |
|---|---|
| Python 3.14 runtime + uv + lockfile | Kuch nahi — Gradle + version catalog |
| aiohttp (api_server, 8642) | Ktor server, wahi routes |
| openai SDK + httpx + requests | OkHttp + kotlinx-serialization |
| pydantic + pydantic-core (Rust) | kotlinx-serialization data classes |
| jiter (Rust JSON) | kotlinx-serialization |
| cryptography + PyJWT | Android Keystore + java.security + JWT lib |
| SQLite via stdlib + aiosqlite | Room (SQLite, WAL + FTS5 built-in) |
| psutil (git-pin, C build) | ActivityManager + /proc |
| nemo-relay (Rust, Android par band) | Android lifecycle + WorkManager |
| uvloop (Android par band) | Kotlin coroutines |
| Pillow + pillow-heif (C build) | BitmapFactory + ImageDecoder + Coil |
| croniter | Cron parser + WorkManager/AlarmManager |
| python-dotenv + truststore + certifi | EncryptedSharedPreferences + system trust store |
| Termux-API wale android tools (torch, battery, clipboard, vibrate, camera) | Android ke seedhe APIs — aur behtar |
| 13 compiled packages ke 15-40 min ke source builds | Kuch nahi — Gradle se seedha APK |

---

## 8. Kya pakka NAHI ho paya (saaf list)

1. **Baked zip ke andar ka lock** — zip khola nahi gaya (safety niyam).
   Isliye §2-§3 ke nateeje **is repo copy ke lock** ke baare me pakke
   hain; phone par gaye zip ka lock alag ho sakta hai, aur ho sakta hai
   usme aiohttp kisi tarah aa gaya ho (jaise `[termux-all]` ya PM lazy
   install se). Phone par aiohttp asal me laga hai ya nahi — **jaanch
   nahi hui** (bridge wali jaanch Phase 5 ka kaam hai).
2. **Aiohttp `[termux]` se jaan-bujh kar chhoda gaya ya bhool hai** —
   file se wajah nahi mili, sirf natija mila.
3. **jiter na ban paye toh OpenAI SDK phone par chalega ya nahi** —
   `agent/jiter_preload.py` fail hone par chupchaap `False` lautata hai,
   par uske baad SDK ka streaming path kya karta hai, yeh repo files
   se pakka nahi hua.
4. **Zero-daemon guard vs chalta api_server** (Phase 0 ka tanav) —
   is phase me `gateway/run.py` ka guard khol kar nahi dekha; Phase 3
   ka sawal hai.
5. **Compiled packages ka phone par asal build natija** — maine kuch
   build nahi kiya; "15-40 minute" install script ka apna andaza hai,
   mera test nahi.
6. **Script vs lock version farak** (§3b) — script shayad baked zip ke
   lock ke hisaab se likha hai; repo copy se mel na khana usi ka
   nateeja ho sakta hai. Pakka karne ke liye zip ka lock dekhna padega
   (jo is phase me mana hai).

---

## Saboot — kholi gayi files

- `hermes-agent-repo/pyproject.toml` (poora, 932 lines) — dependencies,
  extras, markers, uv settings, exclude-newer comments.
- `hermes-agent-repo/uv.lock` (poora, 7,387 lines; script se gin kar:
  328 packages; termux closure 78; compiled 13; Android wheels 5).
- `hermes-agent-repo/gateway/platforms/api_server.py` — docstring,
  lines 130-135 (lazy aiohttp import), lines 4454-4457 (connect() me
  "aiohttp not installed" → False), API_SERVER_KEY guard.
- `hermes-agent-repo/agent/jiter_preload.py` (poora) — jiter fail par
  graceful False.
- `hermes-agent-repo/agent/relay_runtime.py` lines 1333-1335 — nemo-relay
  lazy import.
- `own-app-lab/sources/hermes/baked/jenna-hissa2-install.sh` — Step 6
  (psutil git-pin jaanch, lines 497-506), Step 7 (uv sync --locked
  --extra termux, 15-40 min, lines 511-575), Step 8 config.
- `hermes-agent-repo/AGENTS.md` — repo ke niyam (padha, kaam usi ke
  andar).
