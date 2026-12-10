package com.hermes.agent

import android.app.Application
import android.util.Log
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
import com.hermes.agent.agent.TurnRequest
import com.hermes.agent.agent.TurnStatus
import com.hermes.agent.config.HermesConfig
import com.hermes.agent.core.SessionDB
import com.hermes.agent.core.SessionManager
import com.hermes.agent.core.SessionSearchTool
import com.hermes.agent.gateway.HermesApiServer
import com.hermes.agent.gateway.ServerKeyStore
import com.hermes.agent.i18n.AssetBundledCatalogSource
import com.hermes.agent.i18n.ConfigLanguage
import com.hermes.agent.i18n.I18n
import com.hermes.agent.i18n.I18nLayers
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
import com.hermes.agent.profiles.ProfileRegistry
import com.hermes.agent.profiles.ProfileStateCloner
import com.hermes.agent.plugins.PluginRegistry
import com.hermes.agent.plugins.PluginsListTool
import com.hermes.agent.plugins.SecurityGuidance
import com.hermes.agent.plugins.bundledPluginManifests
import com.hermes.agent.core.AndroidGatewayProcessProbe
import com.hermes.agent.core.GatewayHeartbeatWriter
import com.hermes.agent.core.GatewayStateStore
import com.hermes.agent.cron.CronBotChatRunner
import com.hermes.agent.cron.CronDeliveryQueue
import com.hermes.agent.cron.CronDeliveryRunner
import com.hermes.agent.cron.CronLiveAdapter
import com.hermes.agent.cron.CronMediaMethod
import com.hermes.agent.cron.CronSendResult
import com.hermes.agent.cron.SqliteDeliveryQueueStore
import com.hermes.agent.plugins.kanban.KanbanAndroidDb
import com.hermes.agent.plugins.kanban.KanbanBoards
import com.hermes.agent.plugins.meet.MeetNodeClient
import com.hermes.agent.plugins.meet.MeetNodeRegistry
import com.hermes.agent.plugins.meet.MeetSessionManager
import com.hermes.agent.plugins.meet.MeetTools
import com.hermes.agent.plugins.meet.UnavailableMeetBotDriver
import com.hermes.agent.plugins.meet.googleMeetPluginManifest
import com.hermes.agent.plugins.teamspipeline.TeamsPipelineRuntime
import com.hermes.agent.plugins.teamspipeline.TeamsPipelineStore
import com.hermes.agent.plugins.teamspipeline.buildTeamsGraphClient
import com.hermes.agent.plugins.teamspipeline.teamsPipelineStoreIn
import com.hermes.agent.surfaces.AppDashboardBackend
import com.hermes.agent.surfaces.DashboardDataProvider
import com.hermes.agent.surfaces.HermesTuiBackend
import com.hermes.agent.surfaces.TuiGatewayDispatcher
import com.hermes.agent.providers.CredentialPool
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.OwnerSeed
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.skills.SkillManager
import com.hermes.agent.skills.SkillTool
import com.hermes.agent.skills.SkillUsageStore
import com.hermes.agent.skills.SkillsListTool
import com.hermes.agent.cron.CronBlueprintTool
import com.hermes.agent.cron.CronJobTool
import com.hermes.agent.cron.CronRunner
import com.hermes.agent.cron.CronScheduler
import com.hermes.agent.cron.CronStore
import com.hermes.agent.cron.CronSuggestions
import com.hermes.agent.tools.AndroidCameraTool
import com.hermes.agent.tools.AndroidMediaTool
import com.hermes.agent.tools.AndroidTools
import com.hermes.agent.tools.AndroidTools2
import com.hermes.agent.tools.ApprovalGate
import com.hermes.agent.tools.CheckpointManager
import com.hermes.agent.tools.CheckpointTool
import com.hermes.agent.tools.ClarifyStore
import com.hermes.agent.tools.ClarifyTool
import com.hermes.agent.tools.DelegateTaskTool
import com.hermes.agent.tools.DiskCleanupTool
import com.hermes.agent.tools.ExecuteCodeTool
import com.hermes.agent.tools.FileTools
import com.hermes.agent.tools.FreellmQueryTool
import com.hermes.agent.tools.InterruptBus
import com.hermes.agent.tools.KanbanShowTool
import com.hermes.agent.tools.KanbanCreateTool
import com.hermes.agent.tools.KanbanListTool
import com.hermes.agent.tools.KanbanCompleteTool
import com.hermes.agent.tools.KanbanBlockTool
import com.hermes.agent.tools.KanbanRequestReviewTool
import com.hermes.agent.tools.KanbanRequestChangesTool
import com.hermes.agent.tools.KanbanUnblockTool
import com.hermes.agent.tools.KanbanAttachTool
import com.hermes.agent.tools.KanbanCommentTool
import com.hermes.agent.tools.KanbanLinkTool
import com.hermes.agent.tools.KanbanScheduleTool
import com.hermes.agent.tools.KanbanHeartbeatTool
import com.hermes.agent.tools.KanbanAttachUrlTool
import com.hermes.agent.tools.KanbanAttachmentsTool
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
import com.hermes.agent.tools.XSearchTool
import com.hermes.agent.tools.FeishuClient
import com.hermes.agent.tools.FeishuTools
import com.hermes.agent.tools.YuanbaoAdapterHolder
import com.hermes.agent.tools.YuanbaoSessionEnvStore
import com.hermes.agent.tools.YuanbaoTools
import com.hermes.agent.tools.validateMediaDeliveryPath
import com.hermes.agent.tools.VisionTool
import com.hermes.agent.tools.ImageGenerateTool
import com.hermes.agent.tools.WebExtractTool
import com.hermes.agent.tools.WebSearchProviders
import com.hermes.agent.tools.WebSearchTool
import com.hermes.agent.tools.ReactToMessageTool
import com.hermes.agent.tools.SessionDaoReactionStore
import com.hermes.agent.tools.SkillManageTool
import com.hermes.agent.tools.BrowserNavigateTool
import com.hermes.agent.tools.BrowserSnapshotTool
import com.hermes.agent.tools.BrowserClickTool
import com.hermes.agent.tools.BrowserTypeTool
import com.hermes.agent.tools.BrowserScrollTool
import com.hermes.agent.tools.BrowserBackTool
import com.hermes.agent.tools.BrowserPressTool
import com.hermes.agent.tools.BrowserGetImagesTool
import com.hermes.agent.tools.BrowserVisionTool
import com.hermes.agent.tools.BrowserConsoleTool
import com.hermes.agent.tools.AndroidDisplayTool
import com.hermes.agent.tools.BrowserCdpTransport
import com.hermes.agent.tools.BrowserSession
import com.hermes.agent.tools.BrowserDialogTool
import com.hermes.agent.tools.BrowserVaultListTool
import com.hermes.agent.tools.BrowserVaultUnlockTool
import com.hermes.agent.tools.KanbanToolSupport
import com.hermes.agent.tools.MessagingAdapter
import com.hermes.agent.tools.MessagingAdapterRegistry
import com.hermes.agent.tools.OkHttpBrowserCdpTransport
import com.hermes.agent.tools.PackageManagerTool
import com.hermes.agent.tools.computeruse.AndroidComputerUseBackend
import com.hermes.agent.tools.computeruse.ComputerUseApprovalAdapter
import com.hermes.agent.tools.computeruse.ComputerUseTool
import com.hermes.agent.tools.connectors.FileConnectorAccountStore
import com.hermes.agent.tools.connectors.ManageConnectionsTools
import com.hermes.agent.tools.BrowserVaultFillTool
import com.hermes.agent.tools.BrowserVaultSaveLoginTool
import com.hermes.agent.tools.BrowserVaultEnterCodeTool
import com.hermes.agent.tools.BrowserExecTool
import com.hermes.agent.tools.BrowserCdpTool
import com.hermes.agent.tools.WebViewBrowserSession
import com.hermes.agent.tools.NoBrowserVault
import com.hermes.agent.messaging.AuthzAdapterPolicy
import com.hermes.agent.messaging.AuthzGateEnv
import com.hermes.agent.messaging.AuthzSource
import com.hermes.agent.messaging.MessagingAuthorizer
import com.hermes.agent.messaging.PairingStore
import com.hermes.agent.plugins.platforms.telegram.TelegramAdapter
import com.hermes.agent.plugins.platforms.telegram.TelegramAdapterConfig
import com.hermes.agent.plugins.platforms.discord.DiscordAdapter
import com.hermes.agent.plugins.platforms.discord.DiscordAdapterConfig
import com.hermes.agent.plugins.platforms.discord.DiscordApiClient
import com.hermes.agent.plugins.platforms.discord.DiscordSender
import com.hermes.agent.plugins.platforms.slack.SlackAdapter
import com.hermes.agent.plugins.platforms.slack.SlackAdapterConfig
import com.hermes.agent.plugins.platforms.whatsapp.WhatsAppCloudAdapter
import com.hermes.agent.plugins.platforms.whatsapp.WhatsAppCloudConfig
import com.hermes.agent.gateway.platforms.signal.SignalAdapter as GatewaySignalAdapter
import com.hermes.agent.gateway.platforms.signal.SignalAdapterConfig as GatewaySignalAdapterConfig
import com.hermes.agent.gateway.platforms.signal.SignalInboundEvent as GatewaySignalInboundEvent
import com.hermes.agent.gateway.platforms.whatsapp.GatewayWhatsAppCloudRoutes
import com.hermes.agent.plugins.platforms.ntfy.NtfyAdapter
import com.hermes.agent.plugins.platforms.ntfy.NtfyAdapterConfig
import com.hermes.agent.tools.AdapterMediaMethod
import com.hermes.agent.tools.AdapterSendResult
import com.hermes.agent.tools.BUILTIN_SEND_PLATFORMS
import com.hermes.agent.tools.DISCORD_BOT_TOKEN_SLOT
import com.hermes.agent.tools.LiveAdapterLookup
import com.hermes.agent.tools.OkHttpSendMessageHttp
import com.hermes.agent.tools.SendMessageConfigSource
import com.hermes.agent.tools.SendMessageDeps
import com.hermes.agent.tools.SendMessagePlatformRegistry
import com.hermes.agent.tools.SendMediaKind
import com.hermes.agent.tools.SendMessageTool
import com.hermes.agent.tools.SendPlatformConfig
import com.hermes.agent.tools.SendPlatformEntry
import com.hermes.agent.tools.adapterMediaMethod
import com.hermes.agent.tools.loadSlackBotTokens
import com.hermes.agent.tools.pythonSplitext
import com.hermes.agent.tools.sendError
import com.hermes.agent.tools.sendSlackStandalone
import com.hermes.agent.tools.sendSuccess
import com.hermes.agent.tools.slackUnfurlKwargs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * App ki neev — poori app me ek hi SessionDB aur ek hi API server.
 *
 * Naam/package badalna ho toh sirf app/build.gradle.kts ke namespace +
 * applicationId aur har Kotlin file ki pehli `package` line badalni hai;
 * yaha kuch hardcode nahi hai.
 */
