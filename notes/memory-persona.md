# Note: Memory + Persona — Yaad aur pehchan

*Phase 3 gehri padhai. Isme teen jude hue hisse hain: persona
(pehchan), built-in memory (andar ki yaad), aur bahari memory
providers (plugin wale). Daave padhi/grep ki gayi files se hain.*

## 1. Kaam (aasan shabdon me)

**Persona** batata hai ki assistant *kaun* hai — naam, user ka naam,
bolne ka andaaz, bhasha. **Memory** batata hai ki woh *kya yaad
rakhta* hai — user kaun hai, kya pasand hai, purani baatein — taaki
har baat shuru se na shuru karni pade. Dono system prompt ke raaste
har turn me model ke saamne rehte hain. Ek saaf batwara pure code me
dikhta hai: **pehchan aur pasand = memory/persona; kaam ki vidhi =
skills** (skills note §4)।

## 2. Bade files aur unka role

### Persona

| File | Role |
|---|---|
| `persona_config.py` (root, 81 lines — poora padha) | User ki apni customization. `PersonaConfig` dataclass: `assistant_name` (default **"JARVIS"**), `user_name` (default **"Boss"**), `tone` ("witty, sharp, loyal... direct and proactive"), `language_mode` (default `hinglish_natural`), `system_brief`. `format_identity_prompt()` inse pehchan wala prompt-block banata hai — Hinglish mode me "native fluency in natural Hinglish" wali hidayat khud jud jati hai. `load_persona()` pehle env (`ASSISTANT_NAME`, `ASSISTANT_USER`, `ASSISTANT_TONE`, `ASSISTANT_LANGUAGE`) dekhta hai, phir `~/.hermes/persona.yaml` use upar jeet jata hai; nateeja cache hota hai. |
| `SOUL.md` (root) | Persona ka likha hua vistaar roop — "You are JARVIS... fiercely loyal partner built exclusively for Boss..." System prompt ka hissa banta hai (prompt_builder context files ke raaste — Phase 1)। |
| `agent/agent_init.py` ki Gemini-3 hidayat | Persona nahi, par pehchan se judi user-customization — agent note §2 me hai. |

### Built-in memory (andar ki yaad)

| File | Role |
|---|---|
| `tools/memory_tool.py` + `tools/memory_tool_store.py` | `memory` naam ka tool (registry.register, memory_tool.py line 449) — model isse yaadein padhta/likhta hai. Store wala hissa asal rakh-rakhaav karta hai **(store file ka andar gehrai se nahi padha — §6)**। |
| `agent/system_prompt.py` | Har turn prompt me yaad ghulti hai: `_memory_parts()` (line 516) — `_memory_store.format_for_system_prompt(kind)` se do blocks: **"memory"** (baatein) aur **"user"** (user profile), har ek apne enabled jhande ke saath. Yeh prompt ke **volatile** hisse me jate hain (upar ki docstring: stable/volatile ka batwara prompt-caching ke liye hai)। |
| `run_agent.py` ke memory hisse | Turn ke aakhir me memory ka bandobast: `commit_memory_session()` (line 881), `_sync_external_memory_for_turn()` (line 888), `shutdown_memory_provider()` (line 867) — AIAgent khud inka malik hai। |

### Bahari memory providers (plugin wale)

| File | Role |
|---|---|
| `agent/memory_provider.py` | `MemoryProvider` ka saaf contract (ABC, line 84): `system_prompt_block()`, `prefetch(query)` / `queue_prefetch()`, `sync_turn(...)`, `get_tool_schemas()` + `handle_tool_call()`, aur jeevan ke hook — `on_turn_start`, `on_session_end`, `on_session_switch`, `on_pre_compress`, `on_delegation`। |
| `agent/memory_manager.py` | `MemoryManager` (line 391) — saare providers ka upar-wala: har turn prefetch ikattha karna, prompt block banana (`build_memory_context_block`, line 372), bahar jane wale text ki safai (**`sanitize_context` / egress redaction** — provider ko bhejne se pehle raaz-daar baatein kaatna, line 173-229 ke aas-paas)। Gateway api_server iska **checkout/checkin** karta hai: session ki memory turn ke liye nikalti hai aur turn ke baad wapas (gateway note §2)। |
| `plugins/memory/` | Asal providers: `holographic/` (apna store.py + retrieval.py — sabse poora), `byterover/`, `retaindb/` — har ek plugin.yaml + `__init__.py`। Kaun sa sakriya hai, yeh config se tay hota hai **(kaun sa wala phone par chalu tha — pakka nahi, §6)**। |

## 3. Input / Output / Side-effects

