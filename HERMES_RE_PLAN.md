# Hermes Reverse Engineering Plan — Phone Par Native Chalane Ke Liye

**Lakshya:** Hermes agent ke pure code ko jad se samajhna, taaki woh phone par
asal (native) roop me chale — apni khud ki app ke andar, bina upar-upar ke jugaad ke.
Misaal: jaise modder teams leak hue code ko reverse engineer karke PC port bana
rahi hain — waisa hi kaam, bas code hamara apna hai.

**⭐ USER KI PAKKI HIDAYAT (2026-12-07 ~19:37 IST): is baar koi Termux nahi,
koi Ubuntu nahi.** Hermes ke pure code ko reverse engineer karke **Android ke
liye native dobara banana hai** — app khud Hermes hogi, seedha phone ke system
par chalegi. Isiliye Phase 4 ka roop badal gaya hai: kata hua Python core
Termux me NAHI chalega — uski jagah har hissa Android ki apni bhasha (Kotlin)
me dobara banega. Neeche ke phase isi nayi hidayat se padho.

## Jo code hamare paas hai

- `~/workspace/antigem-personal/hermes-agent-repo/` — Hermes ka **pura source**
  (328 MB, git history ke saath): agent/, gateway/, hermes_core/, hermes_cli/,
  hermes_platform/, providers/, tools/, skills/, cron/, native/, plugins/,
  web/, ui-tui/, tui_gateway/, acp_adapter/
- Jenna ke andar baked wala roop (hermes-source.zip) — phone par bheja gaya version
- Phone par chalta hua asal version (Jenna ke andar, bridge se jaanch sakte hain)
- Repo ke andar pehle se maujood: REENGINEERING_PLAN.md, SOURCE_AUDIT.md
  (purane kaam — inhe pehle padhna hai, dobara shuru nahi karna)

## Phase 0 — Ek master copy, version milaan

- Hermes repo ko `own-app-lab/sources/hermes/` me lao.
- Teen roopon ka milaan: GitHub repo vs Jenna-baked zip vs phone par chalta version.
  Kaun sa version kaha hai, farak kya hai — ek list.
- **Deliverable:** `HERMES_VERSION_MAP.md`

## Phase 1 — Poora naksha (architecture map)

Har bade hisse ka kaam aur aapas ka data flow:

- `hermes_cli/` — bahar ka darwaza: command kaha se aata hai
- `gateway/` — 8642 wala api_server: chat ka aana-jaana, session sambhalna
- `agent/` — dimag: conversation loop, model ko bulana, jawab banana
- `hermes_core/` — beech ki sajhi cheezein
- `providers/` — model wali companies se baat (OpenAI-compatible layer)
- `tools/` — agent ke auzaar (file, terminal, web...)
- `skills/` — skills ka padhna-chalana
- `cron/` — samay par khud chalne wale kaam
- `native/` — machine ke saath seedha judne wala hissa (phone ke liye sabse khaas)
- `plugins/`, `optional-mcps/`, `acp_adapter/` — bahari judav

**Deliverable:** `HERMES_MAP.md` — har hisse ka kaam, uske bade files, data flow ka diagram (text me).

## Phase 2 — Phone par chalne ki jaanch (runtime sach)

- Python version aur saari dependencies ki list; har ek ke saamne:
  phone (pure bionic Termux) par chalta hai / nahi / badlav chahiye.
- Jaane hue dard ke point pehle: aiohttp (gateway isi par atka tha),
  uv lockfile wali gadbad, koi bhi compiled (C/Rust) wala hissa.
- Kaun si dependency asal me zaroori hai aur kaun si sirf PC ke liye hai.
- **Deliverable:** `HERMES_PHONE_FIT.md` — dependency-dar-dependency report.

## Phase 3 — Hissa-dar-hissa gehri padhai

- Har bade module ki alag RE note: kya leta hai, kya deta hai, kya side-effect hai,
  phone par rakhna hai ya nahi, aur kyun.
- Kaam Claude Code + Antigravity se module-wise karwana hai; har report ki
  **jaanch main khud file khol kar karungi** (purani seekh: summary par andha
  bharosa nahi — ek baar banawati report pakdi ja chuki hai).
- **Deliverable:** `notes/` folder me module-wise notes.

## Phase 4 — Phone ke liye kata hua core

- Sirf woh hisse jo apni app ko chahiye: chat loop + provider layer + skills +
  memory/persona + chune hue tools + gateway ka halka roop.
- PC-only hisse (desktop channels, bhari web UI) bahar.
- Yeh kata hua core hi apni app ki neev hoga — asal Hermes code se bana,
  par phone ke liye saaf aur halka.
- **Deliverable:** `hermes-core-phone/` — kata hua, chalne layak roop + uski soochi.

## Phase 5 — Saboot ke test

- Kata hue core ko pehle Muse ke computer par, phir phone par chala kar jaanch.
- Pehla case study: **abhi atka hua gateway** — 8642 par chat round-trip
  saaf chalna hi pehla saboot hoga.
- Har hisse ka chhota test: provider jawab, skill chalti hai, memory banti hai,
  tool chalta hai.
- **Deliverable:** `HERMES_TEST_REPORT.md` — kya chala, kya nahi, saboot ke saath.

## Kaam ke niyam

- EK BAAR ME SAB nahi — phase-dar-phase, har phase ke baad user ko natija.
- User ka provider/model/key kabhi reset nahi hoga (pakka purana niyam).
- Koi build tab tak nahi jab tak Phase 4 ka core taiyaar na ho.
- Har daave ke saath saboot (file ka naam, test ka natija) — bina saboot ke
  "ho gaya" nahi kehna.