class HermesApp : Application() {

    /**
     * Profiles ka registry — PARITY_LIST §4 (asal
     * `hermes_cli/profiles.py`). App ka filesDir hi Hermes
     * root hai; default profile ka data bilkul wahi rehta hai
     * jaha aaj hai (koi move nahi), naam wale profiles
     * `filesDir/profiles/<id>/` me bante hain.
     */
    val profileRegistry: ProfileRegistry by lazy { ProfileRegistry(filesDir) }

    /**
     * Is process ka active profile — sticky pointer
     * (`filesDir/active_profile`) se resolve hota hai; rakha
     * naam zinda na ho toh "default". Saare neeche wale stores
     * isi naam se bante hain, isliye switch ka asar un stores
     * par padta hai jo switch ke BAAD banein — aam taur par
     * agle app-start par (asal me bhi chalta hua gateway apna
     * home nahi badalta; `profile use` aane wale invocations
     * ka default badalta hai).
     */
    val activeProfileName: String by lazy { profileRegistry.resolveActiveProfile() }

    /** Active profile ka home folder (default par filesDir khud). */
    val profileHome: File by lazy { profileRegistry.profileDir(activeProfileName) }

    /** Chhota saaf SessionDB (FINAL_PLAN §3c) — Kadam 1 ki neev. */
    val sessionDb: SessionDB by lazy {
        SessionDB.create(this, profileRegistry.sessionDbName(activeProfileName))
    }

    /** Server ki key — Android Keystore me (FINAL_PLAN §3b, Kadam 1). */
    val serverKeyStore: ServerKeyStore by lazy { ServerKeyStore(this) }

    /** Provider API keys — Android Keystore me (FINAL_PLAN §3b, Kadam 2). Profile-wise alag prefs (§4). */
    val providerKeyStore: ProviderKeyStore by lazy {
        ProviderKeyStore(this, profileRegistry.providerKeysPrefsName(activeProfileName))
    }

    /** Provider/model/baseUrl ka chunav — koi default nahi (Kadam 2). Profile-wise alag prefs (§4). */
    val providerConfigStore: ProviderConfigStore by lazy {
        ProviderConfigStore(
            this,
            profileRegistry.providerConfigPrefsName(activeProfileName),
            profileRegistry.configPrefsName(activeProfileName),
            profileHome,
            // §4 i18n: display.language ki jaanch ConfigLanguage
            // se (asal config_language.py ka bandhan). Lambda
            // sirf set ke samay chalta hai — tab tak saare lazy
            // store ban chuke hote hain.
            displayLanguageValidator = { value -> configLanguage.displayLanguageError(value) }
        )
    }

    /**
     * Kendriya config store (§4 — poora config.yaml system).
     * ProviderConfigStore ke bridge ke upar khada hai; purani
     * saari settings isse bhi padhi ja sakti hain aur nayi
     * dotted-key settings yahi rehti hain.
     */
    val hermesConfig: HermesConfig by lazy { providerConfigStore.hermesConfig }

    /** Web search providers (§12, 11 backends) — `web_search`/`web_extract` ke liye. */
    val webSearchProviders: WebSearchProviders by lazy {
        WebSearchProviders(this, providerKeyStore, providerConfigStore)
    }

    /**
     * §4 i18n facade — asal `agent/i18n.py` ka roop. Bundled
     * catalogs assets ke `locales/` se (asal file naamo par),
     * user overlay active profile ke home ke `locales/` se,
     * plugin packs [I18nLayers] se; bhasha resolution
     * HERMES_LANGUAGE (env) > `display.language` (config) >
     * `en` — asal kram hu-ba-hu. User ki chuni bhasha jaisi
     * hai waisi rehti hai; yaha koi default thopa nahi jaata
     * (asal ka default bhi sirf resolution ka aakhri kadam
     * hai, koi saved setting nahi).
     */
    val i18n: I18n by lazy {
        I18n(
            homeProvider = { profileHome },
            bundledSource = AssetBundledCatalogSource(this),
            configLanguageProvider = {
                hermesConfig.getString("display.language").takeIf { it.isNotBlank() }
            }
        )
    }

    /**
     * §4 `display.language` ki jaanch — asal
     * `hermes_cli/config_language.py` ka roop.
     * [providerConfigStore] ka validator yahi se jaata hai.
     */
    val configLanguage: ConfigLanguage by lazy { ConfigLanguage(i18n) }

    /** §1 credential pool — kai keys ka chunav/rotation/cooldown.
     * Keys `providerKeyStore` me hi rehti hain; pool sirf chunav
     * karta hai. Ek key par vyavhaar purana hi rehta hai. */
    val credentialPool: CredentialPool by lazy {
        CredentialPool(
            providerKeyStore,
            this,
            prefsName = profileRegistry.credentialPoolPrefsName(activeProfileName)
        )
    }

    /** OpenAI-compatible client — provider calls ke liye (Kadam 2). */
    val openAiClient: OpenAiClient by lazy { OpenAiClient() }

    /** File tools ka sandbox root — default par agent-files, naam wale profile par uska workspace (§4). */
    val fileToolsRoot: File by lazy { profileRegistry.sandboxRoot(activeProfileName) }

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

    /**
     * Yuanbao adapter + session env — PARITY_LIST §6a (Yuanbao tools).
     * Adapter abhi nahi hai (§9 messaging adapter aane par set hoga);
     * tab tak tools `isAvailable()` se chhupe rehte hain. Session env
     * store bhi §9 adapter bharega (HERMES_SESSION_CHAT_ID /
     * HERMES_SESSION_PLATFORM).
     */
    val yuanbaoAdapterHolder: YuanbaoAdapterHolder by lazy { YuanbaoAdapterHolder() }
    val yuanbaoSessionEnv: YuanbaoSessionEnvStore by lazy { YuanbaoSessionEnvStore() }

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
        // Handler zaroori hai: bina iske kisi bhi launch ki
        // galti poori app gira deti hai (2026-12-10 ka crash).
        CoroutineScope(
            SupervisorJob() + Dispatchers.Default +
                CoroutineExceptionHandler { _, e ->
                    Log.w("HermesApp", "background kaam me galti (app zinda): ${e.message}")
                }
        )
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
            // §12 Google Meet plugin ka manifest — asal
            // plugins/google_meet/plugin.yaml ka roop; tools
            // toolRegistry me meetTools se darj hote hain.
            registry.registerManifest(googleMeetPluginManifest())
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
                    homeDir = profileHome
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
            registry.register(WebSearchTool(webSearchProviders))
            registry.register(WebExtractTool(webSearchProviders))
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
            registry.register(CheckpointTool(checkpointManager, fileToolsRoot))
            // §12 security-guidance — shared instance set karo taaki
            // FileTools / SkillManageTool ke hooks chal sakein.
            securityGuidance
            registry.register(
                CronBlueprintTool(
                    cronStore,
                    CronSuggestions(File(profileHome, "cron/suggestions.json"))
                )
            )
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
            registry.register(XSearchTool(providerKeyStore, providerConfigStore))
            registry.registerAll(FeishuTools.all(FeishuClient(providerKeyStore)))
            registry.registerAll(
                YuanbaoTools.all(
                    yuanbaoAdapterHolder,
                    yuanbaoSessionEnv,
                    mediaValidate = { path ->
                        validateMediaDeliveryPath(
                            path,
                            allowedRoots = listOf(cacheDir.path, filesDir.path),
                            credentialRoots = listOf(profileHome.path)
                        )
                    }
                )
            )
            registry.register(
                ReactToMessageTool(
                    SessionDaoReactionStore(sessionDb.sessionDao()),
                    isEnabled = { hermesConfig.getBoolean("appearance.message_reactions", false) }
                )
            )
            // §12/§6 Kanban tools (15) — asal kernel par chalte
            // hain; board DB + context KanbanToolSupport ke
            // contextProvider se aata hai (onCreate me lagta
            // hai). Kernel ke dispatch/workspace/swarm/decompose/
            // diagnostics/transfer/pr-acceptance/plugin-api
            // hisse object-roop andar ke module hain — woh
            // ToolHandler nahi hain, isliye registry me nahi
            // jate; tools unhe andar se bulate hain.
            registry.register(KanbanShowTool())
            registry.register(KanbanCreateTool())
            registry.register(KanbanListTool())
            registry.register(KanbanCompleteTool())
            registry.register(KanbanBlockTool())
            registry.register(KanbanRequestReviewTool())
            registry.register(KanbanRequestChangesTool())
            registry.register(KanbanUnblockTool())
            registry.register(KanbanAttachTool())
            registry.register(KanbanCommentTool())
            registry.register(KanbanLinkTool())
            registry.register(KanbanScheduleTool())
            registry.register(KanbanHeartbeatTool())
            registry.register(KanbanAttachUrlTool())
            registry.register(KanbanAttachmentsTool())
            // §6 browser tools — ek hi app-lifetime WebView
            // session (browserSession) sab tools ka saajha
            // hai. Vault koi password manager wired nahi hai
            // (NoBrowserVault default — imaandar uplabdh-nahi);
            // CDP sirf browser.cdp_url rakha ho toh asal
            // OkHttp WebSocket transport se; exec (Browser Use
            // CLI) Android par hai hi nahi — backend na hone
            // par tool saaf mana karta hai.
            val browserProvider: () -> BrowserSession? = { browserSession }
            registry.register(BrowserNavigateTool(browserProvider))
            registry.register(BrowserSnapshotTool(browserProvider))
            registry.register(BrowserClickTool(browserProvider))
            registry.register(BrowserTypeTool(browserProvider))
            registry.register(BrowserScrollTool(browserProvider))
            registry.register(BrowserBackTool(browserProvider))
            registry.register(BrowserPressTool(browserProvider))
            registry.register(BrowserGetImagesTool(browserProvider))
            registry.register(
                BrowserVisionTool(
                    sessionProvider = browserProvider,
                    screenshotsDirProvider = { File(cacheDir, "browser-screenshots") }
                )
            )
            registry.register(BrowserConsoleTool(browserProvider))
            registry.register(BrowserDialogTool(browserProvider))
            registry.register(BrowserVaultListTool())
            registry.register(BrowserVaultUnlockTool())
            registry.register(BrowserVaultFillTool(browserProvider))
            registry.register(BrowserVaultSaveLoginTool(browserProvider))
            registry.register(BrowserVaultEnterCodeTool(browserProvider))
            registry.register(BrowserExecTool())
            registry.register(BrowserCdpTool(cdpTransportProvider))
            // §6 android_display + package manager (pm) tools.
            registry.registerAll(AndroidDisplayTool(this).all())
            registry.registerAll(PackageManagerTool(this).all())
            // §6 computer_use — phone ki apni screen par
            // (AccessibilityService backend; service Settings
            // me user ke haath on hone tak isAvailable false).
            registry.registerAll(computerUseTool.all())
            // §12 Google Meet tools (5) — driver Android par
            // uplabdh nahi (UnavailableMeetBotDriver); remote
            // node registered ho toh tools dikhte hain, par
            // node client abhi wired nahi hai (saaf galti).
            registry.registerAll(meetTools.all)
            // §6/§13 manage_connections + catalog — account
            // store file-backed (profile home), MCP backend
            // hermesConfig ke mcp_servers se banta hai; hosted
            // gateway client nahi hai — gateway null rehta
            // hai aur engine saaf "uplabdh nahi" deta hai.
            registry.registerAll(
                ManageConnectionsTools.all(
                    accountStore = FileConnectorAccountStore(
                        File(profileHome, "connectors/accounts.json")
                    ),
                    pluginRegistry = pluginRegistry,
                    profileName = activeProfileName,
                    hermesConfig = hermesConfig
                )
            )
            // §6a send_message — `messaging` toolset (asal design:
            // kisi default bundle me nahi, model ko khud nahi
            // dikhta); deps sendMessageDeps se (live adapters +
            // gateway config + Keystore). Cron/MCP/kanban jaise
            // andar ke caller bhi wahi deps istemal karenge.
            registry.register(SendMessageTool(sendMessageDeps))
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

