# Note: skills/ — Seekhi hui kalaayein (skills system)

*Phase 3 gehri padhai. Daave padhi/grep ki gayi files se hain.*

## 1. Kaam (aasan shabdon me)

Skill matlab: ek kaam ko **kaise** karna hai, woh vidhi Markdown me
likhi hui ek file. Agent kaam ke samay sahi skill padh leta hai aur
wohi tareeka apnata hai — jaise naukar ko kaam se pehle us kaam ki
likhi hui vidhi de di jaye. Hermes ki khaasiyat yahi hai ki woh
skills sirf padhta nahi, **khud nayi skill bana aur purani sudhaar
bhi sakta hai** (khud ke bayaan me "self-improving" — is dawe ki
gehri jaanch §6 me khuli rakhi hai). Format khula standard hai
(agentskills.io — Phase 1, README saboot), matlab skills kisi ek
app me band nahi hain.

## 2. Bade files aur unka role

| File / jagah | Role |
|---|---|
| `skills/<samoohe>/<naam>/SKILL.md` | **Asal skill.** Har skill ek folder: andar `SKILL.md` (zaroori) + chaaho toh `references/`, `templates/`, `scripts/` (background_review.py ki comments se pakka). Upar YAML frontmatter: `name`, `description`, `version`, `author`, `platforms`, `metadata.hermes.tags`, `related_skills`, `prerequisites.commands` (ek asal SKILL.md — `skills/apple/apple-notes/SKILL.md` — khol kar padha). Neeche vidhi aasan bhasha me, kadam-dar-kadam. |
| `skills/` ke 13 samoohe | apple, autonomous-ai-agents, creative, devops, email, media, note-taking, productivity, research, social-media, software-development, web + `index-cache` (ls saboot). Is repo me kul 331 files (Phase 1). |
| `optional-skills/` | Saath aati hain par sakriya nahi — user chahe toh chalu kare. |
| `agent/prompt_builder.py` | System prompt me **skills ka index** jata hai: sirf naam + varnan ki soochi `<available_skills>` block me (agent/context_breakdown.py me is block ka regex mila — pakka saboot). Poori skill prompt me **nahi** jati — warna context bhar jayega. Index ki cache disk par bhi bachi rehti hai (`.skills_prompt_snapshot.json`, prompt_builder.py line 1216). |
| `tools/skill_manager_tool.py` + bhai files | Skills ke auzaar: `skill_view` (poori skill padhna), banana, badalna, patch karna, mitana (`_create_skill`, `_edit_skill`, `_patch_skill`, `_delete_skill` — outline padha). Saath me suraksha: frontmatter ki jaanch (`_validate_frontmatter`), aakar ki seema, naam ki jaanch, har skill par alag lock (`_skill_mutation_lock`), aur agent-bani skill par security scan (`_security_scan_skill`, `_guard_agent_created_enabled`). |
| `tools/skill_usage.py`, `skill_ledger.py`, `skill_provenance.py` | Hisaab: kaun si skill kab istemal hui, kisne banayi (provenance — agent ne ya user ne), ledger. |
| `tools/skills_guard.py`, `skill_linter.py`, `skills_ast_audit.py` | Bahar se aayi skill ki jaanch (khatarnak baat toh nahi) aur likhai ki quality. |
| `agent/background_review.py` | Turn ke baad chalti jaanch jo skills ko **sudhaarne** ka kaam karti hai — iski lambi comments me library ka aadarsh roop likha hai: class-level skills, SKILL.md me hamesha-wale niyam, gehrai `references/` me, aur "vidhi skills me rakho, memory me nahi" wala niyam. |

## 3. Input / Output / Side-effects

**Padhne ka rasta (har turn):**
1. System prompt bante samay skills index (naam+varnan) prompt me
   jata hai — input: `~/.hermes/skills/` (aur profile ke skills)
   ke folders ka scan; output: `<available_skills>` block.
