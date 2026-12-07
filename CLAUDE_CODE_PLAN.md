# Claude Code ka Plan — Android Hermes Agent

_Claude Code (FreeLLM par claude-sonnet-4.5) ne banaya, 2026-12-08. Muse ne jaanch karke rakha hai — usne file khud nahi likhi thi, plan uske jawab me aaya tha, wahi yaha sambhal kar rakha hai._

---

## **CLAUDE_CODE_PLAN.md**
**Hermes Native Android Rebuild Plan**
*Phase 0-2 Complete → Kotlin Architecture & Implementation Roadmap*

---

### **Phase 3: Kotlin Architecture Design**
#### **1. Core Components Mapping**
| **Python Component**       | **Kotlin Equivalent**                     | **Key Files/Modules**                          | **Notes**                                                                                     |
|----------------------------|------------------------------------------|------------------------------------------------|---------------------------------------------------------------------------------------------|
| `agent/` (turn loop)       | `HermesAgent.kt` + `TurnLoop.kt`        | `src/main/java/com/hermes/agent/`            | Kotlin coroutines replace Python async; `AIAgent` → `HermesAgent` facade.                  |
| `hermes_core/`             | `HermesCore.kt` + `SessionDB.kt`        | `src/main/java/com/hermes/core/`             | SQLite Room → WAL mode + FTS5 search.                                                      |
| `gateway/platforms/api_server.py` | `HermesApiServer.kt` (Ktor) | `src/main/java/com/hermes/gateway/`          | OpenAI-compatible HTTP server on port 8642.                                                |
| `providers/`               | `ModelProvider.kt` + `OpenAIClient.kt`  | `src/main/java/com/hermes/providers/`         | OkHttp + kotlinx-serialization for OpenAI-compatible API.                                    |
| `tools/android_tools.py`   | `AndroidHardwareTools.kt`               | `src/main/java/com/hermes/tools/`            | Direct Android API calls (torch, battery, clipboard, etc.).                                  |
| `skills/`                  | `SkillManager.kt` + `Skill.kt`          | `src/main/java/com/hermes/skills/`           | Markdown → Kotlin parser; skills stored in `assets/skills/`.                               |
| `hermes_state.py`          | `SessionManager.kt`                     | `src/main/java/com/hermes/persistence/`      | Room database for sessions/memory.                                                           |
| `persona_config.py`        | `PersonaManager.kt`                     | `src/main/java/com/hermes/persona/`          | Configurable persona (JARVIS/Boss) + SOUL.md.                                              |
| `tools/registry.py`        | `ToolRegistry.kt`                       | `src/main/java/com/hermes/tools/`            | Tool dispatch via OkHttp + kotlinx-serialization.                                           |
| `model_tools.py`           | `ModelTools.kt`                          | `src/main/java/com/hermes/tools/`            | Tool orchestration + `handle_function_call()`.                                               |

---

#### **2. Key Architectural Decisions**
##### **A. HTTP Server (Replacing aiohttp)**
- **Solution**: Use **Ktor** (Kotlin coroutines + HTTP server).
  - Endpoints:
    - `/v1/chat/completions` (OpenAI-compatible)
    - `/v1/models` (list supported models)
    - `/health` (liveness probe)
  - **Port**: `8642` (default, matches Python version).
  - **Authentication**: `API_SERVER_KEY` (configurable in `config.yaml`).

##### **B. Database (Replacing SQLite WAL)**
- **Solution**: **Room Database** (SQLite + coroutines).
  - Tables:
    - `sessions` (session metadata + `system_prompt_hash`)
    - `messages` (conversation history)
    - `system_prompts` (deduplicated prompts via SHA-256).
  - **FTS5 Search**: Room supports FTS5 via `FTS5` extension (or custom SQL).

