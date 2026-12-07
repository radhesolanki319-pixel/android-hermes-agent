# Note: agent/ — Dimag (conversation loop)

*Phase 3 gehri padhai. Daave unhi files se hain jo padhi/grep ki gayin —
path saath me. Jo saaf nahi hua woh §6 me hai.*

## 1. Kaam (aasan shabdon me)

Yahi Hermes ki jaan hai. Ek user message aata hai, aur yeh hissa usey
jawab me badalta hai: pehle poora mahaul taiyaar karta hai (system
prompt, persona, memory, purani baat), phir model ko bulata hai, model
auzaar mange toh auzaar chalata hai, nateeja wapas model ko deta hai —
yeh gol chakkar tab tak chalta hai jab tak model aakhri jawab na de.
Beech me galti ho toh dobara koshish (retry), jawab bohot lamba ho toh
baat ko chhota karna (compression), aur beech me rokne ki baat bhi yahi
sambhalta hai.

## 2. Bade files aur unka role

| File | Role |
|---|---|
| `run_agent.py` (root, 1,551 lines) | **`AIAgent` class ka ghar** — facade. Upar wala darwaza: constructor me model/provider/session/tools sab jama hota hai. Asal kaam neeche wale mixins/files me hai (class kai mixins se bani hai — `TurnFacadeMixin` jaise). |
| `agent/turn_facade.py` (225 lines) | `run_conversation()` ka bahari aangan: turn ki admission — cross-process session lease (`agent/turn_facade_lease.py`), liveness watchdog, background review ko rokna, accounting/relay scope. Phir asal kaam `agent/conversation_loop.run_conversation` ko deta hai. |
| `agent/conversation_loop.py` (1,859 lines) | **Asal loop.** `_run_conversation_turn()` (line 1547) aur `run_conversation()` (line 1709). Loop ka dhancha phase-dar-phase hai — har kadam ek chhoti file ka function hai (`_run_phase(...)` se bulaaya jata hai). |
| `agent/turn_context.py` | `build_turn_context()` — har turn se pehle mahaul taiyaar: system prompt banana/bachana, messages jodna, compaction ki pehli jaanch. |
| `agent/turn_api_call.py` (288 lines) | `perform_api_call()` — model ko asal bulawa: streaming ho toh `_interruptible_streaming_api_call`, warna `agent/relay_llm.py` ke through `_interruptible_api_call`; upar se `hermes_cli.middleware.run_llm_execution_middleware` ki parat. `api_mode` ke hisaab se raaste: `chat_completions` / `codex_responses` / `codex_app_server` (alag subprocess) / Anthropic native. |
| `agent/turn_tool_round.py` | Model auzaar mange toh woh gol: `run_tool_round()` → `model_tools.handle_function_call()` → nateeja messages me jod kar wapas loop ko. |
| `agent/turn_retry_state.py`, `agent/turn_api_error.py`, `agent/turn_recovery*.py` | Galti par rukna/dobara: rate-limit, auth fail, khali jawab, kata hua jawab (truncation) — har haalat ka alag ilaaj. |
| `agent/turn_finalizer.py`, `agent/turn_final_response.py` | Turn ka aakhri bandobast: final jawab, usage hisaab, memory sync, session bachana. |
| `agent/context_compressor*.py`, `agent/conversation_compression*.py` (kai files) | Lambi baat ko chhota karna — purani baat ka saar bana kar context halka karna. (hermes_core ke chhote compactor se alag, yeh asal production wala hai.) |
| `agent/prompt_builder.py`, `agent/system_prompt.py` | System prompt ki jod-ghata: pehchan, platform hint, **skills index**, context files, memory block, USER profile — "stable / volatile" do hisson me (prompt caching ke liye). |
| `agent/agent_init.py` | AIAgent banne ke samay ki settings. ⭐ Isi me user ki customization: **Gemini-3-only niyam** (line 2404-2411) — model naam me `gemini-1`/`gemini-2` dikha toh zabardasti Gemini 3 par le jata hai (`gemini-3.8-flash` / `gemini-3-pro-preview`). |
| `agent/anthropic_adapter.py` + `anthropic_*.py` | Anthropic ke khaas andaaz ka anuvaad (messages/thinking). OpenAI-compatible raaste ke liye zaroori nahi. |
| `agent/auxiliary_*.py` (bohot si files) | Chhote sahayak kaam dusre (saste) model se: title banana, compression ka saar, vision jaanch aadi. |
| `agent/memory_manager.py`, `agent/memory_provider.py` | Memory ka darwaza — alag note (memory-persona.md) me. |
| `agent/background_review.py` | Turn ke baad peeche-peeche chalti "seekhne" wali jaanch — skills/memory ko sudharne ka dawa isi me dikhta hai (SKILL.md padho-likho wale niyam iski comments me hain). |

## 3. Input / Output / Side-effects

**Input:** `run_conversation(user_message, conversation_history,
system_message=None, task_id=None, stream_callback=None, ...)`
(turn_facade.py line 23 signature khud padha). Saath me agent ke andar
pehle se: model, provider, base_url, enabled_toolsets, session_id,
session_db, memory_manager, max_iterations (iteration budget).

**Output:** ek result dict — final jawab (final_response), usage
(tokens ka hisaab), aur haalat ke nishan (partial, interrupted,
compression_exhausted jaise — conversation_loop ke aakhir me dekha).

