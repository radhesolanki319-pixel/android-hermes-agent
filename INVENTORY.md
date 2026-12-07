# Own-App Lab — Code Library Inventory

Built 2026-12-07. Four codebases collected for reverse-engineering study toward the user's own app.
Root: `~/workspace/own-app-lab/sources/` — total ≈ 763 MB. Originals were not modified; nothing was pushed anywhere.
Excluded everywhere: `.git`, Gradle `build/` outputs, `*.apk`, keystore files, `*creds*` files, `.env` files, `local.properties`.

---

## 1. Jenna — `sources/jenna/` (485 MB)

- **Origin:** `~/workspace/antigem-personal/` — the user's personal rebuild of AntiGem v2.0.6 (by Santosh Kurmi), renamed "Jenna", package `ai.antigem`, currently at jenna14 (VC 168).
- **Form:** apktool decompile (apktool 2.10.0), NOT original source. Code is smali (R8-obfuscated class names like `a00.smali`), plus the full asset payload the app ships.
- **Layout:**
  - `decompiled/` — `AndroidManifest.xml`, `apktool.yml`, `smali/`, `smali_classes2/`, `smali_classes3/`, `res/`, `lib/`, `kotlin/`, `assets/`
  - `docs/` — 19 files: `JENNA_PLAN.md`, `SAAF_CHAT_NIYAM.md`, `HERMES_CHIP_PLAN.md`, `JENNA3..14` changelogs/reports, `JENNA_APP_SCAN_REPORT.md`, `REBRAND_CHANGELOG.md`, `PREP_REPORT.md`
- **Key systems:**
  - **Runtime core:** Termux-style Linux environment inside the app — `decompiled/assets/` holds `chroot/`, `glibc-min-arm64.tar.xz`, bootstrap/install scripts under `assets/bin/` (`backup_bootstrap`, `git_clone`, …)
  - **Mini-app system:** `decompiled/assets/mini-apps/` — HTML/JS mini-apps with `manifest.json` each: `jenna-chat`, `jenna-vision`, `jenna-kaam-board`, `jenna-app-builder`, `jenna-update`; SDK in `assets/miniapp-sdk/`, docs in `assets/mini-app-docs/`
  - **Agent runners:** shell layer in `assets/bin/` — `jenna-hermes.sh` (Hermes gateway lifecycle), `jenna-hissa2-install.sh` (Claude Code + Hermes install), seed files `jenna-persona.md`, `jenna-memory-seed.md`, `jenna-saaf-chat.md`; agent archives `hermes-source.zip`, `jenna-skills.zip`
  - **Bridge:** `assets/bin/jenna-bridge.sh` + `99-jenna-bridge-autorun.sh` (GitHub-mailbox command channel to Muse's VM)
  - **Self-update:** `assets/bin/jenna-update.conf`, mini-app `jenna-update`, `app_update` bridge kind
  - **Housekeeping:** `97-jenna-idle-stop.sh` / `jenna-idle-stop.sh` (Termux idle-stop), `98-jenna-provider.sh`, `jenna-clean.sh`, `99-jenna-skills-autorun.sh`
  - **Chat UI / terminal:** inside the obfuscated smali + `res/` (the app itself is a closed-source base; Jenna changes were smali patches — see `docs/` changelogs for every patch point)

## 2. Rin — `sources/rin/` (162 MB)

- **Origin:** `~/workspace/rin_merge/repo2/` — final merged Rin v4.8.2 source (git HEAD `6dd1f6d`). GitHub repos: `radhesolanki319-pixel/Rin` (Kotlin, ~109 MB, last pushed 2026-12-04) and `radhesolanki319-pixel/Rin-Companion` (companion/updater side).
- **Stack:** Kotlin Android app, package `com.androidharness.app` (built on the AndroidHarness base — see §4), Gradle KTS, AIDL services.
- **Layout:**
  - `app-source/` — full Gradle project: `app/src/main/java/com/androidharness/app/…`, `app/src/main/assets/` (`hermes/`, `skill-library/` with **3,786 skills**, `richtext/` KaTeX+Mermaid, `editor-tools/`, `learn/`, `net/`), `docs/`, `gradle/`
  - `docs/` — `merge.patch`, `merge41.patch` (how Rin was merged onto the base), `build-rin.yml` (CI), `claude_full_audit_report.md`, `v44_skills_manifest.md`
- **Key systems (all under `app-source/app/src/main/java/com/androidharness/app/`):**
  - **Chat UI:** `core/` (`ChatExperience.kt`, `ChatActivityPresentation.kt`, rich responses in `core/response/`), `ui/`
  - **Terminal/PTY:** `terminal/` — own emulator: `Pty.kt`, `TerminalEmulator.kt`, `TerminalSession.kt`, `InteractiveTerminalManager.kt`, `KeyEncoder.kt`
  - **Agent runners:** `agent/`, `router/`, `plugins/`, `skills/`, `workspace/`, `tools/`
  - **LLM providers:** `llm/` (`FreeLlmProvider.kt`, debug/), `chatgpt/` (ChatGPT account protocol provider), `config/`
  - **Hermes:** `hermes/` — `HermesManager.kt`, `HermesBridgeProvider.kt`; Hermes payload in `assets/hermes/`
  - **Voice:** `data/audio/` — TTS/STT across providers: `TtsController.kt`, `VoiceGateway.kt`, Deepgram, Edge TTS, ElevenLabs, Groq (TTS+Whisper), OpenAI audio clients
  - **Self-update:** `data/update/` — `UpdateManager.kt`, `ForegroundUpdateChecks.kt`, `UpdateInstallPolicy.kt` (updates served from the Rin-Companion repo)
  - **More:** `browser/`, `automation/`, `agentaccess/`, `telegram/`, `github/`, `reminders/`, `assistant/`, `artifacts/`, `repomap/`
- **Not copied (still in `~/workspace/rin_merge/`):** `builds/` (1.7 GB of release APKs), `apk482/`, the many intermediate base snapshots (`base*`, only needed for archaeology), `hermes482/` (Hermes source staging zips), recording frames and art folders.

## 3. Mobile-Harness — `sources/mobile-harness/` (58 MB)

- **Origin:** local copy `~/workspace/repos/user-mobile-harness/` — the user's fork `radhesolanki319-pixel/Mobile-Harness` of upstream `techjarves/Mobile-Harness`; HEAD `70897ea` "v32: Hermes warm + streaming". (Pristine upstream clones also exist locally at `~/workspace/repos/Mobile-Harness` and `Mobile-Harness-upstream` — not copied, the user's fork is the study target.)
- **Stack:** Kotlin Android app, package `com.jarves.mh`; native C helpers; F-Droid/fastlane metadata present.
- **Layout:** `app/src/main/java/com/jarves/mh/` with packages `ui/`, `runtime/`, `genui/`, `network/`, `data/`, `model/`, `backup/`, `update/`; `app/src/main/cpp/`; `assets/`, `docs/`, `scripts/`, `third_party/`, `mobile-harness-update.json`
- **Key systems:**
  - **Agent runners (the heart of this codebase):** `runtime/` — `ClaudeRuntimeBridge.kt`, `AntigravityRuntimeBridge.kt`, `HermesRuntimeBridge.kt`, `HermesWarmServer.kt` + `HermesWarmTransport.kt` (always-on warm Hermes), `RuntimeExecutionService.kt`, `AgentDriver.kt`, `LocalFormatGateway.kt`, `OpenRouterRoutingGateway.kt`
  - **Terminal/process:** native spawn layer — `cpp/pocket_spawn.c`, `pocket_launcher.c`, `executable_carrier.c`, `runtime/NativeSpawnProcess.kt`
  - **Bootstrap/installer:** `runtime/RuntimeInstaller.kt`, `RuntimeSetupService.kt`, `RootfsRepair.kt`, `HermesInstallSupport.kt`, `AndroidBuildSupport.kt`, `AndroidProjectTemplateGenerator.kt` (can scaffold + build Android projects on-device)
  - **Chat UI + GenUI:** `ui/`, `genui/` (generative UI experiments — see also `~/workspace/harness_genui/`, 8.3 MB of reports/mockups/tests for this line of work, not copied)
  - **Self-update:** `update/AppUpdater.kt`, `update/GitHubReleaseUpdater.kt`, `mobile-harness-update.json`
  - **Backup:** `backup/` package