##### **C. Model Providers (Replacing OpenAI SDK)**
- **Solution**: **OkHttp + kotlinx-serialization**.
  - Supports:
    - OpenAI-compatible endpoints (FreeLLMAPI, custom, etc.).
    - JWT/OAuth via Android `Keystore`.
  - **Example**:
    ```kotlin
    // OpenAIClient.kt
    suspend fun chatCompletion(
        model: String,
        messages: List<Message>,
        tools: List<Tool>?
    ): ChatCompletionResponse {
        val request = ChatCompletionRequest(
            model = model,
            messages = messages,
            tools = tools
        )
        return okHttpClient.post(
            "$baseUrl/v1/chat/completions",
            request.toJson()
        ).bodyAs<ChatCompletionResponse>()
    }
    ```

##### **D. Tools (Replacing Python Subprocesses)**
| **Python Tool**            | **Kotlin Equivalent**                     | **Implementation**                              |
|----------------------------|------------------------------------------|------------------------------------------------|
| `android_torch`            | `TorchTool.kt`                          | `PowerManager` API.                            |
| `android_battery`          | `BatteryTool.kt`                        | `BatteryManager`.                              |
| `clipboard`                | `ClipboardTool.kt`                      | `android.content.ClipboardManager`.            |
| `terminal`                 | `TerminalEmulator.kt`                   | Android `TextView` + `InputConnection`.        |
| `file`                     | `FileTool.kt`                           | `File` API + `ContentResolver`.                |
| `skills`                   | `SkillExecutor.kt`                      | Markdown → Kotlin parser + `AssetManager`.    |

##### **E. Skills System**
- **Storage**: Skills stored in `assets/skills/` (Markdown files).
- **Execution**:
  1. Parse Markdown → Kotlin `Skill` object.
  2. Register with `ToolRegistry`.
  3. Execute via `handle_function_call()` (same logic as Python).

##### **F. Session Management**
- **State**:
  - `SessionDB` (Room) stores:
    - `session_id` (UUID)
    - `system_prompt_hash` (SHA-256)
    - `messages` (conversation history)
  - **Example**:
    ```kotlin
    // SessionManager.kt
    suspend fun createSession(
        systemPrompt: String,
        parentSessionId: String? = null
    ): String {
        val promptHash = hashSystemPrompt(systemPrompt)
        return db.sessionDao().insert(
            Session(
                id = UUID.randomUUID().toString(),
                systemPromptHash = promptHash,
                parentSessionId = parentSessionId
            )
        )
    }
    ```

##### **G. Persona & Memory**
- **Persona**:
  - Load from `SOUL.md` (assets) or `config.yaml`.
  - Example:
    ```kotlin
    // PersonaManager.kt
    fun loadPersona(): Persona {
        val soulFile = assetManager.open("SOUL.md").bufferedReader().readText()
        return Persona.fromMarkdown(soulFile)
    }
    ```
- **Memory**:
  - SQLite `memory` table (Room) for persistent memory.
  - **Example**:
    ```kotlin
    // MemoryTool.kt
    suspend fun saveMemory(key: String, value: String) {
        db.memoryDao().insert(Memory(key = key, value = value))
    }
    ```

---

### **Phase 4: Implementation Roadmap**
#### **Step 1: Setup Kotlin Project**
1. **Gradle Setup**:
   - Add dependencies:
     ```gradle
     // build.gradle.kts
     dependencies {
         implementation("io.ktor:ktor-server-core:2.3.7")
         implementation("io.ktor:ktor-server-netty:2.3.7")
         implementation("androidx.room:room-runtime:2.6.1")
         implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
         implementation("io.ktor:ktor-client-okhttp:2.3.7")
         implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.2")
         implementation("androidx.core:core-ktx:1.12.0")
     }
     ```
   - Enable Kotlin serialization:
     ```gradle
     plugins {
         id("org.jetbrains.kotlin.plugin.serialization") version "1.9.20"
     }
     ```

2. **Project Structure**:
   ```
   app/
   ├── src/main/java/com/hermes/
   │   ├── agent/          # Turn loop + AIAgent
   │   ├── core/           # HermesCore + SessionDB
   │   ├── gateway/        # Ktor API server
   │   ├── providers/      # Model clients
   │   ├── tools/          # Tool implementations
   │   ├── skills/         # Skill parser + executor
   │   ├── persistence/    # Room DB
   │   ├── persona/        # Persona manager
   │   └── HermesApp.kt   # Main entry point
   ├── src/main/assets/    # SOUL.md, skills/
   └── build.gradle.kts
   ```

