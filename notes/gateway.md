# Note: gateway/ — Sandesh wala darwaza (khaas: 8642 api_server)

*Phase 3 gehri padhai. Har daava usi file se hai jo asal me padhi/grep ki
gayi — path har jagah diya hai. Jo saaf nahi hua, woh §6 me saaf likha hai.*

## 1. Kaam (aasan shabdon me)

Gateway ek hi process hai jo kai darwazon se message leta hai — Telegram,
WhatsApp, aur phone ke liye sabse khaas: andar ka HTTP server (api_server)
jo OpenAI wale andaaz me baat karta hai. Aane wale message ki pehchan,
session sambhalna, agent ko bulana, jawab wapas sahi jagah bhejna —
yeh sab yahi hota hai. Hamare kaam ka hissa isme sirf api_server wala
rasta hai; baaki darwaze (Telegram aadi) BAAD ME wale hain (HERMES_MAP §2).

## 2. Bade files aur unka role

| File | Role |
|---|---|
| `gateway/platforms/api_server.py` (4,620 lines) | **Phone ke liye sabse khaas file.** `APIServerAdapter` class — aiohttp par bana OpenAI-compatible server, default port **8642** (`DEFAULT_PORT = 8642`, line 218). Routes ki poori list file ke upar `_CAPABILITY_ENDPOINTS` me hai: `/v1/chat/completions`, `/v1/responses`, `/v1/models`, `/api/sessions`, `/v1/runs`, `/v1/skills`, `/health` aadi. |
| `gateway/platforms/api_server_openai_routes.py` (1,337 lines) | `OpenAICompatRoutesMixin` (line 552) — asal chat wale handlers: `_handle_chat_completions` (line 637), `_handle_responses` (line 1035). `APIServerAdapter` isi mixin ko inherit karta hai. |
| `gateway/platforms/api_server_runs.py` (1,303 lines) | `/v1/runs` wala lamba-kaam wala rasta: run banana, events (SSE), approval, steer, stop. `_run_event` envelope yahi se aata hai (api_server.py use import karta hai). |
| `gateway/platforms/base.py` (4,934 lines) | `BasePlatformAdapter` (line 1918) — har adapter ka sajha dada: `connect()`, `disconnect()`, `send()`, typing, media bhejna, pending-message queue. Bohot bada hai; iska zyada tar hissa messaging ke liye hai, api_server ke liye nahi. |
| `gateway/run.py` (6,089 lines) + `gateway/run_*.py` (28 files) | `GatewayRunner` aur `start_gateway()` — persistent gateway process ka jeevan-chakra: startup (`run_startup.py`), inbound (`run_inbound.py`), turn chalana (`run_turn.py`, `run_turn_runner.py`), delivery, shutdown (`run_shutdown.py`). Adapters registry se bante hain (`run_adapters.py`) — repo-bhar grep se pakka: `APIServerAdapter(` ka seedha istemal sirf ek evals probe me hai, production me adapter registry ke raaste hi banta hai. |
| `gateway/config.py`, `gateway/config_loader.py`, `gateway/config_env.py` | Platform ki settings (kaun sa darwaza chalu hai, uski key/port) — gateway user YAML ko **raw** padhta hai, CLI wale DEFAULT_CONFIG se nahi (`gateway/AGENTS.md`). |
| `gateway/authz_mixin.py` | Kaun jawab paane ka haqdaar hai (authorization) — messaging darwazon ke liye. |
| `gateway/session_context.py`, `gateway/session*.py` | Session ki pehchan aur context variables (api_server ka `_bind_api_server_session` yahi bulata hai). |
| `gateway/platforms/api_server_memory_sessions.py` | Memory-session ka checkout/checkin — api_server `_create_agent` me `self._memory_sessions.checkout(session_id)` isi se aata hai (api_server.py line ~2413 ke aas-paas agent_kwargs me dekha). |

## 3. Input / Output / Side-effects