**Loop ka asal dhancha** (`_run_conversation_turn`, line 1547 se):
1. `build_turn_context()` — mahaul taiyaar (system prompt + history +
   naya message).
2. Gol chakkar, jab tak `api_call_count < max_iterations` aur
   iteration budget bacha hai:
   `begin_iteration → prepare_iteration → assemble_api_request →
   run_preflight_gate → announce_api_call →` **API retry loop**
   (`_run_api_retry_loop`: perform_api_call + galti par ilaaj) →
   `normalize_model_response →` tool calls hain toh
   `run_tool_round`, warna `finish_text_response`.
3. `finalize_turn()` — memory sync, session save, usage.

**Side-effects:**
- Har API call se pehle `.env` ki nayi credential/base-url apna li
  jati hai (`_try_refresh_env_client_credentials`, loop ke shuru me) —
  matlab Settings se key badli toh agle turn se nayi chalegi.
- Messages SessionDB me turn ke dauraan hi likhe jate hain
  (incremental persistence — fail ho toh sirf wohi turn rukta hai,
  comment saboot loop me).
- Compression: context bhar jaye toh beech turn me baat chhoti hoti
  hai; samay khatm ho toh `compression_exhausted` ke saath aadha
  result laut'ta hai.
- Background review thread: turn ke baad memory/skills sudharne ki
  koshish apne aap chal sakti hai (`_spawn_background_review`,
  run_agent.py line 753).

## 4. Dusre modules se rishta

- **gateway/** aur **hermes_cli/** upar se bulate hain; agent khud
  kisi darwaze ko nahi jaanta — `platform` sirf ek naam hai.
- **providers/**: agent profile padh kar client banata hai
  (providers note dekho); `api_mode` ka faisla provider/base_url se
  hota hai.
- **tools/**: `model_tools.py` ke through — `get_tool_definitions()`
  model ko auzaar batata hai, `handle_function_call()` chalata hai.
- **hermes_state (root)**: session/messages ki asal bachat yahi hoti
  hai; `hermes_core` ka chhota TurnEngine is loop ka **samanantar
  saaf roop** hai, asal raasta nahi (hermes_core note dekho).
- **skills/**: system prompt me skills ka index jata hai
  (`prompt_builder.py` — `<available_skills>` block, context_breakdown
  me regex saboot); model chahe toh `skill_view` tool se poori skill
  padhta hai.

## 5. Android/Kotlin me dobara banane ki khaas baatein

- **Seedha ban jayega:** Loop ka phase-dhancha (context → API call →
  tool round → finalize) Kotlin coroutines me saaf utrega — asal me
  Python wala `_run_phase` + verdict (break/continue/return) wala
  andaaz ek sealed-class/state-machine me aur saaf hoga. Retry/
  fallback ki neeti (kaun si galti par dobara, kab rukna) data ke
  roop me utaari ja sakti hai.
- **Mushkil hai:** (1) Sheer aakar — loop ke 40+ `turn_*.py` hisse;
  har ek kisi purane haadse ka ilaaj hai (comments me issue number
  bhare hain). Kotlin me **sab kuch nahi** chahiye: phone ke liye
  core gol (API call + tool round + retry + compression + finalize)
  pehle, baaki haadse-wale ilaaj BAAD ME, asal istemal dekh kar.
  (2) Prompt caching ki bareeki (stable/volatile hisse, Anthropic
  cache-control) — FreeLLMAPI/OpenAI-compatible raaste par iska
  fayda kam hai; pehle sadharann prompt, caching BAAD ME.
  (3) Streaming ke beech interrupt aur redirect wali chaal
  (turn_api_call me response aur redirect ke "cross" hone ki baat) —
  Kotlin Flow me yeh cancellation se hoga, par vyavhaar milana
  pareeksha maangega.
- **Badalna padega:** (1) **Gemini-3-only wala zabardasti niyam**
  (agent_init.py) — yeh user ki apni customization hai; Kotlin me
  yeh ek saaf config-niyam hona chahiye, code me chhupa hua nahi,
  taaki user chahe toh band kar sake. (2) `api_mode` ke chaar raaste
  me se pehle **sirf OpenAI-compatible (chat_completions)** — Codex
  app-server subprocess wala rasta phone par hai hi nahi. (3) `.env`
  refresh wali chaal Keystore/config observer se badlegi.

## 6. Khule sawal / jo saaf nahi hua

1. `build_turn_context` ke andar system prompt ki theek-thaak
   jod-ghata (kaun sa hissa kab cache hota hai) outline se aage nahi
   padhi — prompt_builder.py 1,200+ lines ka snapshot/cache hisaab
   baaki hai.
2. Auxiliary (sahayak model) ke kaam asal me kab-kab chalte hain aur
   phone par unka kharcha (har title/saar par ek extra API call)
   kitna padega — gin kar nahi dekha.
3. Background review asal me skills/memory me **kya badalta hai** —
   iske comments padhe, chal kar (ya poori file padh kar) pakka
   nahi kiya. "Self-improving" dawe ki jaanch Phase 4 se pehle
   honi chahiye.
4. Compression ka asal algorithm (kaun si baat bachegi, kaun si
   udegi) `conversation_compression*.py` ki bheed me hai — sirf
   darwaze dekhe, andar ka hisaab nahi.