---

#### **Step 2: Implement Core Components**
| **Component**               | **Files to Implement**                          | **Dependencies**                          |
|-----------------------------|------------------------------------------------|-------------------------------------------|
| **API Server**              | `HermesApiServer.kt`                           | Ktor, OkHttp                              |
| **Agent Loop**              | `HermesAgent.kt`, `TurnLoop.kt`               | Coroutines, Room                          |
| **Model Providers**         | `OpenAIClient.kt`, `ModelProvider.kt`        | OkHttp, kotlinx-serialization            |
| **Tools**                   | `AndroidHardwareTools.kt`, `FileTool.kt`      | Android APIs, OkHttp                      |
| **Skills**                  | `SkillManager.kt`, `Skill.kt`                 | AssetManager, Markdown parser             |
| **Session DB**              | `SessionDB.kt`, `SessionDao.kt`               | Room                                      |
| **Persona**                 | `PersonaManager.kt`                           | AssetManager                             |

---

#### **Step 3: Hardest Problems & Solutions**
| **Problem**                          | **Solution**                                                                                     | **Files Involved**                          |
|--------------------------------------|-------------------------------------------------------------------------------------------------|---------------------------------------------|
| **aiohttp → Ktor Migration**         | Rewrite `api_server.py` as Ktor routes. Use `call.respond()` for OpenAI-compatible responses.   | `HermesApiServer.kt`                        |
| **SQLite WAL + FTS5**               | Room Database with `WAL` mode + custom FTS5 queries.                                           | `SessionDB.kt`, `SessionDao.kt`            |
| **Android Hardware Tools**           | Replace Termux-API calls with Android `PowerManager`, `BatteryManager`, etc.                   | `AndroidHardwareTools.kt`                  |
| **Skills Markdown Parser**          | Use `Markwon` (Android Markdown) + custom Kotlin parser for `agentskills.io` format.           | `SkillManager.kt`                          |
| **OpenAI-Compatible Client**        | OkHttp + kotlinx-serialization for JSON. Handle streaming responses.                             | `OpenAIClient.kt`                          |
| **Session Persistence**             | Room Database with `@Entity`/`@Dao` for `sessions`/`messages`.                                  | `SessionManager.kt`                        |
| **Tool Dispatch**                    | Replace `model_tools.py` with Kotlin `ToolRegistry` + `handle_function_call()`.                 | `ToolRegistry.kt`, `ModelTools.kt`         |
| **Zero-Daemon Guard**               | Use Android `WorkManager` for background tasks (replace Python `cron/`).                         | `BackgroundScheduler.kt`                   |

---

#### **Step 4: Testing Strategy**
1. **Unit Tests**:
   - Mock Ktor server for API tests.
   - Test Room DB with `@Database` + `InMemoryDatabase`.
   - Test tools in isolation (e.g., `TorchTool` with `PowerManager` mock).

2. **Integration Tests**:
   - Test full turn loop with mock model responses.
   - Test skills execution with sample Markdown files.

3. **E2E Tests**:
   - **Case Study 1**: Chat round-trip via `8642` (Jenna → Kotlin → Jenna).
   - **Case Study 2**: Android tools (torch, battery) work without Termux.
   - **Case Study 3**: Skills execute from `assets/skills/`.

4. **Tools**:
   - **Robolectric**: For Android API tests.
   - **Ktor Testing**: For HTTP server tests.
   - **Truth**: For assertion clarity.

---

#### **Step 5: Risks & Mitigations**
| **Risk**                              | **Mitigation**                                                                                   |
|---------------------------------------|-------------------------------------------------------------------------------------------------|
| **Ktor Performance**                  | Benchmark against aiohttp. Use Netty as Ktor's default server.                                  |
| **Room DB Corruption**                | Enable WAL mode + test with `InMemoryDatabase`.                                                 |
| **Android Permissions**               | Declare all permissions in `AndroidManifest.xml` (e.g., `CAMERA`, `FLASHLIGHT`).               |
| **Skills Parsing Errors**            | Validate Markdown against `agentskills.io` spec. Add schema validation.                           |
| **OpenAI API Rate Limits**            | Implement retry logic with exponential backoff in `OpenAIClient.kt`.                              |
| **Background Tasks**                  | Use `WorkManager` for reliable scheduling (replace Python `cron/`).                             |
| **Memory Leaks**                     | Profile with Android Profiler. Use coroutines for async operations.                              |