**Input:**
- HTTP request (api_server): OpenAI-andaaz JSON — `model`, `messages`,
  `stream`; header me `API_SERVER_KEY` (Bearer) aur chaaho toh
  `X-Hermes-Session-Id` / `X-Hermes-Session-Key` (file ke
  `_STATIC_FEATURE_FLAGS` me likha hai).
- Config: `gateway.multiplex_profiles` on ho toh `/p/<profile>/...`
  prefix se dusri profile ka rasta (api_server.py docstring).
- Env: `API_SERVER_PORT` (default 8642), `API_SERVER_KEY`,
  `ZERO_DAEMON_MODE`.

**Output:**
- HTTP JSON jawab ya SSE streaming (`_sse_frame`, `ThreadSafeAsyncQueue`
  — executor thread se loop me jawab dhakelne ke liye, api_server.py
  line 245).
- `/v1/capabilities` par feature flags ki list — client ko pata chalta
  hai server kya-kya kar sakta hai.

**Side-effects (bade):**
- **Har chat request par ek naya `AIAgent` banta hai**
  (`_create_agent()`, api_server.py line 2338) — gateway config se
  provider/model/toolsets lekar. Turn thread executor me chalta hai
  (`_run_agent()`, line 4187: `agent.run_conversation(...)` line 4291).
- Session DB khulta hai (`_ensure_session_db()`) — sessions/messages
  SQLite me likhe jate hain (dekho hermes_core note).
- `ResponseStore` (api_server.py line 696) — `/v1/responses` ke jawab
  apni alag SQLite file me rakhta hai, file permissions tight karta hai.
- **Do darwaze band rehne ki shartein** (Phase 2 se aage ki pakki baat):
  1. aiohttp na ho toh `connect()` chupchaap `False` (line 4453-4457) —
     phone par yahi asal wajah nikli thi (HERMES_PHONE_FIT §2).
  2. `API_SERVER_KEY` missing/chhoti/placeholder ho toh ab bare
     `False` nahi — `_set_fatal_error("api_server_key_invalid", ...,
     retryable=False)` lagta hai (line ~4458 ke baad), taaki reconnect
     watcher hamesha ke liye loop na kare (code comment me purana
     EMFILE wala haadsa likha hai).

