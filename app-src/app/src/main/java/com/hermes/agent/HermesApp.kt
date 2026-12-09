package com.hermes.agent

import android.app.Application
import com.hermes.agent.agent.AuxiliaryModels
import com.hermes.agent.agent.BackgroundReview
import com.hermes.agent.agent.GoalBackgrounds
import com.hermes.agent.agent.GoalJudge
import com.hermes.agent.agent.GoalService
import com.hermes.agent.agent.GoalStore
import com.hermes.agent.agent.HermesAgent
import com.hermes.agent.agent.ShellGateRunner
import com.hermes.agent.agent.LearningGraph
import com.hermes.agent.agent.LearningMutations
import com.hermes.agent.agent.MicroCompaction
import com.hermes.agent.agent.MiddlewareRegistry
import com.hermes.agent.agent.SubagentLifecycle
import com.hermes.agent.agent.Tier2Compressor
import com.hermes.agent.core.SessionDB
import com.hermes.agent.core.SessionManager
import com.hermes.agent.core.SessionSearchTool
import com.hermes.agent.gateway.HermesApiServer
import com.hermes.agent.gateway.ServerKeyStore
import com.hermes.agent.memory.MemoryManager
import com.hermes.agent.memory.MemoryProviderInit
import com.hermes.agent.memory.MemoryProviderRegistry
import com.hermes.agent.memory.MemoryQueryRewriter
import com.hermes.agent.memory.MemoryStore
import com.hermes.agent.memory.MemoryTool
import com.hermes.agent.memory.byterover.BrvCurateTool
import com.hermes.agent.memory.byterover.BrvQueryTool
import com.hermes.agent.memory.byterover.BrvStatusTool
import com.hermes.agent.memory.byterover.ByteRoverPlugin
import com.hermes.agent.memory.byterover.ByteRoverMemoryProvider
import com.hermes.agent.memory.holographic.FactFeedbackTool
import com.hermes.agent.memory.holographic.FactStoreTool
import com.hermes.agent.memory.holographic.HolographicMemoryPlugin
import com.hermes.agent.memory.holographic.HolographicMemoryProvider
import com.hermes.agent.memory.retaindb.RetainDbContextTool
import com.hermes.agent.memory.retaindb.RetainDbDeleteFileTool
import com.hermes.agent.memory.retaindb.RetainDbForgetTool
import com.hermes.agent.memory.retaindb.RetainDbIngestFileTool
import com.hermes.agent.memory.retaindb.RetainDbListFilesTool
import com.hermes.agent.memory.retaindb.RetainDbMemoryProvider
import com.hermes.agent.memory.retaindb.RetainDbPlugin
import com.hermes.agent.memory.retaindb.RetainDbProfileTool
import com.hermes.agent.memory.retaindb.RetainDbReadFileTool
import com.hermes.agent.memory.retaindb.RetainDbRememberTool
import com.hermes.agent.memory.retaindb.RetainDbSearchTool
import com.hermes.agent.memory.retaindb.RetainDbUploadFileTool
import com.hermes.agent.persona.PersonaManager
import com.hermes.agent.plugins.PluginRegistry
import com.hermes.agent.plugins.PluginsListTool
import com.hermes.agent.plugins.bundledPluginManifests
import com.hermes.agent.providers.CredentialPool
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.skills.SkillManager
import com.hermes.agent.skills.SkillTool
import com.hermes.agent.skills.SkillUsageStore
import com.hermes.agent.skills.SkillsListTool
import com.hermes.agent.cron.CronJobTool
import com.hermes.agent.cron.CronRunner
import com.hermes.agent.cron.CronScheduler
import com.hermes.agent.cron.CronStore
import com.hermes.agent.tools.AndroidCameraTool
import com.hermes.agent.tools.AndroidMediaTool
import com.hermes.agent.tools.AndroidTools
import com.hermes.agent.tools.AndroidTools2
import com.hermes.agent.tools.ApprovalGate
import com.hermes.agent.tools.ClarifyStore
import com.hermes.agent.tools.ClarifyTool
import com.hermes.agent.tools.DelegateTaskTool
import com.hermes.agent.tools.DiskCleanupTool
import com.hermes.agent.tools.ExecuteCodeTool
import com.hermes.agent.tools.FileSandbox
import com.hermes.agent.tools.FileTools
import com.hermes.agent.tools.FreellmQueryTool
import com.hermes.agent.tools.InterruptBus
import com.hermes.agent.tools.KanbanShowTool
import com.hermes.agent.tools.ProcessManageTool
import com.hermes.agent.tools.ProcessRegistry
import com.hermes.agent.tools.TerminalTool
import com.hermes.agent.tools.TextToSpeechTool
import com.hermes.agent.tools.TodoTool
import com.hermes.agent.tools.ToolRegistry
import com.hermes.agent.tools.TranscribeAudioTool
import com.hermes.agent.tools.VideoAnalyzeTool
import com.hermes.agent.tools.VideoGenerateTool
import com.hermes.agent.tools.XaiVideoEditTool
import com.hermes.agent.tools.XaiVideoExtendTool
import com.hermes.agent.tools.VisionTool
import com.hermes.agent.tools.ImageGenerateTool
import com.hermes.agent.tools.WebExtractTool
import com.hermes.agent.tools.WebSearchTool
import com.hermes.agent.tools.SkillManageTool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * App ki neev — poori app me ek hi SessionDB aur ek hi API server.
 *
 * Naam/package badalna ho toh sirf app/build.gradle.kts ke namespace +
 * applicationId aur har Kotlin file ki pehli `package` line badalni hai;
 * yaha kuch hardcode nahi hai.
 */