2. Model ko lage ki koi skill kaam ki hai → `skill_view(name)` tool
   call → poori SKILL.md jawab me aati hai → model usi vidhi se
   kaam karta hai.

**Likhne ka rasta:** agent (ya background review) skill_manager ke
auzaaro se nayi SKILL.md bana/badla sakta hai — side-effect: asal
files badalti hain, lock ke saath, jaanch ke baad. Skills user ke
ghar (`~/.hermes/skills/`) me rehti hain, repo wali sirf shuruati
khazana hai **(yeh aakhri baat prompt_builder ke `get_skills_dir()`
aur snapshot path se nikli hai — seedha saboot aadha hai, §6)**।

**Dusra side-effect:** har skill ki platforms/prerequisites jaanch —
jo skill is machine par nahi chal sakti (jaise macOS wali memo
command), woh model ko dikhai nahi deni chahiye; index banate samay
yeh chhaant hoti hai **(tareeka prompt_builder ke hisse me dekha,
poora pakka nahi — §6)**।

## 4. Dusre modules se rishta

- **agent/**: prompt_builder index deta hai; background_review
  sudhaar karta hai; loop sirf tool ke raaste skill padhta hai.
- **tools/**: skill ke saare auzaar registry me darj hote hain —
  skills system asal me tools ke upar chalta hai.
- **memory/**: saaf batwara hai (background_review ki comment):
  "kaun hai / kya pasand hai" = memory; "kaam kaise karna hai" =
  skills. Dono ek dusre ki jagah nahi lete.
- **providers/**: koi seedha rishta nahi — skill sirf text hai,
  kisi bhi model ke saath chalti hai. **Yahi iski taakat hai.**

## 5. Android/Kotlin me dobara banane ki khaas baatein

- **Seedha ban jayega — sabse aasan module:** Skill sirf Markdown
  file hai. Kotlin me chahiye: folder scan, frontmatter (YAML)
  padhna, index bana kar prompt me jodna, aur `skill_view` jaisa
  ek tool. **Rin ki 3,786 skills aur is repo ki skills waise ki
  waise chalengi** — format nahi badlega, ek bhi skill dobara
  nahi likhni padegi. Yeh pure project ki sabse badi bachat hai.
- **Mushkil hai:** Platforms/prerequisites wali chhaant Android me
  naye sire se sochni hogi — `prerequisites.commands` (jaise
  `memo`, `brew`) phone par matlab-hiin hai; Android ke liye
  "kis skill ko kaun sa Android tool chahiye" wala naya nishan
  (tag) banana pad sakta hai, warna model aisi vidhi apnayega jo
  phone par hai hi nahi.
- **Badalna padega:** Skill **likhne** wala hissa (khud banana/
  sudhaarna) pehle NAHI uthega — pehle sirf padhna. Wajah:
  (1) suraksha — agent ka khud file likhna app me asal anumati
  maangega; (2) background review ka vyavhaar pehle samajhna
  baaki hai (§6). Padhne wala hissa pehle din se, likhne wala
  BAAD ME, user ki saaf anumati ke saath.

## 6. Khule sawal / jo saaf nahi hua

1. **"Self-improving" dawa asal me kitna sach hai** — background
   review kab chalta hai, asal me kya badalta hai, aur galat
   sudhaar se bachav kya hai: comments padhe, poori file aur uske
   bulawwe nahi padhe. Phase 4 se pehle ki jaanch.
2. Skills asal me `~/.hermes/skills/` me hi rehti hain ya repo
   wali bhi seedha padhi jati hain — `get_skills_dir()` ka poora
   rasta nahi khola.
3. Index-cache (`skills/index-cache/`) ka kaam — naam dekha, andar
   nahi padha.
4. Phone par seed hui Rin ki 3,786 skills is repo ke format se
   **hu-ba-hu** milti hain ya unme apne nishan hain — milaan
   Phase 4 ki pehli jaanch hogi (project records se format ek
   hone ki ummeed hai, saboot nahi).
