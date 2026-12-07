# Android Hermes Agent

Hermes agent ke pure code ko reverse engineer karke, Android ke liye
**bilkul native** dobara banana — bina Termux, bina Ubuntu ke.
App khud Hermes hogi, seedha phone ke system par chalegi.

## Kaam ki halat

- Code library taiyaar hai (Jenna, Rin, Mobile-Harness, AndroidHarness ke
  code + Hermes ka pura source) — naksha: `INVENTORY.md`
- Hermes reverse engineering ka plan: `HERMES_RE_PLAN.md`
  - Phase 0 — version milaan
  - Phase 1 — poora naksha (kaun sa hissa kya karta hai)
  - Phase 2 — phone-fit jaanch ✅ (2026-12-07 — `HERMES_PHONE_FIT.md`)
  - Phase 3 — hissa-dar-hissa gehri padhai ✅ (2026-12-07 — `notes/`, 7 modules)
  - Claude Code ki doosri rai ✅ (2026-12-07 — `CLAUDE_CODE_PLAN.md`, jaanch ke saath)
  - **FINAL_PLAN ✅ (2026-12-08 — `FINAL_PLAN.md`) — dono plans mila kar ek pakka antim plan; agla kadam build (Phase 4)**
  - Phase 4 — Android (Kotlin) me native dobara banana
  - Phase 5 — saboot ke test

## Pakke niyam

- Koi Termux / Ubuntu nahi — pure native Android.
- User ka provider / model / key kabhi reset nahi hoga.
- Har daave ke saath saboot (file, test) — bina saboot "ho gaya" nahi.