class HermesApp : Application() {

    /** Chhota saaf SessionDB (FINAL_PLAN §3c) — Kadam 1 ki neev. */
    val sessionDb: SessionDB by lazy { SessionDB.create(this) }

    /** Server ki key — Android Keystore me (FINAL_PLAN §3b, Kadam 1). */
    val serverKeyStore: ServerKeyStore by lazy { ServerKeyStore(this) }

    /** Provider API keys — Android Keystore me (FINAL_PLAN §3b, Kadam 2). */
    val providerKeyStore: ProviderKeyStore by lazy { ProviderKeyStore(this) }

    /** Provider/model/baseUrl ka chunav — koi default nahi (Kadam 2). */
    val providerConfigStore: ProviderConfigStore by lazy { ProviderConfigStore(this) }

    /** §1 credential pool — kai keys ka chunav/rotation/cooldown.
     * Keys `providerKeyStore` me hi rehti hain; pool sirf chunav
     * karta hai. Ek key par vyavhaar purana hi rehta hai. */
    val credentialPool: CredentialPool by lazy { CredentialPool(providerKeyStore, this) }

    /** OpenAI-compatible client — provider calls ke liye (Kadam 2). */
    val openAiClient: OpenAiClient by lazy { OpenAiClient() }

    /** File tools ka sandbox root — app ke private agent-files folder. */
    val fileToolsRoot: File by lazy { File(filesDir, FileSandbox.DIR_NAME) }

    /** Khatarnak kaam se pehle anumati — Kadam 5 (default: yolo band). */
    val approvalGate: ApprovalGate by lazy { ApprovalGate() }

    /** Chal rahe turn ko beech me rokna — Kadam 5. */
    val interruptBus: InterruptBus by lazy { InterruptBus() }

    /**
     * Pending clarify sawalo ka store — PARITY_LIST §6a. `clarify`
     * tool yaha sawal daal kar intezaar karta hai; API server ke
     * `/v1/clarify/...` raaste yahi padhte/jawab dete hain. Chat
     * screen ka dialog (WAITING_UI) bhi aage yahi padhega.
     */
    val clarifyStore: ClarifyStore by lazy { ClarifyStore() }

    /** Background terminal processes ka hisaab — PARITY_LIST §6a. */
    val processRegistry: ProcessRegistry by lazy { ProcessRegistry(this, appScope) }

