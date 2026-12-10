package com.hermes.agent.surfaces

/**
 * UI surfaces ki registry — PARITY_LIST §11 ke paanchon
 * desktop-surface hisso ka Android naksha ek jagah.
 *
 * Har entry batati hai: asal surface kya thi, Android par uska
 * roop kya hai, woh roop kis file/module me rehta hai, aur kya
 * seema hai. Yeh registry jhooth nahi bolti: jis hisse ka
 * Android saathi hai hi nahi (masalan global shortcut), woh
 * [ShellResponsibility.available] = false ke saath saaf darj
 * hai.
 */

enum class SurfaceForm {
    /** App ki apni native screen. */
    NATIVE_UI,

    /** Process ke andar chalne wala engine (bina screen). */
    IN_PROCESS_ENGINE,

    /** Protocol adapter (JSON-RPC) kisi maujooda dil par. */
    JSON_RPC_ADAPTER,

    /** Jama ki hui jaankari dene wala provider. */
    DATA_PROVIDER,

    /** App khud hi shell hai — uske kaam alag module me. */
    APP_SHELL
}

data class SurfaceInfo(
    val id: String,
    val parityItem: String,
    val originalTech: String,
    val androidCounterpart: String,
    val form: SurfaceForm,
    val module: String,
    val note: String
)

object SurfaceRegistry {
    val surfaces: List<SurfaceInfo> = listOf(
        SurfaceInfo(
            id = "cli-repl",
            parityItem = "CLI REPL (cli.py)",
            originalTech = "Python prompt_toolkit interactive loop",
            androidCounterpart = "ChatActivity (chat screen) + ReplEngine",
            form = SurfaceForm.IN_PROCESS_ENGINE,
            module = "surfaces/ReplEngine.kt, surfaces/ReplHistory.kt, surfaces/ReplComposer.kt",
            note = "Screen app ki chat hai; REPL ki mashin (history, multiline/paste niyam, " +
                "busy-input routing, slash dispatch) engine me hai. Terminal ki sajavat " +
                "(ANSI rang, status bar ki patti) Android par activities sambhalti hain."
        ),
        SurfaceInfo(
            id = "terminal-ui",
            parityItem = "Terminal UI (ui-tui/)",
            originalTech = "TypeScript Ink (React) terminal UI, tui_gateway graahak",
            androidCounterpart = "App ki native screens + TuiTranscriptReducer",
            form = SurfaceForm.NATIVE_UI,
            module = "surfaces/TuiTranscript.kt",
            note = "Ink components ka kaam (events ko transcript/status halat me badalna) " +
                "reducer me hai; rang-roop Android views ka hai. Terminal-only sajavat " +
                "(kitty graphics, mouse tracking) ka Android saathi nahi hai."
        ),
        SurfaceInfo(
            id = "tui-gateway",
            parityItem = "TUI gateway (tui_gateway/)",
            originalTech = "Python JSON-RPC 2.0 backend (stdio/WebSocket)",
            androidCounterpart = "TuiGatewayDispatcher (in-process JSON-RPC adapter)",
            form = SurfaceForm.JSON_RPC_ADAPTER,
            module = "surfaces/TuiGatewayRpc.kt",
            note = "Wahi wire aakaar: request/response, method=event wale frames, seq + " +
                "replay, srq- wale server requests. Method utne jitne backend seam ke " +
                "peeche asal kaam hai; baaki par -32601."
        ),
        SurfaceInfo(
            id = "web-dashboard",
            parityItem = "Web dashboard (web/ + hermes_cli/web_server*.py)",
            originalTech = "FastAPI server + React website",
            androidCounterpart = "App ki screens (MainActivity/ChatActivity/CronJobsActivity) + DashboardDataProvider",
            form = SurfaceForm.DATA_PROVIDER,
            module = "surfaces/DashboardData.kt",
            note = "Website nahi chalti; dashboard ka data (status, sessions, analytics, " +
                "jobs) provider se wahi aakaar me milta hai jo asal /api routes dete the. " +
                "Kuch dashboard hisse (files/git/oauth panne) ke data raaste app me " +
                "alag hisso me hain, is provider me nahi."
        ),
        SurfaceInfo(
            id = "desktop-app",
            parityItem = "Desktop app (apps/desktop, Electron)",
            originalTech = "Electron shell (window, tray, updater, singleton)",
            androidCounterpart = "App khud (Activity + HermesService) + DesktopShell mashin",
            form = SurfaceForm.APP_SHELL,
            module = "surfaces/DesktopShell.kt",
            note = "Window = Activity, tray/background maujudgi = foreground service, " +
                "update = SelfUpdate (GitHub Releases + PackageInstaller). Global " +
                "shortcut jaise desktop-only hisso ka saathi nahi hai."
        )
    )

    fun byId(id: String): SurfaceInfo? = surfaces.firstOrNull { it.id == id }

    fun byParityItem(item: String): SurfaceInfo? = surfaces.firstOrNull { it.parityItem == item }
}

/** Electron shell ki zimmedari -> Android saathi. */
data class ShellResponsibility(
    val desktop: String,
    val android: String,
    val available: Boolean
)

val DesktopShellResponsibilities: List<ShellResponsibility> = listOf(
    ShellResponsibility("Main window", "Activity (ChatActivity) — app ka task", true),
    ShellResponsibility("Single instance lock", "ShellInstanceGuard (heartbeat wala daava)", true),
    ShellResponsibility("Tray icon / background presence", "HermesService foreground notification", true),
    ShellResponsibility("Backend process lifecycle", "App process ke andar hi agent + API server (alag process nahi)", true),
    ShellResponsibility("Auto updater", "SelfUpdate: GitHub Releases jaanch + PackageInstaller (user pakka kare)", true),
    ShellResponsibility("Native notifications", "Android NotificationManager", true),
    ShellResponsibility("Deep links / protocol handlers", "Android intents / app links", true),
    ShellResponsibility("File/folder pickers", "Storage Access Framework (Activity result)", true),
    ShellResponsibility("Window state (size/position)", "Android task/activity halat (OS sambhalta hai)", true),
    ShellResponsibility("Global shortcuts", "Android par aam app ke liye nahi hai", false),
    ShellResponsibility("Menu bar / dock", "Android par nahi hai — app ke andar ke button hi raasta hain", false)
)