**⭐ Zero-daemon wali gutthi (Phase 2 ka khula sawal #4 — ab aadha suljha):**
- `gateway/run.py` line 5755-5760: `start_gateway()` ke bilkul shuru me —
  `if is_android() or os.environ.get("ZERO_DAEMON_MODE") == "1":`
  toh warning chhap kar **turant `False`** laut jata hai. Matlab
  `hermes gateway run` wala persistent server **Android par design se
  hi band hai** (battery/garmi ki wajah, print line me likha hai).
- `hermes_platform/termux_adapter.py` line 102: `is_zero_daemon_required()`
  bhi yahi kehta hai — Android par hamesha True.
- **Toh phone par 8642 wala server chalta kaise hai?** Is repo ke code me
  `start_gateway()` ke alawa APIServerAdapter ko chalu karne ka **koi
  dusra production rasta nahi mila** (grep saboot upar). Matlab Jenna ke
  andar ya toh (a) Android pehchan (`is_android()`) waha galat/na-maujud
  rehti hogi taaki guard lage hi na, ya (b) phone par gaya snapshot is
  repo copy se alag hai (Phase 0 me lock-star par yahi farak pehle bhi
  mila tha), ya (c) koi aur chaal hai jo is copy me nahi dikhi.
  **Yeh abhi bhi pakka nahi hai** — §6 me sawal rakha hai.

## 4. Dusre modules se rishta

- **agent/**: `_create_agent()` root ki `run_agent.py` se `AIAgent`
  banata hai; har turn `run_conversation()` se chalta hai. Gateway
  agent ko cache bhi karta hai (`gateway/run_agent_cache.py`).
- **hermes_cli/**: gateway ki settings asal me CLI ke hisso se aati
  hain — `_resolve_runtime_agent_kwargs`, `_load_gateway_config`,
  `_get_platform_tools` sab `gateway/run.py` / `hermes_cli/` se import
  hote hain (api_server.py `_create_agent` me dekha). Gateway akela
  khada nahi hota; CLI uski neev hai.
- **providers/**: `_resolve_runtime_agent_kwargs()` provider/model
  ka faisla karta hai; galat ho toh typed
  `_ProviderAuthResolutionError` (api_server.py line 1102) — taaki
  jawab me saaf "provider ki galti" dikhe, aam crash na bane.
- **hermes_state (root)**: sessions yahi ke SessionDB me jate hain
  (`session_db` agent_kwargs me jata hai).
- **cron/**: api_server par `/api/jobs` wale handlers bhi hain
  (`_handle_create_job` aadi) aur `_notify_cron_provider_jobs_changed()`
  — cron gateway ke saath ghula-mila hai.
- **tools/**: khatarnak command par approval ka rasta
  (`tools.approval.register_gateway_notify`) SSE stream tak jata hai.

## 5. Android/Kotlin me dobara banane ki khaas baatein

- **Seedha ban jayega:** Route table bilkul saaf hai
  (`_CAPABILITY_ENDPOINTS`) — Ktor server me wahi routes, wahi JSON
  andaaz. Jenna jaisa koi bhi OpenAI-compatible client bina badle
  jud jayega. Session header wala tareeka (`X-Hermes-Session-Id`)
  bhi waisa ka waisa rakha ja sakta hai.
- **Jo Kotlin me gayab ho jayega (raahat):** aiohttp ki dependency,
  lazy-import wali chupchaap bandi, thread-executor + ContextVar ki
  saari chaalbaazi (Kotlin me coroutines + Flow se streaming seedha
  hoga), aur **zero-daemon wali gutthi hi khatam** — Android app me
  server app ka apna hissa hoga, koi "daemon mana hai" wala guard
  chahiye hi nahi; background policy Android ke apne niyamo
  (foreground service / WorkManager) se banegi.
- **Mushkil hai:** (1) `_create_agent` ki precedence ki lambi jaali —
  request model > session override > route lock > global config,
  fallback chain, reasoning config; yeh vyavhaar Kotlin me hu-ba-hu
  utaarna hoga warna "model apne aap badal gaya" wali purani shikayat
  phir aayegi. **User ka pakka niyam (provider/model/key reset nahi)
  isi jaali ko sahi utaarne se bachega.** (2) Runs/SSE/approval wala
  hissa (api_server_runs.py) — lambi chalti baat ko beech me rokna,
  approval maangna; yeh Phase 4 me BAAD ME rakha ja sakta hai, pehle
  sirf chat completions + sessions.
- **Badalna padega:** API_SERVER_KEY ki jaanch — Kotlin me key
  Android Keystore se aayegi, config file se nahi. `BasePlatformAdapter`
  ka 4,934-line wala bojh **bilkul nahi uthega** — sirf api_server ke
  kaam ke hisse (session bind, turn chalana, jawab bhejna) naye sire
  se chhote roop me banenge.

## 6. Khule sawal / jo saaf nahi hua

1. **Phone par api_server asal me chalu kaise hota hai**, jab
   `start_gateway()` Android par False lautata hai? (Upar §3 ⭐ dekho.)
   Pakka karne ke liye Jenna ke andar ke startup script ko is copy ke
   code se milana padega — woh is note ke scope se bahar tha.
2. `_handle_chat_completions` ka andar ka poora flow (streaming ke
   beech approval/interrupt ka mel) sirf outline-star par padha —
   line-star padhai baaki hai (api_server_openai_routes.py 1,337 lines).
3. `gateway/run_turn.py` aur api_server ke `_run_agent` — do raaste
   ek hi AIAgent ko chalate hain; inke vyavhaar me farak (cache wala
   agent vs har-request naya agent) gehrai se nahi milaya.
4. Hosted-rooms wala poora hissa (`hosted_room_*.py`,
   `api_server_room_*.py`) jaan-bujh kar nahi padha — phone ke liye
   NAHI CHAHIYE faisla (HERMES_MAP) par hi chhoda hai; agar galat
   nikla toh Phase 4 me phir khul sakta hai.