    /**
     * Subagent lifecycle registry — PARITY_LIST §1: `delegate_task`
     * ke saare children (handle/state/natija) yahi darj hote hain;
     * process-local hai, asal in-process registry jaisa.
     */
    val subagentLifecycle: SubagentLifecycle by lazy { SubagentLifecycle() }

    /** App bhar ke background kaam (jaise cronjob `run`) ke liye scope. */
    val appScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    /**
     * Plugin registry — PARITY_LIST §12 (plugin loader ka Android
     * roop): bundled plugin-roop hisso ke manifests darj hain
     * (3 model-provider plugins + image_gen + web/ddgs backends).
     * Load ka nishan `toolRegistry` bante samay lagta hai (neeche);
     * `plugins_list` tool yahi ledger padhta hai.
     */
    val pluginRegistry: PluginRegistry by lazy {
        PluginRegistry().also { registry ->
            for (manifest in bundledPluginManifests()) {
                registry.registerManifest(manifest)
            }
            // §3 holographic memory plugin — asal register(ctx)
            // wala roop: load par iska register(ctx) provider ko
            // memoryProviderRegistry me darj karega. Config
            // ProviderConfigStore se aati hai (asal config.yaml
            // ke plugins.hermes-memory-store hisse ka roop).
            registry.register(
                HolographicMemoryPlugin(
                    configLoader = { providerConfigStore.getHolographicConfig() },
                    configSaver = { values -> providerConfigStore.saveHolographicConfig(values) }
                )
            )
            // §3 byterover memory plugin — asal register(ctx)
            // wala roop. Config ProviderConfigStore ke
            // memory.byterover hisse se; cloud sync ki chaabi
            // ProviderKeyStore ke encrypted hisse me
            // "byterover" id se (asal BRV_API_KEY secret scope
            // ka roop — user ki rakhi hui, kabhi hardcoded
            // nahi). Uplabdhata asal ki tarah brv CLI par hai.
            registry.register(
                ByteRoverPlugin(
                    configLoader = { providerConfigStore.getByteRoverConfig() },
                    configSaver = { values -> providerConfigStore.saveByteRoverConfig(values) },
                    apiKeyLoader = { providerKeyStore.getApiKey(BYTEROVER_KEY_STORE_ID) },
                    apiKeySaver = { key ->
                        if (key.isNullOrBlank()) {
                            providerKeyStore.clearApiKey(BYTEROVER_KEY_STORE_ID)
                        } else {
                            providerKeyStore.setApiKey(BYTEROVER_KEY_STORE_ID, key)
                        }
                    },
                    homeDir = filesDir
                )
            )
            // §3 retaindb memory plugin — asal register(ctx)
            // wala roop. Config ProviderConfigStore ke
            // memory.retaindb hisse se (base_url/project);
            // API key ProviderKeyStore ke encrypted hisse me
            // "retaindb" id se (asal RETAINDB_API_KEY scoped
            // secret ka roop — user ki rakhi hui, kabhi
            // hardcoded nahi). Uplabdhata asal ki tarah sirf
            // key ke hone par hai. SOUL seed ke liye asal
            // SOUL.md file pehle dekhi jati hai; Android par
            // SOUL text PersonaManager me rehta hai, isliye
            // soulTextLoader wahi deta hai.
            registry.register(
                RetainDbPlugin(
                    configLoader = { providerConfigStore.getRetainDbConfig() },
                    configSaver = { values -> providerConfigStore.saveRetainDbConfig(values) },
                    apiKeyLoader = { providerKeyStore.getApiKey(RETAINDB_KEY_STORE_ID) },
                    apiKeySaver = { key ->
                        if (key.isNullOrBlank()) {
                            providerKeyStore.clearApiKey(RETAINDB_KEY_STORE_ID)
                        } else {
                            providerKeyStore.setApiKey(RETAINDB_KEY_STORE_ID, key)
                        }
                    },
                    soulTextLoader = { personaManager.load().soulText }
                )
            )
        }
    }