**Persona:** input = env + `~/.hermes/persona.yaml` (dono na ho toh
JARVIS/Boss wale defaults); output = prompt ka pehchan block;
side-effect koi nahi (sirf cache)।

**Memory ka ek turn ka chakkar:**
1. Turn shuru: MemoryManager providers se `prefetch` — is baat se
   judi purani yaadein nikalti hain → prompt ke volatile hisse me।
2. Built-in store ke memory/user blocks bhi prompt me।
3. Turn ke beech: model `memory` tool se nayi yaad likh sakta hai।
4. Turn khatm: `sync_turn` / `commit_memory_session` — is baat ki
   nayi yaadein store me; session badle toh `on_session_switch`।

**Side-effects:** files/DB me yaadein banti-badalti hain (built-in
store ka asal roop §6 ka sawal hai); bahari provider ho toh
**network par data ja sakta hai** — isiliye egress redaction wala
hissa hai: bahar bhejne se pehle text saaf hota hai।

## 4. Dusre modules se rishta

- **agent/**: system_prompt aur turn ke dono sire (shuru ka
  prefetch, aakhir ka commit) agent loop me ghule hain।
- **hermes_state/**: session ki yaad (baat-cheet) aur lambi yaad
  (memory) **alag** hain — pehli DB me, dusri memory store me।
  Yeh batwara Kotlin me bhi rahega।
- **skills/**: batwara §1 wala — vidhi skills me, pehchan/pasand
  memory me; background_review dono ko alag rakhne ki koshish
  karta hai।
- **gateway/**: memory ka checkout/checkin api_server ke session
  se bandha hai — ek session ki yaad dusre me na ghuse, iska
  bandobast wahi hota hai।

## 5. Android/Kotlin me dobara banane ki khaas baatein

- **Seedha ban jayega:** Persona ka poora khayal — ek chhoti
  config (naam, user naam, tone, bhasha) jo prompt block banaye।
  Kotlin me yeh app ki settings screen se badlegi; **persona.yaml
  wala tareeka hu-ba-hu rakha ja sakta hai** taaki user ki bani
  hui pehchan waisi ki waisi aa jaye। Memory ka turn-chakkar
  (prefetch → prompt → commit) bhi saaf utrega।
- **Mushkil hai:** (1) Kaun si baat yaad rakhne layak hai — yeh
  faisla model khud karta hai (memory tool ke raaste); prompt me
  di gayi hidayat (memory_guidance, system_prompt.py line 281)
  hi asal niyam hai — woh hidayat Kotlin me hu-ba-hu chahiye
  warna yaado ka swabhaav badal jayega। (2) Prompt ka stable/
  volatile batwara caching se juda hai; OpenAI-compatible raaste
  par iska roop badlega।
- **Badalna padega:** (1) Bahari memory providers (holographic
  aadi) pehle **NAHI** uthenge — pehle built-in store hi kaafi
  hai; data phone se bahar bhejna (egress) is project ke
  "sab apne phone par" wale vaade ke khilaf bhi hai। Redaction
  wala khayal phir bhi rakhna hai — model ko bheja jane wala
  context bhi ek tarah ka egress hai। (2) Memory store ka roop:
  jo bhi asal roop nikle (§6), Kotlin me woh Room/SQLite par
  ek saaf table hoga — purani yaadein **migration** se aayengi,
  reset se nahi (user ke provider/key wale niyam ki tarah, yaad
  bhi uski apni hai)।

## 6. Khule sawal / jo saaf nahi hua

1. **Built-in memory store asal me kya hai** — files
   (MEMORY.md/USER.md andaaz) ya DB? `memory_tool_store.py`
   gehrai se nahi padha; system_prompt me "USER.md" ka naam
   docstring me aata hai, isse file-roop ki **bhaari sambhaavna**
   hai par pakka saboot nahi। **(Sambhaavna — nishan laga diya।)**
   Phase 4 se pehle yeh pakka karna sabse zaroori hai, kyunki
   migration isi par tikegi।
2. Phone (Jenna) par kaun sa memory provider sakriya tha —
   built-in hi, ya holographic bhi? Config jaanch baaki hai।
3. `format_for_system_prompt` yaado ko kis seema (chars/tokens)
   me kaat'ta hai — prompt bharne se bachav ka yeh hisaab nahi
   padha।
4. Persona ka `tone` field asal prompt me **kaha** ghulta hai —
   `format_identity_prompt` me tone seedha nahi dikhta (sirf
   system_brief dikhta hai); tone ka istemal kahi aur hota hoga,
   woh rasta nahi khola।
