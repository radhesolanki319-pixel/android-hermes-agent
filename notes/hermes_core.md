# Note: hermes_core/ — Chhota sajha khazana (turn, persistence, compressor, interrupt)

*Phase 3 gehri padhai. Yeh module poora padha gaya hai — kul 12 files,
~1,111 lines (wc saboot). Isi liye is note ke daave sabse pakke hain.*

## 1. Kaam (aasan shabdon me)

Yeh Hermes ka sabse chhota aur sabse saaf hissa hai: woh buniyaadi
saudae (contracts) jinpar baaki sab khada hai. Chaar tukde — ek turn
chalane wala chhota engine, session/messages bachane wala SQLite
store, baat ko chhota karne wala compactor, aur beech me rokne/
anumati wala interrupt system. Asal production me inhi kaamon ke
bade aur uljhe hue roop dusri jagah hain (neeche §2 ki ⭐ baat);
yeh khazana unka **saaf naksha** hai.

## 2. Bade files aur unka role

| File | Role |
|---|---|
| `hermes_core/turn/context.py` (74 lines) | `TurnContext` + `TurnBudget` — ek turn ki haalat: session_id, messages, aur iteration ka budget (kitni baar model ko bula sakte hain). |
| `hermes_core/turn/engine.py` (191 lines) | `TurnEngine` — chhota poora loop: session se purane messages lo → role alternation saaf karo (lagatar do user message jod do) → model ko bulao → tool calls hain toh `tool_executor` se chalao → jawab DB me bachao. Constructor me teen cheezein leta hai: `session_db`, `model_client`, `tool_executor` (callable). |
| `hermes_core/persistence/schema.py` (130 lines) | SQLite ki banawat: `schema_version`, `system_prompts` (hash se dedupe), `sessions` (id, source, parent_session_id, title, model...), `messages` (session_id, role, content, tool_call_id...), aur FTS5 search ke liye `fts_messages` virtual table. |
| `hermes_core/persistence/session_db.py` (348 lines) | `SessionDB` — upar wale schema par saaf API: `create_session`, `get_session`, `list_sessions`, `branch_session` (fork), `add_message`, `get_messages`, `search_messages` (FTS5), `record_usage` (tokens ka hisaab), `end_session`, `checkpoint` (WAL). Default `:memory:` — file ka path dena padta hai. |
| `hermes_core/persistence/wal.py` (58 lines) | WAL mode ki chhoti sahayata (ek saath padhne-likhne ki suvidha). |
| `hermes_core/compressor/compactor.py` (99 lines) | `ContextCompressor` — do-manzila ilaaj: **Tier 1** purane tool results ko bina kharche kaatna (head+tail rakho, beech me "truncated" nishan; default 2,000 chars ki seema); **Tier 2** milestone par model se saar banwana (`summary_model_client` chaaho toh). Threshold: context ka 50% (default). |
| `hermes_core/interrupt/control.py` (188 lines) | `ApprovalGate` (ek kaam ki anumati: token, varnan, 60s timeout, wait/resolve) + `InterruptBus` (chal rahe turn ko session ke naam se darj karna aur rokna). |

⭐ **Do SessionDB wali sachai (Phase 1 ka khula sawal — ab pakka):**
Is khazane wala `SessionDB` asal production wala **nahi** hai. Asal
wala root me hai: `hermes_state.py` (1,720 lines, facade) + uske 30+
`hermes_state_*.py` bhai (sessions, fts, schema, telegram, portability,
guard, lockguard, readpool...). Uske schema me is chhote wale se
**zyada tables** hain (`hermes_state_common.py` me dekha): in chaar ke
alaava `session_model_usage`, `state_meta`, `gateway_routing`,
`gateway_heartbeats`, `compression_locks`, `session_turn_leases`,
`async_delegations` aadi. Matlab: `hermes_core/persistence` = saaf
aadhar; `hermes_state_*` = usi par saalo ki parat. Dono ka rishta
"naksha aur asal imarat" wala hai — code ka seedha istemal
(grep se TurnEngine/SessionDB ke asal bulawwe) is padhai me pakka
nahi kiya, §6 me rakha hai.