    /**
     * §3 memory providers ka registry — plugins apne providers
     * `ctx.registerMemoryProvider(...)` se yahi darj karte hain
     * (plugin load toolRegistry bante samay hota hai); manager
     * config ke chune naam se yahi se resolve karta hai.
     */
    val memoryProviderRegistry: MemoryProviderRegistry by lazy { MemoryProviderRegistry() }

    /**
     * §1 LLM execution middleware — asal `hermes_cli/middleware.py`
     * ki parat ka registry (chaar kismein: llm/tool request +
     * execution). App-bhar me ek hi registry hai — agent, child
     * agents aur tool dispatch sab wahi dekhte hain (asal me
     * PluginManager process-global hota hai). Kuch darj na ho
     * toh har call pehle ki tarah seedha chalta hai; plugin taraf
     * ka `ctx.register_middleware` §12 plugin kaam ke saath is
     * par darj karega.
     */
    val middlewareRegistry: MiddlewareRegistry by lazy { MiddlewareRegistry() }

    /**
     * Tool registry — Kadam 5: `memory` (Kadam 4) + file tools +
     * Android ke 6 tools (torch/battery/clipboard/vibrate/camera/media)
     * + Kadam 5 follow-up ke baaki 8 (notification/toast/tts/wifi/
     * telephony/system_status/volume + freellm_ai_query) — kul 20 tools.
     * Display tool NAHI hai (FINAL_PLAN §3d).
     * Kadam 6: `skill_view` bhi — skills toolset API server ko dikhta hai.
     * PARITY_LIST §6a: `skills_list` + `session_search` +
     * `cronjob_manage` bhi — kul 23 tools.
     * PARITY_LIST §6a (terminal): `terminal` + `process_manage` bhi —
     * kul 25 tools.
     * PARITY_LIST §6a (web): `web_search` + `web_extract` bhi
     * (keyless DuckDuckGo rasta) — kul 27 tools.
     * PARITY_LIST §6a (todo): `todo_list` bhi (in-memory, revisioned,
     * compression ke baad dobara inject) — kul 28 tools.
     * PARITY_LIST §6a (vision/image): `vision_analyze` (tasveer
     * dekhna, chune hue provider/model se) + `image_generate`
     * (text-to-image, chune hue provider ke images endpoint se) —
     * kul 30 tools. Edit/reference wali image abhi nahi (§12 baad me).
     * PARITY_LIST §12 (plugins): `plugins_list` bhi — plugin
     * registry (loader ka Android roop) ki soochi; kul 31 tools.
     * PARITY_LIST §6a (clarify): `clarify` bhi — agent beech me
     * user se sawal poochhe (pending store + API raaste; chat
     * dialog WAITING_UI); kul 32 tools.
     * PARITY_LIST §6a (code/voice): `execute_code` bhi (shell-script
     * roop — Python/RPC nahi) + `text_to_speech` bhi (phone ka
     * built-in TTS engine, WAV file) + `transcribe_audio` bhi
     * (cloud rasta — local whisper nahi); kul 35 tools.
     * PARITY_LIST §12 (disk-cleanup): `disk_cleanup` bhi — storage
     * status + sirf app ke cache/temp ki safai; kul 36 tools.
     * PARITY_LIST §6a (video): `video_analyze` bhi — video dekh kar
     * uske baare me batana (chune hue video-capable model se);
     * kul 37 tools.
     * PARITY_LIST §6a (video_gen): `video_generate` bhi (text-to-video,
     * chune hue provider ke OpenAI-compatible /videos route se —
     * job + polling, taiyaar video agent-files/videos me) +
     * `xai_video_edit`/`xai_video_extend` bhi (sirf xAI chuna ho
     * toh dikhte hain); kul 40 tools.
     * PARITY_LIST §6a (kanban): `kanban_show` bhi (stub) — kul 41 tools.
     * PARITY_LIST §1 (delegation): `delegate_task` bhi — agent apne
     * chhote agents bana kar kaam baante (child ka alag session,
     * chhaanta hua registry, parent ko sirf summary); kul 42 tools.
     */
    val toolRegistry: ToolRegistry by lazy {
        ToolRegistry(
            approvalGate = approvalGate,
            fileRoot = fileToolsRoot,
            middlewareRegistry = middlewareRegistry
        ).also { registry ->
            registry.register(MemoryTool(memoryManager))
            // §3 holographic: fact_store + fact_feedback — sirf
            // tab dikhte hain jab holographic provider chuna ho
            // (isAvailable wahi jaanchta hai; asal provider-tool
            // injection ka roop).
            registry.register(FactStoreTool { activeHolographicProvider() })
            registry.register(FactFeedbackTool { activeHolographicProvider() })
            // §3 byterover: brv_query + brv_curate + brv_status —
            // sirf tab dikhte hain jab byterover provider chuna
            // aur uplabdh (brv CLI maujood) ho (isAvailable wahi
            // jaanchta hai; asal provider-tool injection ka roop).
            registry.register(BrvQueryTool { activeByteRoverProvider() })
            registry.register(BrvCurateTool { activeByteRoverProvider() })
            registry.register(BrvStatusTool { activeByteRoverProvider() })
            // §3 retaindb: 10 tools (profile/search/context/
            // remember/forget + file store ke 5) — sirf tab
            // dikhte hain jab retaindb provider chuna aur
            // uplabdh (API key rakhi) ho (isAvailable wahi
            // jaanchta hai; asal provider-tool injection ka
            // roop).
            registry.register(RetainDbProfileTool { activeRetainDbProvider() })
            registry.register(RetainDbSearchTool { activeRetainDbProvider() })
            registry.register(RetainDbContextTool { activeRetainDbProvider() })
            registry.register(RetainDbRememberTool { activeRetainDbProvider() })
            registry.register(RetainDbForgetTool { activeRetainDbProvider() })
            registry.register(RetainDbUploadFileTool { activeRetainDbProvider() })
            registry.register(RetainDbListFilesTool { activeRetainDbProvider() })
            registry.register(RetainDbReadFileTool { activeRetainDbProvider() })
            registry.register(RetainDbIngestFileTool { activeRetainDbProvider() })
            registry.register(RetainDbDeleteFileTool { activeRetainDbProvider() })
            registry.register(SkillTool(skillManager))
            registry.register(SkillsListTool(skillManager))
            registry.register(SessionSearchTool(sessionManager))
            registry.register(
                CronJobTool(cronStore, { cronRunner }, providerConfigStore, appScope)
            )
            registry.register(TerminalTool(this, fileToolsRoot, processRegistry))
            registry.register(ProcessManageTool(processRegistry))
            registry.register(WebSearchTool())
            registry.register(WebExtractTool())
            registry.register(TodoTool())
            registry.register(
                VisionTool(this, openAiClient, providerKeyStore, providerConfigStore)
            )
            registry.register(
                ImageGenerateTool(providerKeyStore, providerConfigStore, fileToolsRoot)
            )
            registry.registerAll(FileTools(fileToolsRoot).all())
            val androidTools = AndroidTools(this)
            registry.registerAll(androidTools.all())
            registry.register(AndroidCameraTool(this))
            registry.register(AndroidMediaTool(this))
            registry.registerAll(AndroidTools2(this).all())
            registry.register(
                FreellmQueryTool(openAiClient, providerKeyStore, providerConfigStore)
            )
            registry.register(PluginsListTool(pluginRegistry))
            registry.register(SkillManageTool(skillManager))
            registry.register(ClarifyTool(clarifyStore))
            registry.register(ExecuteCodeTool(this, fileToolsRoot))
            registry.register(TextToSpeechTool(this, fileToolsRoot))
            registry.register(
                TranscribeAudioTool(
                    openAiClient, providerKeyStore, providerConfigStore, fileToolsRoot
                )
            )
            registry.register(DiskCleanupTool(this, fileToolsRoot))
            registry.register(
                VideoAnalyzeTool(this, openAiClient, providerKeyStore, providerConfigStore)
            )
            registry.register(
                VideoGenerateTool(providerKeyStore, providerConfigStore, fileToolsRoot)
            )
            registry.register(XaiVideoEditTool(providerKeyStore, providerConfigStore))
            registry.register(XaiVideoExtendTool(providerKeyStore, providerConfigStore))
            // Kanban tools — stub implementation (full TODO list + database backing coming)
            registry.register(KanbanShowTool())
            // Delegation — PARITY_LIST §1: child agent factory
            // neeche buildChildAgent hai (chhaanta hua registry).
            registry.register(
                DelegateTaskTool(
                    sessionDb.sessionDao(),
                    subagentLifecycle,
                    scope = appScope,
                    childAgentFor = { orchestrator -> buildChildAgent(orchestrator) }
                )
            )
            // Plugin ledger ko "loaded" nishan do — declarative
            // bundled hisse pehle se wire hain; swatantra plugins
            // hote toh unke register(ctx) yahi chalte.
            pluginRegistry.loadAll(registry, memoryProviderRegistry)
        }
    }

