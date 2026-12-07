# PROGRESS — Android Hermes Agent (FINAL_PLAN ke 9 kadam)

*Har run is file ko update karta hai: kya ho gaya, kya bacha, kya atka hai.
Repo: `radhesolanki319-pixel/android-hermes-agent` — code `project-repo/app-src/` me.
Yeh file `own-app-lab/PROGRESS.md` (asal) aur `project-repo/PROGRESS.md`
(meel — GitHub par bhi dikhe) dono jagah ek jaisi rakhi jati hai.*

## Haal (2026-12-08 ~00:47 IST)

- **Chal raha kadam: Kadam 1** — Dhaancha + 8642 server + pehla chat round-trip.
- Skeleton pehle se push hai (commit `5b64535`): Ktor CIO server 8642,
  Room SessionDB (chhota schema), foreground service, MainActivity health check.
- **Is run (2026-12-08 ~00:47 IST) — Kadam 1 ka baaki auth hissa poora:**
  - `gateway/ServerKeyStore.kt` (naya): server key Android Keystore me —
    32 random bytes, AES-256-GCM se encrypt, private SharedPreferences me;
    pehli baar banti hai, phir wahi wapas milti hai (key kabhi reset nahi).
    Constant-time jaanch (SHA-256 + `MessageDigest.isEqual`), chhoti key
    mana hai, kharab data par nayi key banti hai. Koi nayi dependency nahi.
  - `gateway/HermesApiServer.kt`: har `/v1/*` request par
    `Authorization: Bearer <key>` ki jaanch (Ktor intercept, routing se
    pehle); galat/missing key par 401 + OpenAI-andaaz
    `{"error": {"type": "invalid_api_key"}}`. `/health` khula hai (liveness).
    Server start hote hi key bani hui pakki hoti hai (`ensureKeyExists`).
  - `HermesApp.kt`: `serverKeyStore` lazy + server ko verifier diya.
  - `MainActivity.kt`: "Server key copy karo" button — key clipboard me,
    screen par sirf pehle 6 akshar (bina iske Kadam 1 ka saboot-test ho hi
    nahi sakta).
  - Khud jaanch: teeno badli files dobara padhi — constructor wiring,
    imports, intercept order, GCM/Keystore istemal sahi; koi Kadam-1 TODO
    baaki nahi. **Local compile nahi ho sakta (VM par Gradle daemon nahi
    chalta — pakki baat); compile ki jaanch CI par hogi jab workflow lagega.**
  - Koi API key code/file me nahi likhi; koi provider/model default nahi.

## Kadam-dar-kadam halat

| Kadam | Halat | Kya ho gaya / kya bacha |
|---|---|---|
| 1 — Dhaancha + 8642 server + pehla chat round-trip | 🔶 Chal raha | Dhaancha + Room schema + Ktor server + Keystore auth — **code poora**. Bacha: **phone par asal saboot** (`/health` + key ke saath `/v1/models` + galat key par 401) — CI build ke baad. `/v1/chat/completions` ka asal handler Kadam 3 me aayega (abhi saaf 501). |
| 2 — Provider layer | ⬜ Shuru nahi | `ProviderProfile` contract, band registry (`custom` + `freellmapi`), OkHttp client, `fetch_models` fallback, `reasoning_effort` andaaz. **Agli baari ka kaam.** |
| 3 — Agent loop (dimag) | ⬜ Shuru nahi | Turn loop, retry neeti, compression Tier 1, precedence jaali (request > session > config). |
| 4 — Memory + Session poora roop | ⬜ Shuru nahi | Session jeevan, FTS5 search, memory store + tool, `memory_guidance` hu-ba-hu. Pehle khula sawal #2/#5 (memory file ya DB, kaun sa provider tha) pakka karna hoga. |
| 5 — Tools (auzaar) | ⬜ Shuru nahi | ToolRegistry + 6 Android tools (CameraManager torch — PowerManager NAHI), ApprovalGate, InterruptBus. Display tool NAHI banega. |
| 6 — Skills (sirf padhna) | ⬜ Shuru nahi | Skill reader + frontmatter + `skill_view` tool. |
| 7 — Persona | ⬜ Shuru nahi | Settings + `persona.yaml`/SOUL.md import + Gemini-3-only saaf on/off config. |
| 8 — Background kaam | ⬜ Shuru nahi | WorkManager/AlarmManager cron badlav. |
| 9 — Aakhri jaanch | ⬜ Shuru nahi | `HERMES_TEST_REPORT.md` — 8642 round-trip asal phone par, Jenna se jod kar. |

## WAITING_USER (side karke baaki kaam chalta rahega)

1. **GitHub workflow file (`.github/workflows/build.yml`)** — CI build ke liye
   chahiye. Token ke paas workflow scope nahi hai, aur Muse GitHub App ke
   paas bhi workflow permission nahi hai — file sirf web UI se, user ke tap
   se lagegi. Iske bina APK/build ki jaanch nahi ho sakti; code-kaam is par
   nahi rukta.
2. **App ka naam aur package** — user tay karega (FINAL_PLAN §1). Abhi
   placeholder `com.hermes.agent` / "Hermes Agent" hai; badalna asaan rakha
   hai (ek jagah namespace + applicationId, har file ki `package` line).

## Agli baari (next run)

- Kadam 2 shuru karo: `ProviderProfile` contract poora (reasoning andaaz,
  auth tareeka, model-list fallback — notes/providers §2, §5 ke hisaab se),
  band registry me `custom` + `freellmapi` profiles, OkHttp +
  kotlinx-serialization wala OpenAI-compatible client. Koi key code me nahi;
  key sirf Keystore se (Kadam 1 wala tareeka hi provider keys par bhi lagega
  — design note: provider keys ke liye alag EncryptedSharedPreferences /
  Keystore entry, Kadam 2 me tay karna).
- Kadam 1 ka phone-saboot WAITING_USER #1 (workflow) par atka rahega —
  uska intezaar kiye bina Kadam 2 aage badhega.

## Run log (chhota)

- 2026-12-08 ~00:30 IST — FINAL_PLAN pakka (commit `955d1eb`).
- 2026-12-08 ~00:46 IST — Kadam 1 skeleton push (commit `5b64535`, 18 files).
- 2026-12-08 ~00:47 IST — Kadam 1 auth hissa: ServerKeyStore + /v1/* 401
  jaanch + key copy button (is run).
