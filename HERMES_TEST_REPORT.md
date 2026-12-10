# HERMES TEST REPORT — Kadam 9 (Aakhri jaanch)

*FINAL_PLAN Kadam 9: poori app ki end-to-end jaanch — wahi pehla case study
jo RE plan me tha: **8642 par chat round-trip** asal phone par, Jenna chat
ko is naye app se jod kar; provider jawab, skill chalti hai, memory banti
hai, tool chalta hai — har hisse ka chhota test.*

**Sthiti: SHURU NAHI HUI — saare test PENDING hain.** Yeh file Kadam 9 ka
dhancha hai; koi test abhi pass/fail nahi hua hai. Test sirf asal phone
par honge (is VM par Gradle daemon nahi chalta; build GitHub Actions par
hota hai).

**Pehle poora hona hai (final APK se pehle):**
- [ ] Dark-mode default — neev taiyaar hai (`ui/HermesTheme.kt` +
  `res/values/themes.xml`); wiring baaki hai (ChatActivity ke bulbule +
  manifest theme — atomic flip, ek hi commit me).
- [ ] Saare hisso ki wiring — HermesApp/ChatActivity me naye hisso ka
  jod (mission loop ki in-flight files me chal raha hai).
- [ ] Aakhri APK — GitHub Actions (`Build Android Hermes Agent`) se
  release build, CI green.

## Test 1 — 8642 par chat round-trip (asal phone)

- **Kya:** Phone par app kholo → server port 8642 par ZINDA dikhe →
  chat me message bhejo → agent ka jawab wapas aaye.
- **Saboot chahiye:** phone screenshot (server status + chat), round-trip
  waqt.
- **Sthiti:** PENDING — phone test baaki.
- **WAITING_USER:** user ko final APK install karke app kholni hogi aur
  Settings me **apni khud ki key** lagani hogi (key kabhi chat me nahi
  likhni; koi default provider/model/key app me nahi hai).

## Test 2 — Jenna chat se jod

- **Kya:** Jenna chat (AntiGem-based app) is naye app ke agent se baat kare.
- **Saboot chahiye:** Jenna se bheja message → Hermes agent ka jawab.
- **Sthiti:** PENDING — phone + Jenna app chahiye.

## Test 3 — Provider jawab

- **Kya:** User ki key se provider (user ki pasand) se asal model jawab de.
- **Saboot chahiye:** chat me model ka jawab, provider/model naam ke saath.
- **Sthiti:** PENDING — user ki key ke bina nahi ho sakta (WAITING_USER).

## Test 4 — Skill chalti hai

- **Kya:** Chat se ek skill chalao (jaise session/memory wali) aur uska
  asar dekho.
- **Saboot chahiye:** skill ka output chat ya log me.
- **Sthiti:** PENDING.

## Test 5 — Memory banti hai

- **Kya:** Baat-cheet ke baad session/memory save ho aur app dobara
  kholne par purani baat dikhe.
- **Saboot chahiye:** app band karke dobara kholo → purani chat dikhe.
- **Sthiti:** PENDING.

## Test 6 — Tool chalta hai

- **Kya:** Chat se ek tool chalao (jaise file/session tool) aur uska
  natija dekho.
- **Saboot chahiye:** tool ka output.
- **Sthiti:** PENDING.

## Nateeja

| Test | Sthiti |
|------|--------|
| 1. 8642 chat round-trip | PENDING |
| 2. Jenna chat jod | PENDING |
| 3. Provider jawab | PENDING |
| 4. Skill | PENDING |
| 5. Memory | PENDING |
| 6. Tool | PENDING |

**Aakhri report user ko tabhi jayegi jab:** 205/205 ✅ (HO GAYA) + dark-mode
wiring + aakhri APK + is report ke saare test phone par pass. Usse pehle
koi message nahi (silence order 2026-12-08).