    /** Skills folder — app ke private filesDir/skills (Kadam 6). */
    val skillsDir: File by lazy { File(filesDir, SkillManager.DIR_NAME) }

    /** Skills reader — scan + frontmatter + index (Kadam 6, sirf padhna). */
    val skillManager: SkillManager by lazy { SkillManager(skillsDir) }

    /** App shuru hote hi cron ka tick zinda rakho (FINAL_PLAN Kadam 8). */
    override fun onCreate() {
        super.onCreate()
        // Cron ka tick + alarm lagao — job ho ya na ho, tick zinda
        // rehta hai taaki naya job turant schedule ho sake.
        CronScheduler.ensureScheduled(this)
    }

    /** Built-in memory store — file-backed MEMORY.md/USER.md (Kadam 4). */
    val memoryStore: MemoryStore by lazy { MemoryStore(this) }

    /** Memory ka turn-chakkar — prefetch → prompt → commit (Kadam 4) + §3 provider contract. */
    val memoryManager: MemoryManager by lazy {
        MemoryManager(
            store = memoryStore,
            providerRegistry = memoryProviderRegistry,
            selectedProviderName = { providerConfigStore.getMemoryProviderName() },
            providerInit = MemoryProviderInit(
                hermesHome = filesDir,
                platform = "android"
            ),
            // §3 query rewrite: recall query session ke apne
            // provider/model se banti hai (§1 auxiliary task
            // `memory_query_rewrite`; koi default model nahi).
            queryRewriter = MemoryQueryRewriter(
                AuxiliaryModels(openAiClient, providerConfigStore)
            )
        )
    }