## 3. Input / Output / Side-effects

**TurnEngine.execute_turn(session_id, user_message,
stream_callback=None, max_iterations=15)** → result dict.
Input me model_client koi bhi callable-andaaz client hai; tool
executor ek saada function `(name, args) -> str`.
**SessionDB** ka input/output saada hai: dicts aate-jate hain,
side-effect sirf SQLite file (messages, usage, session ki haalat).
**Compressor** messages ki list leta hai, nayi (chhoti) list deta
hai; Tier 2 ho toh ek extra model call ka kharcha.
**Interrupt** ka side-effect sirf haalat (event/token) hai — koi
file/network nahi.

## 4. Dusre modules se rishta

- **agent/** ka asal loop (conversation_loop) inhi socho ka bada
  roop hai: budget, alternation, compression, interrupt — chaaro
  yaha chhote me maujood hain.
- **gateway/** sessions ke liye asal `hermes_state` wala DB istemal
  karta hai (api_server `_ensure_session_db()`); is khazane wala
  DB waha nahi dikha.
- **skills/memory**: `system_prompts` table ka hash-dedupe wala
  tareeka prompt bachane se judta hai (agent ke prompt-caching
  wale hisse ki neev soch).

## 5. Android/Kotlin me dobara banane ki khaas baatein

- **Yahi module Kotlin rebuild ka pehla kaam hona chahiye** — chhota
  hai, saaf hai, aur baaki sab ispar tikega. Schema hu-ba-hu Room
  (SQLite) me utrega: `sessions`, `messages`, `system_prompts`,
  FTS5 — Android ka SQLite FTS5 pehle se jaanta hai (Phase 2).
- **Kaun sa schema utaarna hai, iska faisla pakka:** chhote wale
  (hermes_core) schema se shuru karo; asal wale ki extra tables
  (gateway_routing, heartbeats, leases) **phone app ko nahi
  chahiye** — woh multi-process gateway ki pareshaaniyan hain, app
  me ek hi process hoga. Turn lease wala khayal sirf itna rakhna
  hai ki ek session par ek samay ek hi turn chale — woh app ke
  andar ek lock se ho jayega.
- **Compressor** ka Tier 1 (bina kharche tool-output kaatna)
  Kotlin me seedha utrega aur pehle din se chahiye; Tier 2 (model
  se saar) BAAD ME — uska kharcha aur vyavhaar asal agent wale
  compression se milana padega.
- **Interrupt/ApprovalGate** ka khayal Android me aur behtar hoga:
  anumati ka asal UI (dialog/notification) app dikhayegi; gate ka
  token/timeout wala dhancha waisa ka waisa kaam aayega.

## 6. Khule sawal / jo saaf nahi hua

1. `TurnEngine` aur chhota `SessionDB` asal me **kahi istemal hote
   bhi hain ya sirf sandarbh (reference) hain** — repo-bhar grep se
   pakka nahi kiya (tests me istemal mumkin hai). Kotlin ke liye
   farak nahi padta (hum naksha le rahe hain), par "yeh chalta hai"
   ka dawa is note me nahi hai.
2. Asal `hermes_state_*` ki 30+ files ki gehri padhai nahi hui —
   sirf facade ka docstring aur schema ki table-list dekhi. Agar
   phone ke purane sessions naye app me **lene** honge (migration),
   toh woh padhai Phase 4 se pehle zaroori hogi.
3. FTS5 ke CJK extension (`native/fts5_cjk`) ka is DB se rishta —
   Phase 1 me NAHI CHAHIYE faisla hai (Hinglish/English ke liye
   built-in FTS5 kaafi); search ki quality asal me kaisi rahegi,
   yeh test Phase 5 ka hai.