---

#### **Step 6: Drop from Python Version**
| **Python Component**       | **Reason for Dropping**                                                                         |
|----------------------------|-------------------------------------------------------------------------------------------------|
| `pm/` (package manager)    | Android uses Gradle. No need for `uv`/`lockfile`.                                             |
| `tui_gateway/`            | Replaced by Android `Activity` + `View`.                                                       |
| `web/` (dashboard)        | Native Android UI replaces web dashboard.                                                       |
| `ui-tui/`                 | Replaced by Jetpack Compose or XML-based UI.                                                   |
| `apps/desktop/`           | Not needed for mobile.                                                                          |
| `native/fts5_cjk/`        | Android SQLite supports FTS5 natively.                                                         |
| `plugins/` (most)         | Start with core; add plugins later via feature flags.                                          |
| `cron/` (Python version)  | Replaced by `WorkManager`/`AlarmManager`.                                                     |
| `nemo-relay`              | Replaced by Android lifecycle + coroutines.                                                     |
| `uvloop`                  | Replaced by Kotlin coroutines.                                                                |

---

### **Phase 5: Testing & Validation**
1. **Local Testing**:
   - Run Kotlin app on emulator/device.
   - Test API server with `curl`:
     ```bash
     curl -X POST http://localhost:8642/v1/chat/completions \
       -H "Authorization: Bearer $API_SERVER_KEY" \
       -H "Content-Type: application/json" \
       -d '{"model": "qwen3-235b", "messages": [{"role": "user", "content": "Hello"}]}'
     ```

2. **Jenna Integration**:
   - Point Jenna's Hermes bridge to Kotlin app's `8642`.
   - Verify chat round-trip works.

3. **Android Tools**:
   - Test torch, battery, clipboard tools via UI buttons.

4. **Skills**:
   - Load sample skills from `assets/skills/` and verify execution.

5. **Memory**:
   - Test session persistence across app restarts.

---

### **Phase 6: Final Deliverables**
1. **Code**:
   - Kotlin source in `~/workspace/own-app-lab/hermes-native/`.
   - Gradle project with dependencies.

2. **APK**:
   - Signed APK for testing on Android devices.

3. **Documentation**:
   - `HERMES_NATIVE_ARCHITECTURE.md`: Kotlin component map.
   - `HERMES_TEST_REPORT.md`: Test results + findings.

4. **Comparison**:
   - `HERMES_MIGRATION_COMPARISON.md`: Python → Kotlin mapping.

---

### **10-Line Summary**
1. **Kotlin Architecture**: Ktor server (8642), Room DB (WAL+FTS5), OkHttp + kotlinx-serialization for models.
2. **Core Components**: `HermesAgent` (turn loop), `HermesApiServer` (gateway), `ToolRegistry` (dispatch).
3. **Android Tools**: Replace Termux-API with `PowerManager`, `BatteryManager`, etc.
4. **Skills**: Markdown → Kotlin parser; stored in `assets/skills/`.
5. **Session DB**: Room for `sessions`/`messages` with SHA-256 prompt hashing.
6. **Persona**: Load from `SOUL.md` or `config.yaml`.
7. **Testing**: Robolectric (Android), Ktor Testing (HTTP), Room Testing (DB).
8. **Drops**: `pm/`, `tui_gateway/`, `web/`, `plugins/` (most), `cron/` (Python).
9. **Risks**: Ktor performance, Room corruption, permissions → mitigated via benchmarks, WAL, and `AndroidManifest.xml`.
10. **Validation**: Jenna integration, Android tools, skills execution, memory persistence.

---
**Next Steps**:
1. Implement `HermesApiServer.kt` (Ktor).
2. Set up Room Database (`SessionDB.kt`).
3. Rewrite `android_tools.py` as `AndroidHardwareTools.kt`.
4. Test chat round-trip via `8642`.