    /**
     * Sakriya holographic provider (§3) — config me
     * `memory.provider = holographic` chuna ho aur plugin load
     * se provider darj ho, tabhi milta hai; warna null.
     * fact_store / fact_feedback tools ki uplabdhata aur kaam
     * dono yahi se bante hain (asal activation niyam:
     * [MemoryProviderRegistry.resolveExternal]).
     */
    fun activeHolographicProvider(): HolographicMemoryProvider? =
        memoryProviderRegistry.resolveExternal(providerConfigStore.getMemoryProviderName())
            as? HolographicMemoryProvider

    /**
     * Sakriya byterover provider (§3) — config me
     * `memory.provider = byterover` chuna ho, plugin load se
     * provider darj ho aur brv CLI uplabdh ho, tabhi milta
     * hai; warna null. brv_query / brv_curate / brv_status
     * tools ki uplabdhata aur kaam dono yahi se bante hain
     * (asal activation niyam:
     * [MemoryProviderRegistry.resolveExternal]).
     */
    fun activeByteRoverProvider(): ByteRoverMemoryProvider? =
        memoryProviderRegistry.resolveExternal(providerConfigStore.getMemoryProviderName())
            as? ByteRoverMemoryProvider

    /**
     * Sakriya retaindb provider (§3) — config me
     * `memory.provider = retaindb` chuna ho, plugin load se
     * provider darj ho aur API key rakhi ho, tabhi milta
     * hai; warna null. RetainDB ke 10 tools ki uplabdhata
     * aur kaam dono yahi se bante hain (asal activation
     * niyam: [MemoryProviderRegistry.resolveExternal]).
     */
    fun activeRetainDbProvider(): RetainDbMemoryProvider? =
        memoryProviderRegistry.resolveExternal(providerConfigStore.getMemoryProviderName())
            as? RetainDbMemoryProvider