## 4. AndroidHarness — `sources/android-harness/` (58 MB)

- **Origin:** fresh clone of the original public repo `Sanuu7/AndroidHarness` (creator Sanuu7), `--depth 1`, cloned 2026-12-07. The user's own copies also exist locally (`~/workspace/repos/androidharness-mine` = his modified tree, `androidharness-full` = full copy of upstream Release 4.0) and on GitHub as `radhesolanki319-pixel/AndroidHarness` — not copied; the upstream clone is the clean reference, and §2 (Rin) already contains the user's evolved version of this same base.
- **Stack:** Kotlin Android app, package `com.androidharness.app`, Gradle KTS, AIDL — the base that Rin was merged onto.
- **Layout:** `app/src/main/java/com/androidharness/app/` with the same package map as Rin minus the Rin additions; `app/src/main/assets/` (`skills/` with 24 built-in skills, `richtext/`, `editor-tools/`, `learn/`, `net/`)
- **Key systems:** `terminal/` (PTY + emulator), `agent/`, `router/`, `llm/`, `chatgpt/`, `browser/`, `automation/`, `telegram/`, `github/`, `plugins/`, `skills/`, `data/update/` (self-update), `ui/` + `core/` (chat)
- **Note:** `~/workspace/ah_release/` holds only `app-release.apk` (a built release, no source) — nothing to copy from there.

---

## Common patterns across all four

1. **Same skeleton, four skins:** every one is an Android app that puts a Linux/Termux-style runtime on the phone and runs real CLI agents (Claude Code, Antigravity/Gemini, Hermes) inside it. Rin and AndroidHarness are literally the same base; Jenna (AntiGem) and Mobile-Harness are independent implementations of the same idea.
2. **Chat-first UI over a local agent backend:** chat screen in Kotlin/Compose-style UI; the "brain" is a local process (Hermes gateway on `127.0.0.1:8642` in Jenna/Rin, warm-server bridges in Mobile-Harness), reached over localhost HTTP.
3. **Own terminal:** PTY + terminal emulator implemented in-app (`terminal/` packages in AH/Rin; native `pocket_spawn` in Mobile-Harness; Termux-derived environment in Jenna).
4. **Provider freedom pattern:** OpenAI-compatible provider layer (`llm/` packages, routing gateways) — any endpoint/key can be plugged in; FreeLLMAPI is just the user's current default.
5. **Skills as files:** markdown skill folders shipped in assets and seeded into the agent's home (24 in stock AndroidHarness → 3,786 in Rin; zipped skill pack in Jenna).
6. **Self-update from GitHub Releases:** all four check a GitHub repo/release feed and install the new APK in-app (`data/update/`, `update/`, Jenna's update mini-app + conf).
7. **Bootstrap is a product feature:** first-run installers (rootfs repair, runtime installer, his
...[truncated 2057 chars]