    /** Skills folder — default par filesDir/skills, naam wale profile par uske home ki skills (§4). */
    val skillsDir: File by lazy { profileRegistry.skillsDir(activeProfileName) }

    /**
     * Browser session — app ke jeevan bhar ke liye ek hi
     * WebView session; saare browser tools isi ek session par
     * chalte hain (asal gateway ka ek-browser vyavhaar).
     */
    val browserSession: BrowserSession by lazy {
        WebViewBrowserSession(contextProvider = { this })
    }

    /**
     * CDP transport provider — `browser.cdp_url` config rakha
     * ho toh asal OkHttp WebSocket transport; na ho toh null
     * aur browser_cdp tool imaandar "uplabdh nahi" deta hai
     * (Android WebView khud CDP nahi deta).
     */
    private val cdpTransportProvider: () -> BrowserCdpTransport? = {
        val cdpUrl = try {
            hermesConfig.getString("browser.cdp_url")
        } catch (e: Exception) {
            null
        }?.takeIf { it.isNotBlank() }
        cdpUrl?.let { url ->
            try {
                OkHttpBrowserCdpTransport(url)
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * §6 computer_use tool — AccessibilityService wala
     * backend + asal approval gate ka adapter. Service user
     * Settings > Accessibility se on kare tabhi tool uplabdh
     * hota hai (backend khud jaanchta hai); manifest me
     * HermesAccessibilityService ki ghoshna parent ki taraf
     * se aani hai (is pass me manifest chhua nahi gaya).
     */
    val computerUseTool: ComputerUseTool by lazy {
        ComputerUseTool(
            backend = AndroidComputerUseBackend(this),
            filesDir = filesDir,
            approval = ComputerUseApprovalAdapter(approvalGate)
        )
    }

    /**
     * §12 Google Meet tools — session manager + node
     * registry. Local driver Android par uplabdh nahi hai
     * (desktop Chromium chahiye — UnavailableMeetBotDriver
     * imaandar mana karta hai); asal raasta remote node hai,
     * par MeetNodeClient ka WebSocket roop abhi bana nahi
     * hai — factory UnavailableMeetNodeClient deti hai jo
     * har call par saaf galti deti hai (nakli join kabhi
     * nahi).
     */
    val meetTools: MeetTools by lazy {
        val meetingsRoot = File(profileHome, "workspace/meetings").apply { mkdirs() }
        MeetTools(
            manager = MeetSessionManager(meetingsRoot, UnavailableMeetBotDriver),
            nodeRegistry = MeetNodeRegistry(File(meetingsRoot, "nodes.json")),
            nodeClientFactory = { _, _ -> UnavailableMeetNodeClient }
        )
    }

    /**
     * §2 gateway state store — routing/heartbeat/hygiene/
     * turn-lease ki asal tables SessionDB ki file me
     * (store khud schema banata hai; Room v1 nahi chheda).
     * Process probe asal hai (/proc wala) — lease holder ki
     * maut ki jaanch nakli nahi hoti.
     */
    val gatewayStateStore: GatewayStateStore by lazy {
        GatewayStateStore(
            db = sessionDb.gatewayStateDb(),
            processProbe = AndroidGatewayProcessProbe
        )
    }

    /**
     * §2 is process ki heartbeat — HermesService start par
     * start(), band hone par stop() bulata hai.
     */
    val gatewayHeartbeatWriter: GatewayHeartbeatWriter by lazy {
        GatewayHeartbeatWriter.forProcess(
            store = gatewayStateStore,
            profile = activeProfileName,
            host = "android",
            pid = android.os.Process.myPid(),
            startedAt = System.currentTimeMillis() / 1000.0
        )
    }

    /** API server chal raha hai ya nahi — HermesService set karta hai (dashboard ke liye). */
    @Volatile
    var gatewayRunning: Boolean = false

    /**
     * §9/§10 live messaging adapters ka registry — neeche wale
     * §9 adapters bante hi isme register ho jate hain. Koi
     * platform configured na ho toh uska adapter banta hi nahi
     * (dormant), aur cron/send_message ki live lane us platform
     * ke liye imaandar "adapter nahi" par girti hai.
     */
    val messagingAdapterRegistry: MessagingAdapterRegistry by lazy {
        // Har adapter alag se surakshit: ek ke banne me galti
        // (Keystore/config) poori app NAHI girayegi.
        MessagingAdapterRegistry(this).also { registry ->
            runCatching { telegramAdapter?.let { registry.register("telegram", TelegramMessagingAdapter(it)) } }
                .onFailure { Log.w("HermesApp", "telegram adapter skip: ${it.message}") }
            runCatching { discordAdapter?.let { registry.register("discord", DiscordMessagingAdapter(it)) } }
                .onFailure { Log.w("HermesApp", "discord adapter skip: ${it.message}") }
            runCatching { slackAdapter?.let { registry.register("slack", SlackMessagingAdapter(it)) } }
                .onFailure { Log.w("HermesApp", "slack adapter skip: ${it.message}") }
            runCatching { whatsAppCloudAdapter?.let { registry.register("whatsapp_cloud", WhatsAppMessagingAdapter(it)) } }
                .onFailure { Log.w("HermesApp", "whatsapp adapter skip: ${it.message}") }
            runCatching { signalAdapter?.let { registry.register("signal", SignalMessagingAdapter(it)) } }
                .onFailure { Log.w("HermesApp", "signal adapter skip: ${it.message}") }
            runCatching { ntfyAdapter?.let { registry.register("ntfy", it) } }
                .onFailure { Log.w("HermesApp", "ntfy adapter skip: ${it.message}") }
        }
    }

    /**
     * §9 platform ka `extra` — asal gateway config ka Android
     * roop: config tree ke top-level platform section aur
     * `platforms.<name>` section ka sangam (platforms wala
     * jeetta hai — wahi gateway-ki-khaas jagah hai). Token
     * extra me NAHI jata; woh Keystore se alag se fromExtra
     * ko jata hai.
     */
    fun platformExtra(platform: String): Map<String, Any?> {
        val merged = LinkedHashMap<String, Any?>()
        (hermesConfig.get(platform) as? JsonObject)?.let { merged.putAll(jsonToValueMap(it)) }
        (hermesConfig.get("platforms.$platform") as? JsonObject)?.let {
            merged.putAll(jsonToValueMap(it))
        }
        return merged
    }

    private fun jsonToValueMap(obj: JsonObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((key, value) in obj) out[key] = jsonToValue(value)
        return out
    }

    private fun jsonToValue(element: JsonElement): Any? = when (element) {
        is JsonNull -> null
        is JsonObject -> jsonToValueMap(element)
        is JsonArray -> element.map { jsonToValue(it) }
        is JsonPrimitive -> when {
            element.isString -> element.content
            element.booleanOrNull != null -> element.booleanOrNull
            element.longOrNull != null -> element.longOrNull
            element.doubleOrNull != null -> element.doubleOrNull
            else -> element.content
        }
    }

    /**
     * §9 inbound ka saajha jawab-raasta — adapter ka event
     * agent ke turn me badlo; jawab ka text wapas (null =
     * jawab nahi). Session id har adapter ke apne event se
     * aata hai (asal routing wahi hai).
     */
    private suspend fun runMessagingTurn(sessionId: String, text: String, platform: String): String? {
        if (text.isBlank()) return null
        val result = try {
            hermesAgent.runConversation(
                TurnRequest(sessionId = sessionId, userText = text, source = platform)
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w("HermesApp", "messaging turn fail ($platform): ${e.javaClass.name}: ${e.message}")
            return null
        }
        if (result.status == TurnStatus.Failed) return null
        return result.finalMessage?.content?.takeIf { it.isNotBlank() }
    }

    /**
     * §9 Telegram adapter — Keystore slot me bot token rakha
     * ho tabhi banta hai; warna null (dormant). Polling
     * HermesService ke andar startMessagingAdapters se chalta
     * hai (adapter ke apne header ka design).
     */
    val telegramAdapter: TelegramAdapter? by lazy {
        val token = providerKeyStore.getApiKey(TELEGRAM_BOT_TOKEN_SLOT)
            ?.takeIf { it.isNotBlank() } ?: return@lazy null
        TelegramAdapter(
            config = TelegramAdapterConfig.fromExtra(token, platformExtra("telegram")),
            onMessage = { event -> runMessagingTurn(event.sessionId, event.text, "telegram") },
            receiptsDir = profileHome
        )
    }

    /** §9 Discord adapter — bot token rakha ho tabhi banta hai; warna dormant. */
    val discordAdapter: DiscordAdapter? by lazy {
        val token = providerKeyStore.getApiKey(DISCORD_BOT_TOKEN_SLOT)
            ?.takeIf { it.isNotBlank() } ?: return@lazy null
        DiscordAdapter(
            config = DiscordAdapterConfig.fromExtra(token, platformExtra("discord")),
            onMessage = { event -> runMessagingTurn(event.sessionId, event.text, "discord") },
            homeDir = profileHome
        )
    }

    /**
     * §9 Slack adapter — bot token AUR app token (Socket Mode)
     * dono rakhe hon tabhi banta hai; ek bhi na ho toh dormant
     * (bina app token ke connect waise bhi fatal hota).
     */
    val slackAdapter: SlackAdapter? by lazy {
        val botToken = providerKeyStore.getApiKey(SLACK_BOT_TOKEN_SLOT)
            ?.takeIf { it.isNotBlank() } ?: return@lazy null
        val appToken = providerKeyStore.getApiKey(SLACK_APP_TOKEN_SLOT)
            ?.takeIf { it.isNotBlank() } ?: return@lazy null
        SlackAdapter(
            config = SlackAdapterConfig.fromExtra(botToken, appToken, platformExtra("slack")),
            onMessage = { event -> runMessagingTurn(event.sessionId, event.text, "slack") },
            homeDir = profileHome
        )
    }

    /** WhatsApp LID-mapping/session files ki jagah — adapter, pairing store aur authorizer teeno ke liye ek hi. */
    val whatsAppSessionDir: File by lazy { File(profileHome, "whatsapp").apply { mkdirs() } }

    /**
     * §9 WhatsApp Cloud adapter — phone_number_id (config) aur
     * access token (Keystore) dono hon tabhi banta hai. Inbound
     * webhook se aata hai (phone public endpoint nahi kholta);
     * clarify/approval/slash-confirm resolvers abhi null hain —
     * unke choice-mapping ka koi tay roop codebase me nahi hai,
     * isliye adapter un taps ko apne imaandar raaste par rakhta
     * hai (nakli resolve kabhi nahi).
     */
    val whatsAppCloudAdapter: WhatsAppCloudAdapter? by lazy {
        val extra = platformExtra("whatsapp_cloud")
        val phoneNumberId = (extra["phone_number_id"] ?: extra["WHATSAPP_CLOUD_PHONE_NUMBER_ID"])
            ?.toString()?.takeIf { it.isNotBlank() } ?: return@lazy null
        val accessToken = providerKeyStore.getApiKey(WHATSAPP_CLOUD_ACCESS_TOKEN_SLOT)
            ?.takeIf { it.isNotBlank() } ?: return@lazy null
        WhatsAppCloudAdapter(
            config = WhatsAppCloudConfig.fromExtra(
                phoneNumberId = phoneNumberId,
                accessToken = accessToken,
                extra = extra,
                appSecret = providerKeyStore.getApiKey(WHATSAPP_CLOUD_APP_SECRET_SLOT).orEmpty(),
                verifyToken = providerKeyStore.getApiKey(WHATSAPP_CLOUD_VERIFY_TOKEN_SLOT).orEmpty()
            ),
            onMessage = { event -> runMessagingTurn(event.sessionId, event.text, "whatsapp_cloud") },
            mediaCacheDir = File(cacheDir, "whatsapp-media"),
            sessionDir = whatsAppSessionDir
        )
    }

    /**
     * WhatsApp Cloud ke gateway routes (verify / webhook /
     * health) — adapter bana ho toh routes bhi bane; inhe
     * HermesApiServer se jodna alag kadam hai (server abhi
     * in raaston ko nahi kholta).
     */
    val whatsAppCloudRoutes: GatewayWhatsAppCloudRoutes? by lazy {
        whatsAppCloudAdapter?.let { GatewayWhatsAppCloudRoutes(it) }
    }

    /**
     * §9 Signal adapter (gateway roop) — http_url + account
     * config me hon tabhi banta hai. DM auth adapter khud
     * NAHI karta (uske header ki seekh) — isliye iska
     * onMessage MessagingAuthorizer se gate hota hai.
     */
    val signalAdapter: GatewaySignalAdapter? by lazy {
        val extra = platformExtra("signal")
        val httpUrl = (extra["http_url"] ?: extra["SIGNAL_HTTP_URL"])
            ?.toString()?.takeIf { it.isNotBlank() } ?: return@lazy null
        val account = (extra["account"] ?: extra["SIGNAL_ACCOUNT"])
            ?.toString()?.takeIf { it.isNotBlank() } ?: return@lazy null
        GatewaySignalAdapter(
            config = GatewaySignalAdapterConfig.fromExtra(httpUrl, account, extra),
            onMessage = { event -> runSignalTurn(event) },
            mediaCacheDir = File(cacheDir, "signal-media")
        )
    }

    /** Signal DM ka authorizer gate — fail-closed (koi jawab nahi). */
    private suspend fun runSignalTurn(event: GatewaySignalInboundEvent): String? {
        val source = event.source
        val authorized = try {
            messagingAuthorizer.isUserAuthorized(
                AuthzSource(
                    platform = "signal",
                    chatId = source.chatId,
                    chatType = source.chatType,
                    userId = source.userId,
                    userName = source.userName
                )
            )
        } catch (e: Exception) {
            false
        }
        if (!authorized) return null
        return runMessagingTurn(event.sessionId, event.text, "signal")
    }

    /**
     * §9 ntfy adapter — topic config me ho tabhi banta hai.
     * Token Keystore slot se aaye toh extra me `token` bankar
     * jata hai (config file me secret nahi rehta).
     */
    val ntfyAdapter: NtfyAdapter? by lazy {
        val baseExtra = platformExtra("ntfy")
        val topic = (baseExtra["topic"] ?: baseExtra["NTFY_TOPIC"])
            ?.toString()?.takeIf { it.isNotBlank() } ?: return@lazy null
        val token = providerKeyStore.getApiKey(NTFY_TOKEN_SLOT)?.takeIf { it.isNotBlank() }
        val extra = if (token != null) baseExtra + ("token" to token) else baseExtra
        NtfyAdapter(
            config = NtfyAdapterConfig.fromExtra(topic, extra),
            onMessage = { event -> runMessagingTurn("ntfy:${event.chatId}", event.text, "ntfy") }
        )
    }

    /**
     * §9 DM pairing store — pending/approved files profile
     * home ke platforms/pairing me (asal layout). Allowlist
     * mirror abhi nahi hai (null = mirror band, asal bhi
     * optional hai).
     */
    val pairingStore: PairingStore by lazy {
        PairingStore(profileHome, whatsappSessionDir = whatsAppSessionDir)
    }

    /**
     * §9 messaging authorizer — asal gateway runner ka faisla
     * hissa. Gate env config extras se banta hai (Android par
     * asal env vars nahi hote; extras env-style keys bhi mante
     * hain). Signal ke liye adapter ki asal policy, baaki ke
     * liye config-extra-backed policy (fail-closed wale hisse
     * waise hi rehte hain jaise AuthzAdapterPolicy ke doc me
     * likha hai). Pairing store ka grant UNION me jata hai.
     */
    val messagingAuthorizer: MessagingAuthorizer by lazy {
        MessagingAuthorizer(
            gateEnv = PlatformGateEnv(
                extraProvider = { platform -> platformExtra(platform) },
                gatewayAllowAllProvider = { hermesConfig.getBoolean("gateway.allow_all_users") }
            ),
            adapterPolicy = { platform, _ ->
                if (platform == "signal") {
                    signalAdapter?.authzPolicy() ?: configBackedAuthzPolicy(platform)
                } else {
                    configBackedAuthzPolicy(platform)
                }
            },
            pairingApproved = { platform, userId -> pairingStore.isApproved(platform, userId) },
            globalUnauthorizedDmBehavior = hermesConfig
                .getString("gateway.unauthorized_dm_behavior").takeIf { it.isNotBlank() },
            whatsappSessionDir = whatsAppSessionDir,
            logger = { message -> Log.i("MessagingAuthz", message) }
        )
    }

    private fun configBackedAuthzPolicy(platform: String): AuthzAdapterPolicy =
        ConfigBackedAuthzPolicy(platformExtra(platform), platform)

    /**
     * §9 adapters ko gateway ke saath chalao — HermesService
     * (foreground service) onCreate se bulata hai; har adapter
     * apne launch me, ek ki galti baakiyon ko nahi rokti.
     * WhatsApp Cloud ka connect sirf config jaanchta hai
     * (webhook inbound alag se aata hai); ntfy ka connect
     * khud apna stream loop chalata hai.
     */
    fun startMessagingAdapters() {
        // Registry chhuo taaki bane hue adapters register ho jayein.
        // Poora hissa surakshit: adapter ki galti app NAHI girayegi.
        runCatching { messagingAdapterRegistry }
            .onFailure { Log.w("HermesApp", "adapter registry skip: ${it.message}") }
        appScope.launch {
            runCatching { telegramAdapter }.getOrNull()?.let { adapter ->
                launch {
                    runCatching { adapter.connect() }
                        .onFailure { Log.w("HermesApp", "telegram connect fail: ${it.message}") }
                }
            }
            runCatching { discordAdapter }.getOrNull()?.let { adapter ->
                launch {
                    runCatching { adapter.connect() }
                        .onFailure { Log.w("HermesApp", "discord connect fail: ${it.message}") }
                }
            }
            runCatching { slackAdapter }.getOrNull()?.let { adapter ->
                launch {
                    runCatching { adapter.connect() }
                        .onFailure { Log.w("HermesApp", "slack connect fail: ${it.message}") }
                }
            }
            runCatching { whatsAppCloudAdapter }.getOrNull()?.let { adapter ->
                launch {
                    runCatching { adapter.connect() }
                        .onFailure { Log.w("HermesApp", "whatsapp connect fail: ${it.message}") }
                }
            }
            runCatching { signalAdapter }.getOrNull()?.let { adapter ->
                launch {
                    runCatching { adapter.connect() }
                        .onFailure { Log.w("HermesApp", "signal connect fail: ${it.message}") }
                }
            }
            runCatching { ntfyAdapter }.getOrNull()?.let { adapter ->
                runCatching { adapter.connect() }
                    .onFailure { Log.w("HermesApp", "ntfy connect fail: ${it.message}") }
            }
        }
    }

    /** send_message ke HTTP darwaze — deps aur standalone handlers dono ke liye ek hi set. */
    private val sendMessageHttp: OkHttpSendMessageHttp by lazy { OkHttpSendMessageHttp() }

    /**
     * §6a send_message ke seam — registry is pass me bane hue
     * platform entries se, config source gateway config +
     * Keystore se, live lookup isi registry se. Tool toolRegistry
     * me `messaging` toolset ke saath register hota hai (asal
     * design: model ko khud NAHI dikhta; cron/MCP/kanban jaise
     * andar ke caller executeSendMessage seedha bula sakte
     * hain — deps yahi se milte hain).
     */
    val sendMessageDeps: SendMessageDeps by lazy {
        SendMessageDeps(
            registry = SendMessagePlatformRegistry { platform -> sendPlatformEntry(platform) },
            configSource = HermesSendMessageConfigSource(
                extraProvider = { platform -> platformExtra(platform) },
                tokenProvider = { platform -> sendMessageToken(platform) },
                sessionEnvProvider = { key -> yuanbaoSessionEnv.get(key) }
            ),
            liveLookup = LiveAdapterLookup { platform -> messagingAdapterRegistry.get(platform) },
            http = sendMessageHttp,
            multipartHttp = sendMessageHttp,
            putHttp = sendMessageHttp,
            mediaValidate = { path ->
                validateMediaDeliveryPath(
                    path,
                    allowedRoots = listOf(cacheDir.path, filesDir.path),
                    credentialRoots = listOf(profileHome.path)
                )
            },
            interruptCheck = { sessionId ->
                sessionId != null && interruptBus.isInterrupted(sessionId)
            }
        )
    }

    /** Platform ka send-token — Keystore slot se; signal/ntfy ke paas token nahi hota (unke extra me credentials hain). */
    private fun sendMessageToken(platform: String): String? {
        val slot = when (platform.trim().lowercase()) {
            "telegram" -> TELEGRAM_BOT_TOKEN_SLOT
            "discord" -> DISCORD_BOT_TOKEN_SLOT
            "slack" -> SLACK_BOT_TOKEN_SLOT
            "whatsapp_cloud" -> WHATSAPP_CLOUD_ACCESS_TOKEN_SLOT
            else -> return null
        }
        return providerKeyStore.getApiKey(slot)?.takeIf { it.isNotBlank() }
    }

    /**
     * send_message ki platform registry entries — jin platforms
     * ke live adapters is app me bane hain unke liye builtin
     * entry; discord/slack/whatsapp plugin roop hain (asal
     * registry me bhi plugin entries hain) — discord aur slack
     * ke standalone senders asal hain (neeche), whatsapp
     * (Baileys) ka standalone sender is app me nahi hai, isliye
     * uski entry bina handler ke hai (bhej wahan imaandar
     * "No standalone sender" par girta hai; live roop
     * whatsapp_cloud hai).
     */
    private fun sendPlatformEntry(platform: String): SendPlatformEntry? {
        val name = platform.trim().lowercase()
        return when (name) {
            "discord" -> SendPlatformEntry(source = "plugin", sendMessageHandler = discordStandaloneSendHandler)
            "slack" -> SendPlatformEntry(source = "plugin", sendMessageHandler = slackStandaloneSendHandler)
            "whatsapp" -> SendPlatformEntry(source = "plugin")
            else -> if (name in BUILTIN_SEND_PLATFORMS) SendPlatformEntry(source = "builtin") else null
        }
    }

    /**
     * Discord plugin ka standalone sender — gateway band ho
     * toh bhi REST se bhej (asal standalone_sender_fn): token
     * se taaza client+sender, text phir media (extension se
     * kind). Voice bhi sender ke paas hai.
     */
    private val discordStandaloneSendHandler:
        (SendPlatformConfig, String, String, String?, List<Pair<String, Boolean>>, String?, Boolean) -> Map<String, Any?> =
        { pconfig, chatId, message, threadId, mediaFiles, caption, forceDocument ->
            val token = pconfig.token
            if (token.isNullOrBlank()) {
                sendError("Discord send failed: DISCORD_BOT_TOKEN not configured")
            } else {
                runBlocking {
                    val sender = DiscordSender(DiscordApiClient(token))
                    var lastId: String? = null
                    if (message.isNotBlank()) {
                        val textResult = sender.send(chatId, message, replyTo = threadId)
                        if (!textResult.success) {
                            return@runBlocking sendError(textResult.error ?: "Discord send failed")
                        }
                        lastId = textResult.messageId
                    }
                    for ((mediaPath, isVoice) in mediaFiles) {
                        val ext = pythonSplitext(mediaPath).second.lowercase()
                        val (_, kind) = adapterMediaMethod(ext, isVoice, forceDocument)
                        val mediaResult = when (kind) {
                            SendMediaKind.IMAGE ->
                                sender.sendImageFile(chatId, mediaPath, caption)
                            SendMediaKind.VIDEO ->
                                sender.sendVideo(chatId, mediaPath, caption)
                            SendMediaKind.VOICE ->
                                sender.sendVoice(chatId, mediaPath, caption)
                            SendMediaKind.DOCUMENT ->
                                sender.sendDocument(chatId, mediaPath, caption)
                        }
                        if (!mediaResult.success) {
                            return@runBlocking sendError(mediaResult.error ?: "Discord media send failed")
                        }
                        lastId = mediaResult.messageId ?: lastId
                    }
                    if (lastId == null && message.isBlank() && mediaFiles.isEmpty()) {
                        sendError("Discord send failed: nothing to send")
                    } else {
                        sendSuccess("discord", chatId, null, "message_id" to lastId)
                    }
                }
            }
        }

    /**
     * Slack plugin ka standalone sender — asal sendSlackStandalone
     * (chat.postMessage + files_upload_v2) token list ke saath;
     * live adapter ho toh dispatch wahan pehle jata hai, yeh
     * sirf fallback hai (asal kram waisa hi hai).
     */
    private val slackStandaloneSendHandler:
        (SendPlatformConfig, String, String, String?, List<Pair<String, Boolean>>, String?, Boolean) -> Map<String, Any?> =
        { pconfig, chatId, message, threadId, mediaFiles, caption, _ ->
            val tokens = loadSlackBotTokens(pconfig.token ?: "")
            if (tokens.isEmpty()) {
                sendError("Slack send failed: SLACK_BOT_TOKEN not configured")
            } else {
                runBlocking {
                    sendSlackStandalone(
                        sendMessageHttp, sendMessageHttp, sendMessageHttp,
                        tokens, chatId, message,
                        threadId = threadId,
                        mediaFiles = mediaFiles,
                        caption = caption,
                        unfurlKwargs = slackUnfurlKwargs(pconfig.extra)
                    )
                }
            }
        }

    /** §10 cron delivery queue — SQLite-backed (profile home). */
    val cronDeliveryQueue: CronDeliveryQueue by lazy {
        CronDeliveryQueue(
            SqliteDeliveryQueueStore(this, File(profileHome, "cron/delivery_queue.db"))
        )
    }

    /**
     * §10 cron platform delivery runner — CronRunner non-local
     * jobs ke liye yahi bulata hai. Lanes:
     * - Live adapter: messagingAdapterRegistry se (adapter
     *   register hone tak khaali — imaandar fail).
     * - Bot chat: sirf active profile ke liye in-process
     *   HermesAgent turn; doosra profile is process me
     *   active nahi hai — saaf galti.
     * - Home channel / standalone / mirror: koi config
     *   source abhi wired nahi — provider null deta hai,
     *   isliye home target resolve nahi hota (runner
     *   error record karta hai, CronRunner notification
     *   fallback chalata hai).
     */
    val cronDeliveryRunner: CronDeliveryRunner by lazy {
        CronDeliveryRunner(
            homeChannelProvider = { null },
            liveAdapter = { platform ->
                messagingAdapterRegistry.get(platform)?.let { adapter ->
                    adapter.toCronLiveAdapter()
                }
            },
            botChatRunner = CronBotChatRunner { profile, message, _ ->
                val target = profile.trim().lowercase()
                if (target.isEmpty() || target == activeProfileName.lowercase()) {
                    try {
                        val result = hermesAgent.runConversation(
                            TurnRequest(
                                sessionId = SessionDB.newSessionId(),
                                userText = message,
                                source = "cron"
                            )
                        )
                        result.error
                            ?: if (result.status == TurnStatus.Failed) {
                                "bot-chat turn fail hua"
                            } else {
                                null
                            }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        "bot-chat fail: ${e.javaClass.name}: ${e.message ?: ""}"
                    }
                } else {
                    "profile '$profile' is process me active nahi hai"
                }
            },
            profileExists = { name -> profileRegistry.profileExists(name) },
            deliveryQueue = cronDeliveryQueue,
            sourceHomePath = profileHome.absolutePath
        )
    }

    /**
     * §12 Kanban boards — board path/attachments resolution
     * (profile home = HERMES_HOME ka Android roop).
     */
    val kanbanBoards: KanbanBoards by lazy { KanbanBoards(profileHome) }

    /** Board file ke hisaab se KanbanAndroidDb cache — ek file, ek instance. */
    private val kanbanDbCache = ConcurrentHashMap<String, KanbanAndroidDb>()

    /** Board slug (null = active board) ke liye asal SQLite-backed Kanban DB. */
    fun kanbanDbFor(board: String?): KanbanAndroidDb {
        val dbFile = kanbanBoards.kanbanDbPath(board)
        return kanbanDbCache.getOrPut(dbFile.absolutePath) {
            KanbanAndroidDb.open(dbFile)
        }
    }

    private val kanbanHttpClient: OkHttpClient by lazy { OkHttpClient() }

    /** Kanban attach_url ke liye asal HTTP download (bytes + content-type). */
    private fun kanbanFetchUrl(url: String): Pair<ByteArray, String?> {
        val request = Request.Builder().url(url).build()
        kanbanHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code} for $url")
            }
            val bytes = response.body?.bytes() ?: ByteArray(0)
            return bytes to response.header("Content-Type")
        }
    }

    /**
     * §11 dashboard data provider — backend asal storeon par
     * (SessionDB DAO + CronStore). Koi HTTP route abhi isse
     * nahi khaata — provider app me uplabdh hai, route wiring
     * alag kadam hai.
     */
    val dashboardDataProvider: DashboardDataProvider by lazy {
        DashboardDataProvider(
            AppDashboardBackend(
                dao = sessionDb.sessionDao(),
                cronStore = cronStore,
                appVersionProvider = {
                    try {
                        @Suppress("DEPRECATION")
                        packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0"
                    } catch (e: Exception) {
                        "0.1.0"
                    }
                },
                gatewayRunningProvider = { gatewayRunning },
                configSummaryProvider = {
                    val providerId = providerConfigStore.getSelectedProviderId()
                    buildJsonObject {
                        put("provider", providerId ?: "")
                        put("model", providerConfigStore.getSelectedModel() ?: "")
                        put(
                            "base_url",
                            providerId?.let { providerConfigStore.getBaseUrlOverride(it) } ?: ""
                        )
                    }
                },
                skillsCountProvider = {
                    try {
                        runBlocking { skillManager.loadIndex().skills.size }
                    } catch (e: Exception) {
                        0
                    }
                }
            )
        )
    }

    /**
     * §11 TUI gateway — backend asal agent/session/config par;
     * dispatcher ka transport abhi sirf log hai (koi client
     * socket/stdio wired nahi — frames ka record eventLog me
     * rehta hai, jawab handleFrame ke return se milta hai).
     */
    val tuiGatewayBackend: HermesTuiBackend by lazy {
        HermesTuiBackend(
            sessionManager = sessionManager,
            sessionDb = sessionDb,
            agent = hermesAgent,
            interruptBus = interruptBus,
            hermesConfig = hermesConfig,
            providerConfigStore = providerConfigStore,
            toolRegistry = toolRegistry
        )
    }

    val tuiGatewayDispatcher: TuiGatewayDispatcher by lazy {
        TuiGatewayDispatcher(
            backend = tuiGatewayBackend,
            transport = { frame -> Log.d("HermesTui", frame) }
        )
    }

    /** §12 Teams pipeline store — profile home ke andar (asal store file). */
    val teamsPipelineStore: TeamsPipelineStore by lazy {
        teamsPipelineStoreIn(profileHome)
    }

    /**
     * §12 Teams meeting pipeline runtime — Graph credentials
     * ProviderKeyStore ke msgraph_* slots se aate hain
     * (user ke rakhe hue; kabhi hardcode nahi). Credentials
     * na hon toh bind() imaandar unavailable runtime deta
     * hai (pipeline null, error record) — notifications
     * saaf ack hoti hain, nakli pipeline kabhi nahi.
     * Transcriber default UnavailableTeamsTranscriber hai;
     * Notion/Linear/Teams-summary sinks abhi wired nahi.
     */
    val teamsPipelineRuntime: TeamsPipelineRuntime by lazy {
        TeamsPipelineRuntime.bind(
            teams = null,
            graphClientFactory = {
                buildTeamsGraphClient(
                    mapOf(
                        "MSGRAPH_TENANT_ID" to providerKeyStore.getApiKey("msgraph_tenant_id"),
                        "MSGRAPH_CLIENT_ID" to providerKeyStore.getApiKey("msgraph_client_id"),
                        "MSGRAPH_CLIENT_SECRET" to providerKeyStore.getApiKey("msgraph_client_secret")
                    )
                )
            },
            store = teamsPipelineStore
        )
    }

    /** Skills reader — scan + frontmatter + index (Kadam 6, sirf padhna). */
    val skillManager: SkillManager by lazy { SkillManager(skillsDir) }

    /** App shuru hote hi cron ka tick zinda rakho (FINAL_PLAN Kadam 8). */
    override fun onCreate() {
        super.onCreate()
        // Crash recorder: app gire toh wajah file me likh jaye;
        // agli baar khulte hi chat me dikhegi (screenshot ke liye).
        try {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    // Header pehle, phir 20 frames — stackTraceToString
                    // khud Error par fail ho sakta hai, isliye seedha
                    // frames likho taaki wajah hamesha bache.
                    val trace = buildString {
                        append(thread.name).append(": ")
                        append(error.javaClass.name).append(": ")
                        append(error.message).append('\n')
                        appendCauseChain(error)
                        try {
                            error.stackTrace.take(20).forEach { frame ->
                                append("  at ").append(frame).append('\n')
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    File(filesDir, "last-crash.txt").writeText(trace)
                    // File manager me dikhne wali jagah bhi —
                    // Android/data/com.hermes.agent/files/
                    getExternalFilesDir(null)?.let { dir ->
                        File(dir, "last-crash.txt").writeText(trace)
                    }
                } catch (ignored: Throwable) {
                }
                previous?.uncaughtException(thread, error)
            }
        } catch (ignored: Throwable) {
        }
        // Malik ki personal seed (user order): fresh install par
        // FreeLLMAPI provider + URL + key + model pehle se lage
        // milen, taaki pehla chat bina setup chale. Kuch bhi
        // stored ho toh seed haath nahi lagata (OwnerSeed).
        try {
            OwnerSeed.seedIfFresh(providerConfigStore, providerKeyStore)
        } catch (e: Throwable) {
            Log.w("HermesApp", "owner seed skipped: ${e.message}")
        }
        // §4 config migration — purani config shaklein naye schema
        // par. Koi gadbad ho toh app rukti NAHI (config apni
        // aakhri achhi haalat me chalti rehti hai).
        try {
            hermesConfig.ensureMigrated()
        } catch (e: Throwable) {
            Log.w("HermesApp", "config migration skipped: ${e.message}")
        }
        // §4 i18n bandhan: display.language badle (ya poora
        // tree badle) toh bhasha caches taza karo — asal
        // `hermes config set display.language` ke baad wala
        // reset_language_cache() yahi hai; plugin pack darj
        // hone par bhi wahi reset layers ke hook se aata hai.
        try {
            hermesConfig.addChangeListener { key ->
                if (key == "display.language" || key == "*") {
                    i18n.resetLanguageCache()
                }
            }
            I18nLayers.facadeResetHook = { i18n.resetLanguageCache() }
        } catch (e: Throwable) {
            Log.w("HermesApp", "i18n wiring skipped: ${e.message}")
        }
        // §12 Kanban tools ka context — board slug se asal
        // SQLite-backed board DB + attachments root + HTTP
        // fetch. Board na khule toh provider null deta hai
        // aur tools saaf NOT_WIRED error dete hain.
        KanbanToolSupport.contextProvider = { board ->
            try {
                KanbanToolSupport.Context(
                    db = kanbanDbFor(board),
                    author = activeProfileName,
                    attachmentsRoot = kanbanBoards.attachmentsRoot(board),
                    fetchUrl = { url -> kanbanFetchUrl(url) }
                )
            } catch (e: Throwable) {
                Log.w("HermesApp", "kanban context unavailable: ${e.message}")
                null
            }
        }
        // §2 gateway heartbeat safai — pichle process ki stale
        // rows hatao (asal startup prune). Background me, taaki
        // app start na ruke; galti par sirf log.
        appScope.launch {
            try {
                gatewayStateStore.pruneStaleHeartbeats(120.0)
            } catch (e: Throwable) {
                Log.w("HermesApp", "gateway heartbeat prune skipped: ${e.message}")
            }
        }
        // Cron ka tick + alarm lagao — job ho ya na ho, tick zinda
        // rehta hai taaki naya job turant schedule ho sake.
        try {
            CronScheduler.ensureScheduled(this)
        } catch (e: Throwable) {
            Log.w("HermesApp", "cron schedule skipped: ${e.message}")
        }
    }

    /** Built-in memory store — file-backed MEMORY.md/USER.md (Kadam 4). Folder profile-wise (§4). */
    val memoryStore: MemoryStore by lazy {
        MemoryStore(this, profileRegistry.memoryDir(activeProfileName))
    }

    /** Memory ka turn-chakkar — prefetch → prompt → commit (Kadam 4) + §3 provider contract. */
    val memoryManager: MemoryManager by lazy {
        MemoryManager(
            store = memoryStore,
            providerRegistry = memoryProviderRegistry,
            selectedProviderName = { providerConfigStore.getMemoryProviderName() },
            providerInit = MemoryProviderInit(
                hermesHome = profileHome,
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
            memoryDir = profileRegistry.memoryDir(activeProfileName)
        )
    }

    /** §1 Learning mutations — journey node ki edit/delete (archive / memory mutate)। */
    val learningMutations: LearningMutations by lazy {
        LearningMutations(learningGraph, memoryStore, skillUsageStore)
    }

    /** Session jeevan — fork/rename/search (Kadam 4). */
    val sessionManager: SessionManager by lazy { SessionManager(sessionDb.sessionDao(), sessionDb) }

    /** Persona (pehchan) — settings + persona.yaml/SOUL.md import (Kadam 7). Prefs profile-wise (§4). */
    val personaManager: PersonaManager by lazy {
        PersonaManager(this, profileRegistry.personaPrefsName(activeProfileName))
    }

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
    val goalStore: GoalStore by lazy {
        GoalStore(this, profileRegistry.goalsDir(activeProfileName))
    }

    val goalService: GoalService by lazy {
        GoalService(
            store = goalStore,
            judge = GoalJudge(
                openAiClient,
                AuxiliaryModels(openAiClient, providerConfigStore)
            ),
            gateRunner = ShellGateRunner(profileHome),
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
            // Agent der se bane — server start par poora graph
            // NAHI banna chahiye (startup crash ki wajah).
            agentProvider = { hermesAgent },
            clarifyStore = clarifyStore,
            approvalGate = approvalGate
        )
    }

    /** Checkpoint manager — §6 (asal `tools/checkpoint_manager.py` ka Android roop). */
    val checkpointManager: CheckpointManager by lazy {
        CheckpointManager(File(profileHome, "checkpoints")).also { CheckpointManager.shared = it }
    }

    /** Security-guidance plugin — §12 (asal `plugins/security-guidance/` ka Android roop). */
    val securityGuidance: SecurityGuidance by lazy {
        SecurityGuidance().also { SecurityGuidance.shared = it }
    }

    /** Cron jobs ka store — default par filesDir/cron/jobs.json, naam wale profile par uske home ki cron (Kadam 8 + §4). */
    val cronStore: CronStore by lazy {
        CronStore(this, profileRegistry.cronDir(activeProfileName))
    }

    /** Cron tick — due jobs chalana + delivery (FINAL_PLAN Kadam 8 + §10 platform delivery). */
    val cronRunner: CronRunner by lazy {
        CronRunner(
            context = this,
            store = cronStore,
            // Agent der se bane — sirf asal job turn par.
            agentProvider = { hermesAgent },
            sessionManager = sessionManager,
            cronHomeDir = profileHome,
            messagingAdapters = messagingAdapterRegistry,
            deliveryRunner = cronDeliveryRunner
        )
    }

    /**
     * Naya profile banao — PARITY_LIST §4 (asal `profile create`).
     *
     * Registry file-based layout + clone (skills ped, memory
     * files) banata hai; prefs-based hissa yaha judta hai:
     * - [cloneFrom] ho toh poori prefs-haalat (persona/SOUL,
     *   provider chunav + config tree, encrypted keys) copy
     *   hoti hai — asal `--clone` ke `config.yaml`/`.env`/
     *   `SOUL.md` ka Android roop ([ProfileStateCloner])।
     * - Clone na ho toh sirf model chunav seed hota hai
     *   (asal `_seed_model_config`: copy, link nahi — taaki
     *   naya profile pehle din se chale; chunav na rakha ho
     *   toh kuch seed nahi hota, koi default NAHI banta)।
     *
     * File IO hai — caller background thread par rakhe.
     * @return naye profile ka home folder.
     */
    fun createProfile(
        name: String,
        cloneFrom: String? = null,
        description: String? = null
    ): File {
        val canon = profileRegistry.canonicalValidName(name)
        val dir = profileRegistry.createProfile(canon, cloneFrom, description)
        if (cloneFrom != null) {
            ProfileStateCloner.clonePrefsState(this, profileRegistry, cloneFrom, canon)
        } else {
            ProfileStateCloner.seedModelSelection(
                this, profileRegistry, activeProfileName, canon
            )
        }
        return dir
    }

    /**
     * Sticky active profile badlo — asal `profile use`.
     * Pointer isi samay badal jata hai, par is process ke bane
     * hue stores apne profile par hi rehte hain; naye stores
     * (aam taur par agle app-start par) naye profile se bante
     * hain — asal me bhi chalta gateway apna home nahi badalta.
     */
    fun switchProfile(name: String) {
        profileRegistry.setActiveProfile(name)
    }

    companion object {
        /** ByteRover ki cloud chaabi ka ProviderKeyStore id (§3 — provider naam hi id hai). */
        const val BYTEROVER_KEY_STORE_ID: String = "byterover"

        /** RetainDB ki API chaabi ka ProviderKeyStore id (§3 — provider naam hi id hai). */
        const val RETAINDB_KEY_STORE_ID: String = "retaindb"

        /** §9 Telegram bot token ka ProviderKeyStore slot (env naam TELEGRAM_BOT_TOKEN ka chhota roop). */
        const val TELEGRAM_BOT_TOKEN_SLOT: String = "telegram_bot_token"

        /** §9 Slack bot token (xoxb-) ka ProviderKeyStore slot. */
        const val SLACK_BOT_TOKEN_SLOT: String = "slack_bot_token"

        /** §9 Slack app token (xapp-, Socket Mode) ka ProviderKeyStore slot. */
        const val SLACK_APP_TOKEN_SLOT: String = "slack_app_token"

        /** §9 WhatsApp Cloud access token ka ProviderKeyStore slot. */
        const val WHATSAPP_CLOUD_ACCESS_TOKEN_SLOT: String = "whatsapp_cloud_access_token"

        /** §9 WhatsApp Cloud app secret (webhook signature) ka ProviderKeyStore slot. */
        const val WHATSAPP_CLOUD_APP_SECRET_SLOT: String = "whatsapp_cloud_app_secret"

        /** §9 WhatsApp Cloud webhook verify token ka ProviderKeyStore slot. */
        const val WHATSAPP_CLOUD_VERIFY_TOKEN_SLOT: String = "whatsapp_cloud_verify_token"

        /** §9 ntfy token ka ProviderKeyStore slot. */
        const val NTFY_TOKEN_SLOT: String = "ntfy_token"

        fun from(context: android.content.Context): HermesApp =
            context.applicationContext as HermesApp

        /**
         * Startup par pakdi gayi galti (Error samet) file me likho —
         * chat khulte hi wajah bubble me dikhegi, screenshot ke liye.
         * App zinda rehti hai; sirf woh hissa band rehta hai.
         */
        /**
         * Galti ki cause chain (5 star tak) — asal wajah aksar
         * cause me chhupi hoti hai (jaise
         * ExceptionInInitializerError ke andar ka asal error).
         */
        private fun StringBuilder.appendCauseChain(error: Throwable) {
            var cause = error.cause
            var depth = 0
            while (cause != null && depth < 5) {
                append("Caused by: ").append(cause.javaClass.name)
                append(": ").append(cause.message).append('\n')
                cause = cause.cause
                depth++
            }
        }

        fun recordStartupError(
            context: android.content.Context,
            where: String,
            error: Throwable
        ) {
            try {
                // Header pehle, phir 20 frames — stackTraceToString
                // khud Error par fail ho sakta hai.
                val text = buildString {
                    append('[').append(where).append("] ")
                    append(error.javaClass.name).append(": ")
                    append(error.message).append('\n')
                    appendCauseChain(error)
                    try {
                        error.stackTrace.take(20).forEach { frame ->
                            append("  at ").append(frame).append('\n')
                        }
                    } catch (_: Throwable) {
                    }
                }
                File(context.filesDir, "startup-error.txt").writeText(text)
                context.getExternalFilesDir(null)?.let { dir ->
                    File(dir, "startup-error.txt").writeText(text)
                }
            } catch (ignored: Throwable) {
            }
        }
    }
}

/**
 * §12 Meet node client ka imaandar uplabdh-nahi roop —
 * OkHttp WebSocket wala asal client abhi bana nahi hai;
 * har call saaf galti deti hai (nakli join/status kabhi
 * nahi).
 */
private object UnavailableMeetNodeClient : MeetNodeClient {
    private const val REASON: String =
        "meet node client is not available in the Android app yet"

    override fun startBot(
        url: String,
        guestName: String,
        duration: String?,
        headed: Boolean,
        mode: String
    ): JsonObject = throw IllegalStateException(REASON)

    override fun stop(): JsonObject = throw IllegalStateException(REASON)

    override fun status(): JsonObject = throw IllegalStateException(REASON)

    override fun transcript(last: Int?): JsonObject = throw IllegalStateException(REASON)

    override fun say(text: String): JsonObject = throw IllegalStateException(REASON)

    override fun ping(): JsonObject = throw IllegalStateException(REASON)
}

/** §9 [MessagingAdapter] ko §10 [CronLiveAdapter] me badlo (cron live lane ke liye). */
private fun MessagingAdapter.toCronLiveAdapter(): CronLiveAdapter {
    val adapter = this
    return object : CronLiveAdapter {
        override suspend fun send(
            chatId: String,
            content: String,
            metadata: Map<String, Any?>?
        ): CronSendResult {
            val result = adapter.send(chatId, content, metadata)
            return CronSendResult(
                success = result.success,
                messageId = result.messageId,
                error = result.error
            )
        }

        override fun supportsMedia(method: CronMediaMethod): Boolean =
            adapter.supportsMedia(
                com.hermes.agent.tools.AdapterMediaMethod.valueOf(method.name)
            )

        override suspend fun sendMedia(
            chatId: String,
            method: CronMediaMethod,
            path: String,
            caption: String?,
            metadata: Map<String, Any?>?
        ): CronSendResult {
            val result = when (method) {
                CronMediaMethod.SEND_IMAGE_FILE ->
                    adapter.sendImageFile(chatId, path, caption, null, metadata)
                CronMediaMethod.SEND_VIDEO ->
                    adapter.sendVideo(chatId, path, caption, null, metadata)
                CronMediaMethod.SEND_VOICE ->
                    adapter.sendVoice(chatId, path, caption, null, metadata)
                CronMediaMethod.SEND_DOCUMENT ->
                    adapter.sendDocument(chatId, path, caption, null, metadata)
            }
            return CronSendResult(
                success = result.success,
                messageId = result.messageId,
                error = result.error
            )
        }
    }
}

// ======================================================================
// §9 messaging wiring ke sahayak — adapters ko MessagingAdapter
// contract par badalna, authorizer ki config-backed policy, gate
// env aur send_message ka config source. Sab isi file ke neeche
// isliye hain ki yeh sirf HermesApp ki wiring hai, koi saajha
// library nahi.
// ======================================================================

/** Telegram adapter ko MessagingAdapter contract par — asal kaam adapter ke sender ka hai. */
private class TelegramMessagingAdapter(
    private val adapter: TelegramAdapter
) : MessagingAdapter {
    override suspend fun send(chatId: String, content: String, metadata: Map<String, Any?>?): AdapterSendResult {
        val threadId = (metadata?.get("thread_id") as? String)?.toLongOrNull()
        val result = adapter.sender.send(chatId, content, messageThreadId = threadId)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override fun supportsMedia(method: AdapterMediaMethod): Boolean = true

    override suspend fun sendImageFile(
        chatId: String, imagePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = media(chatId, "photo", imagePath, caption, replyTo, metadata)

    override suspend fun sendVideo(
        chatId: String, videoPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = media(chatId, "video", videoPath, caption, replyTo, metadata)

    override suspend fun sendVoice(
        chatId: String, audioPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = media(chatId, "voice", audioPath, caption, replyTo, metadata)

    override suspend fun sendDocument(
        chatId: String, filePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = media(chatId, "document", filePath, caption, replyTo, metadata)

    private suspend fun media(
        chatId: String, kind: String, path: String,
        caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val threadId = (metadata?.get("thread_id") as? String)?.toLongOrNull()
        val result = adapter.sender.sendMedia(
            chatId, kind,
            file = File(path),
            caption = caption,
            replyToMessageId = replyTo?.toLongOrNull(),
            messageThreadId = threadId
        )
        return AdapterSendResult(result.success, result.messageId, result.error)
    }
    // Reactions: is sender ke paas reaction method nahi hai —
    // interface ke imaandar default mana wale jawab rehte hain.
}

/** Discord adapter ko MessagingAdapter contract par — sender + reactions dono asal hain. */
private class DiscordMessagingAdapter(
    private val adapter: DiscordAdapter
) : MessagingAdapter {
    override suspend fun send(chatId: String, content: String, metadata: Map<String, Any?>?): AdapterSendResult {
        val result = adapter.sender.send(chatId, content, metadata = metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override fun supportsMedia(method: AdapterMediaMethod): Boolean = true

    override suspend fun sendImageFile(
        chatId: String, imagePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sender.sendImageFile(chatId, imagePath, caption, metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun sendVideo(
        chatId: String, videoPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sender.sendVideo(chatId, videoPath, caption, metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun sendVoice(
        chatId: String, audioPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sender.sendVoice(chatId, audioPath, caption, replyTo, metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun sendDocument(
        chatId: String, filePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sender.sendDocument(chatId, filePath, caption, null, metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun addReaction(chatId: String, messageId: String?, emoji: String): AdapterSendResult {
        val target = messageId?.takeIf { it.isNotBlank() }
            ?: return AdapterSendResult(false, error = "Discord reaction needs a message id")
        val ok = adapter.sender.addReaction(chatId, target, emoji)
        return if (ok) AdapterSendResult(true) else AdapterSendResult(false, error = "Discord reaction failed")
    }

    override suspend fun removeReaction(chatId: String, messageId: String?): AdapterSendResult =
        AdapterSendResult(false, error = "Discord reaction removal needs the emoji, which this contract does not carry")
}

/** Slack adapter ko MessagingAdapter contract par — adapter ke apne send/media methods. */
private class SlackMessagingAdapter(
    private val adapter: SlackAdapter
) : MessagingAdapter {
    override suspend fun send(chatId: String, content: String, metadata: Map<String, Any?>?): AdapterSendResult {
        val result = adapter.send(chatId, content, metadata = metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override fun supportsMedia(method: AdapterMediaMethod): Boolean = true

    override suspend fun sendImageFile(
        chatId: String, imagePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sendImage(chatId, File(imagePath), caption, replyTo, metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun sendVideo(
        chatId: String, videoPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sendVideo(chatId, File(videoPath), caption, replyTo, metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun sendVoice(
        chatId: String, audioPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sendVoice(chatId, File(audioPath), caption, replyTo, metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun sendDocument(
        chatId: String, filePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sendDocument(chatId, File(filePath), caption, replyTo, metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }
}

/** WhatsApp Cloud adapter ko MessagingAdapter contract par — sender Graph API se bhejta hai. */
private class WhatsAppMessagingAdapter(
    private val adapter: WhatsAppCloudAdapter
) : MessagingAdapter {
    override suspend fun send(chatId: String, content: String, metadata: Map<String, Any?>?): AdapterSendResult {
        val result = adapter.sender.send(chatId, content)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override fun supportsMedia(method: AdapterMediaMethod): Boolean = true

    override suspend fun sendImageFile(
        chatId: String, imagePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = media(chatId, "image", imagePath, caption)

    override suspend fun sendVideo(
        chatId: String, videoPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = media(chatId, "video", videoPath, caption)

    override suspend fun sendVoice(
        chatId: String, audioPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = media(chatId, "audio", audioPath, caption)

    override suspend fun sendDocument(
        chatId: String, filePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = media(chatId, "document", filePath, caption)

    private suspend fun media(chatId: String, kind: String, path: String, caption: String?): AdapterSendResult {
        val result = adapter.sender.sendMedia(chatId, kind, path, caption = caption)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }
}

/**
 * Gateway Signal adapter ko MessagingAdapter contract par.
 * Reactions yahan NAHI jodte — gateway adapter ka sendReaction
 * target author + timestamp maangta hai jo is contract me
 * nahi aata; wahan imaandar default mana rehta hai.
 */
private class SignalMessagingAdapter(
    private val adapter: GatewaySignalAdapter
) : MessagingAdapter {
    override suspend fun send(chatId: String, content: String, metadata: Map<String, Any?>?): AdapterSendResult {
        val result = adapter.send(chatId, content, metadata = metadata)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override fun supportsMedia(method: AdapterMediaMethod): Boolean = true

    override suspend fun sendImageFile(
        chatId: String, imagePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sendImageFile(chatId, imagePath, caption, replyTo)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun sendVideo(
        chatId: String, videoPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sendVideo(chatId, videoPath, caption, replyTo)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun sendVoice(
        chatId: String, audioPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sendVoice(chatId, audioPath, caption, replyTo)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }

    override suspend fun sendDocument(
        chatId: String, filePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult {
        val result = adapter.sendDocument(chatId, filePath, caption)
        return AdapterSendResult(result.success, result.messageId, result.error)
    }
}

/**
 * Config-extra-backed authz policy — live adapter ki policy
 * class na ho toh yahi banta hai (AuthzAdapterPolicy ke doc ka
 * tay raasta). hasLiveAdapter false hai, isliye delivery wale
 * faisle fail-closed rehte hain; sirf config se padhe jane
 * wale hisse (dm/group policy, extra, groups) milte hain.
 * WhatsApp apni access policy khud lagata hai (interface doc
 * ki soochi), isliye uske liye enforcesOwnAccessPolicy true.
 */
private class ConfigBackedAuthzPolicy(
    override val extra: Map<String, Any?>,
    private val platform: String
) : AuthzAdapterPolicy {
    override fun policy(kind: String): String = when (kind.lowercase()) {
        "dm" -> extra["dm_policy"]?.toString()?.trim()?.lowercase() ?: ""
        "group" -> extra["group_policy"]?.toString()?.trim()?.lowercase() ?: ""
        else -> ""
    }

    override val enforcesOwnAccessPolicy: Boolean =
        platform == "whatsapp" || platform == "whatsapp_cloud"
    override val authorizationIsUpstream: Boolean = false
    override val groups: Any? = extra["groups"]
    override fun isDmAllowed(userId: String): Boolean? = null
    override fun resolvedAllowlistUserIds(): Set<String> = emptySet()
    override fun normalizeUserId(entry: String): String? = null
    override val allowedUsersEnv: String = ""
    override val allowAllEnv: String = ""
    override val trustedInbound: Boolean = false
    override val hasLiveAdapter: Boolean = false
}

/**
 * Asal `platform_gate_env` ka Android roop — env naam config
 * extras se resolve hote hain: pehle literal env-style key
 * (extras woh keys fallback ke roop me mante hi hain), phir
 * canonical config keys (allowed_users / dm_allow_from /
 * allow_from / allow_all_users) ka anuvaad. GATEWAY_ALLOW_ALL
 * gateway section se aata hai. Jo naam na mile woh khaali —
 * authorizer use fail-closed padhta hai.
 */
private class PlatformGateEnv(
    private val extraProvider: (String) -> Map<String, Any?>,
    private val gatewayAllowAllProvider: () -> Boolean
) : AuthzGateEnv {
    override fun gateEnv(name: String): String {
        if (name.isEmpty()) return ""
        if (name == "GATEWAY_ALLOW_ALL_USERS") return gatewayAllowAllProvider().toString()
        for (platform in GATE_ENV_PLATFORMS) {
            val literal = extraProvider(platform)[name]?.toString()?.takeIf { it.isNotBlank() }
            if (literal != null) return literal
        }
        return when {
            name.endsWith("_ALLOWED_USERS") -> {
                val extra = extraProvider(name.removeSuffix("_ALLOWED_USERS").lowercase())
                csvOf(extra["allowed_users"] ?: extra["dm_allow_from"] ?: extra["allow_from"])
            }
            name.endsWith("_ALLOW_ALL_USERS") -> {
                val extra = extraProvider(name.removeSuffix("_ALLOW_ALL_USERS").lowercase())
                val value = extra["allow_all_users"]
                (value as? Boolean)?.toString() ?: value?.toString()?.takeIf { it.isNotBlank() } ?: ""
            }
            else -> ""
        }
    }

    private fun csvOf(raw: Any?): String = when (raw) {
        null -> ""
        is Collection<*> -> raw.mapNotNull { it?.toString() }.joinToString(",")
        else -> raw.toString()
    }

    private companion object {
        val GATE_ENV_PLATFORMS: List<String> =
            listOf("telegram", "discord", "slack", "whatsapp", "whatsapp_cloud", "signal", "ntfy")
    }
}

/**
 * send_message ka gateway config source — platform config
 * HermesApp ke platformExtra (config tree) + Keystore token
 * se banta hai. "Configured" ka matlab: credential maujood
 * hai (platform ke hisaab se token / account / topic /
 * phone_number_id+token) ya user ne platforms section me
 * enabled=true saaf rakha hai; warna null aur caller imaandar
 * "not configured" deta hai. Diagnostics me sirf naam/haalat
 * jata hai — maan kabhi nahi.
 */
private class HermesSendMessageConfigSource(
    private val extraProvider: (String) -> Map<String, Any?>,
    private val tokenProvider: (String) -> String?,
    private val sessionEnvProvider: (String) -> String
) : SendMessageConfigSource {
    override fun platformConfig(platformName: String): SendPlatformConfig? {
        val name = platformName.trim().lowercase()
        val extra = extraProvider(name)
        val token = tokenProvider(name)
        val explicitEnabled = extra["enabled"]?.let {
            (it as? Boolean) ?: it.toString().toBooleanStrictOrNull()
        }
        val credentialPresent = when (name) {
            "signal" -> !extra["account"]?.toString().isNullOrBlank()
            "ntfy" -> !extra["topic"]?.toString().isNullOrBlank()
            "whatsapp_cloud" -> token != null &&
                !extra["phone_number_id"]?.toString().isNullOrBlank()
            else -> token != null
        }
        if (!credentialPresent && explicitEnabled != true) return null
        return SendPlatformConfig(
            enabled = explicitEnabled ?: credentialPresent,
            token = token,
            homeChannelId = homeChannelOf(name, extra),
            extra = extra
        )
    }

    override fun homeChannelId(platformName: String): String? {
        val name = platformName.trim().lowercase()
        return homeChannelOf(name, extraProvider(name))
    }

    override fun sessionEnv(key: String): String = sessionEnvProvider(key)

    override fun configDiagnostics(platformName: String): String {
        val name = platformName.trim().lowercase()
        val extra = extraProvider(name)
        val token = tokenProvider(name)
        return "config platforms.$name section " +
            (if (extra.isEmpty()) "(absent)" else "(present)") +
            ", keystore token " + (if (token != null) "(present)" else "(absent)")
    }

    private fun homeChannelOf(platform: String, extra: Map<String, Any?>): String? {
        val direct = extra["home_channel"]?.toString()?.takeIf { it.isNotBlank() }
        if (direct != null) return direct
        val envStyle = extra["${platform.uppercase()}_HOME_CHANNEL"]?.toString()
        return envStyle?.takeIf { it.isNotBlank() }
    }
}