    /** Skill usage ka hisaab — skills/.usage.json (§1 learning graph ki neev). */
    val skillUsageStore: SkillUsageStore by lazy { SkillUsageStore(skillsDir) }

    /**
     * §1 Learning graph — seekhne ka naksha: seekhe hue skill
     * nodes + memory cards + unke edges/stats. UI ki journey
     * screen yahi khayegi; hook points: SkillTool (bumpUse) aur
     * SkillManageTool (recordCreated/bumpPatch) — woh wiring
     * un tools ke apne badlav ke saath aayegi।
     */
    val learningGraph: LearningGraph by lazy {
        LearningGraph(
            skillsRoot = skillsDir,
            usageStore = skillUsageStore,
            memoryDir = File(filesDir, "hermes_memory")
        )
    }

    /** §1 Learning mutations — journey node ki edit/delete (archive / memory mutate)। */
    val learningMutations: LearningMutations by lazy {
        LearningMutations(learningGraph, memoryStore, skillUsageStore)
    }

    /** Session jeevan — fork/rename/search (Kadam 4). */
    val sessionManager: SessionManager by lazy { SessionManager(sessionDb.sessionDao(), sessionDb) }

    /** Persona (pehchan) — settings + persona.yaml/SOUL.md import (Kadam 7). */
    val personaManager: PersonaManager by lazy { PersonaManager(this) }

    /** §1 Tier 2 compression — purani baat ka saar (model se) + rolling summary. */
    val tier2Compressor: Tier2Compressor by lazy {
        Tier2Compressor(sessionDb.sessionDao(), openAiClient)
    }

    /** §1 micro-compaction — turn ke baad chhota saar + defrag (default band, asal jaisa). */
    val microCompaction: MicroCompaction by lazy {
        MicroCompaction(sessionDb.sessionDao(), openAiClient)
    }

    /**
     * §1 background review / self-improving — turn ke baad memory/
     * skill review (asal `agent/background_review.py`): session ke
     * apne chune provider/model se, sirf whitelisted tools ke saath,
     * apne scope me. Saar ki khabar abhi log me jati hai (asal
     * callback ka Android roop; UI khabar BAAD ME judegi).
     */
    val backgroundReview: BackgroundReview by lazy {
        BackgroundReview(
            openAiClient = openAiClient,
            toolRegistry = toolRegistry,
            memoryManager = memoryManager,
            onSummary = { sessionId, summary ->
                android.util.Log.i("HermesBgReview", "[$sessionId] $summary")
            }
        )
    }

    /**
     * §1 goals — session ke lakshya (asal `hermes_cli/goals.py`):
     * store file-based hai (Room v1 schema nahi chheda), judge
     * session ke apne chune provider/model se (§1 auxiliary
     * `goal_judge` route; koi default model nahi, koi key
     * hardcode nahi), gates app ke apne shell se, wait barriers
     * ProcessRegistry ke background processes par.
     */
    val goalStore: GoalStore by lazy { GoalStore(this) }

    val goalService: GoalService by lazy {
        GoalService(
            store = goalStore,
            judge = GoalJudge(
                openAiClient,
                AuxiliaryModels(openAiClient, providerConfigStore)
            ),
            gateRunner = ShellGateRunner(filesDir),
            backgroundProvider = { GoalBackgrounds.fromProcessRegistry(processRegistry) },
            delegationsProvider = { sessionId ->
                try {
                    subagentLifecycle.list().count { record ->
                        record.handle.parentSessionId == sessionId &&
                            !record.state.isTerminal()
                    }
                } catch (e: Exception) {
                    0
                }
            }
        )
    }

    /** Agent loop (dimag) — FINAL_PLAN Kadam 3 + Kadam 4 memory wiring + Kadam 5 InterruptBus + Kadam 6 skills index + Kadam 7 persona. */
    val hermesAgent: HermesAgent by lazy {
        HermesAgent(
            sessionDao = sessionDb.sessionDao(),
            openAiClient = openAiClient,
            providerKeyStore = providerKeyStore,
            providerConfigStore = providerConfigStore,
            credentialPool = credentialPool,
            toolRegistry = toolRegistry,
            personaManager = personaManager,
            memoryManager = memoryManager,
            interruptBus = interruptBus,
            skillManager = skillManager,
            tier2Compressor = tier2Compressor,
            microCompaction = microCompaction,
            backgroundReview = backgroundReview,
            goalService = goalService,
            middlewareRegistry = middlewareRegistry
        )
    }

    /**
     * `delegate_task` ke child ke liye HermesAgent — PARITY_LIST §1.
     * Child ko band auzaar ([DelegateTaskTool.BLOCKED_FOR_CHILDREN]
     * — `clarify`, `memory`, `cronjob_manage`, `kanban_show`, aur
     * leaf ke liye `delegate_task` khud) NAHI milte: unke bina ek
     * alag ToolRegistry banta hai, isliye woh model ko dikhte bhi
     * nahi aur dispatch bhi nahi hote. Provider/model/key wahi jo
     * user ne Settings me chuna hai (HermesAgent ka apna
     * ModelSelection; koi default nahi, koi key hardcode nahi).
     * Persona/memory/skills-index child ko NAHI milta — asal child
     * ki focused system prompt hi uski pehchan hai aur asal me
     * child memory se bhi kata rehta hai.
     */
    private fun buildChildAgent(orchestrator: Boolean): HermesAgent {
        val childRegistry = ToolRegistry(
            approvalGate = approvalGate,
            fileRoot = fileToolsRoot,
            middlewareRegistry = middlewareRegistry
        )
        for (tool in toolRegistry.available()) {
            if (tool.name in DelegateTaskTool.BLOCKED_FOR_CHILDREN) {
                if (orchestrator && tool.name == DelegateTaskTool.TOOL_NAME) {
                    childRegistry.register(tool)
                }
                continue
            }
            childRegistry.register(tool)
        }
        return HermesAgent(
            sessionDao = sessionDb.sessionDao(),
            openAiClient = openAiClient,
            providerKeyStore = providerKeyStore,
            providerConfigStore = providerConfigStore,
            credentialPool = credentialPool,
            toolRegistry = childRegistry,
            interruptBus = interruptBus,
            microCompaction = microCompaction,
            middlewareRegistry = middlewareRegistry
        )
    }

    /** Port 8642 wala Ktor server (FINAL_PLAN Kadam 1) — HermesService chalata hai. */
    val apiServer: HermesApiServer by lazy {
        HermesApiServer(
            keyVerifier = serverKeyStore,
            providerKeyStore = providerKeyStore,
            providerConfigStore = providerConfigStore,
            openAiClient = openAiClient,
            agent = hermesAgent,
            clarifyStore = clarifyStore,
            approvalGate = approvalGate
        )
    }

    /** Cron jobs ka store — filesDir/cron/jobs.json (FINAL_PLAN Kadam 8). */
    val cronStore: CronStore by lazy { CronStore(this) }

    /** Cron tick — due jobs chalana + delivery (FINAL_PLAN Kadam 8). */
    val cronRunner: CronRunner by lazy {
        CronRunner(
            context = this,
            store = cronStore,
            agent = hermesAgent,
            sessionManager = sessionManager
        )
    }

    companion object {
        /** ByteRover ki cloud chaabi ka ProviderKeyStore id (§3 — provider naam hi id hai). */
        const val BYTEROVER_KEY_STORE_ID: String = "byterover"

        /** RetainDB ki API chaabi ka ProviderKeyStore id (§3 — provider naam hi id hai). */
        const val RETAINDB_KEY_STORE_ID: String = "retaindb"

        fun from(context: android.content.Context): HermesApp =
            context.applicationContext as HermesApp
    }
}
import com.hermes.agent.tools.XSearchTool
            registry.register(XSearchTool(providerKeyStore, providerConfigStore))
