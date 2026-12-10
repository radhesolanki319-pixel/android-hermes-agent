package com.hermes.agent.tools

/**
 * Toolset — FINAL_PLAN Kadam 5.
 *
 * Asal roop: root `toolsets.py` ka `TOOLSETS` dict (notes/tools §2).
 * Ek tool sirf tab model ko dikhta hai jab uska toolset us jagah ke
 * liye chuna gaya ho (asal niyam: "a tool is only exposed if a toolset
 * names it" — tools/AGENTS.md). Isi se alag-alag hisso me alag auzaar
 * dikhenge: API server ko `api_server`, app ki chat screen ko baad me
 * apna set.
 *
 * `check_fn` wala khayal yaha `ToolHandler.isAvailable()` hai — woh
 * reachability/opt-in batata hai, surface nahi (tools/AGENTS.md §
 * "Surface capability is a property of the SESSION").
 */
object Toolsets {
    /** File wale auzaar (read/write/patch/search). */
    const val FILE = "file"

    /** Android phone wale auzaar (torch, battery, ...). */
    const val ANDROID = "android"

    /** Memory wale auzaar. */
    const val MEMORY = "memory"

    /** Skills wale auzaar (Kadam 6 — `skill_view` aur `skills_list` yaha hain). */
    const val SKILLS = "skills"

    /** Cron jobs wale auzaar (`cronjob_manage` — PARITY_LIST §6a). */
    const val CRONJOB = "cronjob"

    /** Session khoj wale auzaar (`session_search` — PARITY_LIST §6a). */
    const val SESSION_SEARCH = "session_search"

    /** Terminal wale auzaar (`terminal` + `process_manage` — PARITY_LIST §6a). */
    const val TERMINAL = "terminal"

    /** Web wale auzaar (`web_search` + `web_extract` — PARITY_LIST §6a; asal toolset naam bhi `web` hai). */
    const val WEB = "web"

    /** Todo wale auzaar (`todo_list` — PARITY_LIST §6a; asal toolset naam bhi `todo` hai). */
    const val TODO = "todo"

    /** Vision wale auzaar (`vision_analyze` — PARITY_LIST §6a; asal toolset naam bhi `vision` hai). */
    const val VISION = "vision"

    /** Image banane wale auzaar (`image_generate` — PARITY_LIST §6a; asal toolset naam bhi `image_gen` hai). */
    const val IMAGE_GEN = "image_gen"

    /** Plugin wale auzaar (`plugins_list` — PARITY_LIST §12, plugin registry ka Android roop). */
    const val PLUGINS = "plugins"

    /** Clarify wale auzaar (`clarify` — PARITY_LIST §6a; asal toolset naam bhi `clarify` hai). */
    const val CLARIFY = "clarify"

    /** Code chalane wale auzaar (`execute_code` — PARITY_LIST §6a; asal toolset naam bhi `code_execution` hai). */
    const val CODE_EXECUTION = "code_execution"

    /** TTS wale auzaar (`text_to_speech` — PARITY_LIST §6a; asal toolset naam bhi `tts` hai). */
    const val TTS = "tts"

    /** Transcription wale auzaar (`transcribe_audio` — PARITY_LIST §6a; asal family `transcription_*` hai). */
    const val TRANSCRIPTION = "transcription"

    /** Disk safai wale auzaar (`disk_cleanup` — PARITY_LIST §12 disk-cleanup plugin ka Android roop). */
    const val DISK_CLEANUP = "disk_cleanup"

    /** Skill manage auzaar (`skill_manage` — PARITY_LIST §6a). */
    const val SKILL_MANAGE = "skill_manage"

    /** Video dekhne wale auzaar (`video_analyze` — PARITY_LIST §6a; asal toolset naam bhi `video` hai). */
    const val VIDEO = "video"

    /** Video banane wale auzaar (`video_generate` + `xai_video_edit`/`xai_video_extend` — PARITY_LIST §6a; asal toolset naam bhi `video_gen` hai). */
    const val VIDEO_GEN = "video_gen"

    /** Kanban wale auzaar (`kanban_*` tools — PARITY_LIST §6a). */
    const val KANBAN = "kanban"

    /** X khoj wala auzaar (`x_search` — PARITY_LIST §6a; asal toolset naam bhi `x_search` hai). */
    const val X_SEARCH = "x_search"

    /** Feishu doc wala auzaar (`feishu_doc_read` — PARITY_LIST §6a; asal toolset naam bhi `feishu_doc` hai). */
    const val FEISHU_DOC = "feishu_doc"

    /** Feishu drive comments wale auzaar (`feishu_drive_*` — PARITY_LIST §6a; asal toolset naam bhi `feishu_drive` hai). */
    const val FEISHU_DRIVE = "feishu_drive"

    /** Yuanbao wale auzaar (`yb_*` — PARITY_LIST §6a; asal toolset naam bhi `hermes-yuanbao` hai). */
    const val YUANBAO = "hermes-yuanbao"

    /** Connections wale auzaar (`manage_connections` — PARITY_LIST §6a; asal toolset naam bhi `connections` hai). */
    const val CONNECTIONS = "connections"

    /** Catalog wale auzaar (`manage_catalog` — PARITY_LIST §6a; asal toolset naam bhi `catalog` hai). */
    const val CATALOG = "catalog"

    /** Delegation wale auzaar (`delegate_task` — PARITY_LIST §1; asal toolset naam bhi `delegation` hai). */
    const val DELEGATION = "delegation"

    /**
     * Desktop GUI wale auzaar (`react_to_message` — PARITY_LIST §6a;
     * asal toolset naam bhi `desktop_ui` hai). Asal me yeh toolset
     * sirf GUI sessions me judta hai (`_load_enabled_toolsets`) —
     * Android roop me app ki chat screen hi GUI surface hai, isliye
     * yeh API_SERVER me hai (tools/AGENTS.md: surface capability
     * session ki property hai — yaha session hamesha app chat hai).
     */
    const val DESKTOP_UI = "desktop_ui"

    /**
     * Computer-use wale auzaar (`computer_use` — PARITY_LIST §6;
     * asal toolset naam bhi `computer_use` hai). Asal me yeh
     * desktop (cua-driver) chalata hai; Android roop me phone ki
     * apni screen accessibility service se chalti hai. App ki
     * chat screen hi GUI surface hai, isliye API_SERVER me hai
     * (desktop_ui wali hi tark).
     */
    const val COMPUTER_USE = "computer_use"

    /**
     * Project wale auzaar (`desktop_project` — PARITY_LIST §11;
     * asal toolset naam bhi `project` hai). Asal me yeh toolset
     * GUI gateway hi fold karta hai (`project` core tools me nahi
     * hai) — Android roop me app hi GUI hai, isliye API_SERVER me
     * hai (desktop_ui wali hi tark).
     */
    const val PROJECT = "project"

    /**
     * Setup wale auzaar (`setup_choose` — PARITY_LIST §6;
     * asal toolset naam bhi `setup` hai). Asal me yeh toolset
     * sirf setup profile ke sessions ko milta hai (setup profile
     * ki `platform_toolsets.cli` soochi: setup, start_chat,
     * connections, no_mcp) — isliye API_SERVER / ALL me NAHI hai;
     * wiring setup session ke liye alag se chunti hai.
     */
    const val SETUP = "setup"

    /**
     * Handoff wala auzaar (`start_chat` — PARITY_LIST §6;
     * asal toolset naam bhi `start_chat` hai). Setup toolset
     * wali hi haalat: sirf setup session ke liye, isliye
     * API_SERVER / ALL me NAHI hai.
     */
    const val START_CHAT = "start_chat"

    /**
     * API server (port 8642) se aane wale turns ko kya dikhe —
     * gateway note ke `_get_platform_tools(user_config, "api_server")`
     * ka Kotlin roop. Abhi saare band toolsets; BAAD ME yaha se
     * platform ke hisaab se chhaant hogi.
     *
     * Kadam 6: `skills` bhi yaha hai — agent loop model ko sirf
     * API_SERVER wale toolsets dikhata hai, aur `skill_view` ke bina
     * model skill kabhi load hi nahi kar payega.
     * PARITY_LIST §6a: `cronjob` aur `session_search` bhi yaha hain —
     * model khud job banaye aur purani baat-cheet khoje.
     * PARITY_LIST §6a (terminal): `terminal` bhi yaha hai — model shell
     * chalaye (sandbox ke andar) aur background processes sambhale.
     * PARITY_LIST §6a (web): `web` bhi yaha hai — model web khoj sake
     * aur page padh sake (keyless rasta; provider plugins §12 baad me).
     * PARITY_LIST §6a (todo): `todo` bhi yaha hai — model apni kaam ki
     * soochi banaye aur sambhale.
     * PARITY_LIST §6a (vision/image): `vision` aur `image_gen` bhi
     * yaha hain — model tasveer dekhe aur tasveer banaye (chune hue
     * provider/model se; 8 image providers §12 baad me).
     * PARITY_LIST §12 (plugins): `plugins` bhi yaha hai — model
     * `plugins_list` se registry ke plugins dekh sake (plugin
     * loader ka Android roop; baaki plugin sansar §12 me 🔨 hai).
     * PARITY_LIST §6a (clarify): `clarify` bhi yaha hai — model
     * beech me user se sawal pooch sake (pending sawal store +
     * API raaste; chat dialog WAITING_UI hai).
     * PARITY_LIST §6a (execute_code): `code_execution` bhi yaha hai —
     * model shell script chalaye (Python/RPC nahi — Android roop).
     * PARITY_LIST §6a (text_to_speech): `tts` bhi yaha hai — model
     * text ko audio file me badle (phone ka built-in engine).
     * PARITY_LIST §6a (transcription): `transcription` bhi yaha hai —
     * model audio file ko text me badle (cloud rasta; local nahi).
     * PARITY_LIST §12 (disk-cleanup): `disk_cleanup` bhi yaha hai —
     * model app ki storage haalat dekhe aur sirf app ke cache/temp
     * folders saaf kare (user files ko haath nahi).
     * PARITY_LIST §6a (video): `video` bhi yaha hai — model video
     * dekhe aur uske baare me sawal ka jawab de (chune hue
     * video-capable model se; video_generate family §6a me 🔨 hai).
     * PARITY_LIST §6a (video_gen): `video_gen` bhi yaha hai — model
     * video banaye (chune hue provider ke OpenAI-compatible /videos
     * route se) aur xAI chuna ho toh video edit/extend kare
     * (video_gen plugin providers §12 baad me).
     * PARITY_LIST §1 (delegation): `delegation` bhi yaha hai — model
     * apne chhote agents bana kar kaam baant sake (child ka apna
     * session/context; parent ko sirf summary milta hai; leaf
     * children ke liye yeh toolset khud strip ho jata hai).
     * PARITY_LIST §6a (`x_search`): `x_search` bhi yaha hai — model
     * X (Twitter) par current discussion khoj sake (xAI key hone par).
     * PARITY_LIST §6a (feishu): `feishu_doc` aur `feishu_drive` bhi
     * yaha hain — model Feishu document padhe aur us par comments
     * dekhe/jawaab de (Feishu app credentials hone par).
     * PARITY_LIST §6a (`react_to_message`): `desktop_ui` bhi yaha
     * hai — model user ke message par emoji reaction laga sake
     * (opt-in, `appearance.message_reactions` — default off).
     * PARITY_LIST §6a (yuanbao): `hermes-yuanbao` bhi yaha hai —
     * model Yuanbao group ki jaankari/members dekhe, DM bheje aur
     * sticker bheje (adapter judaa ho ya Yuanbao session ho, tabhi
     * dikhta hai — `isAvailable()`).
     * PARITY_LIST §6a (connections/catalog): `connections` aur
     * `catalog` bhi yaha hain — model jude hue accounts ki haalat
     * dekhe (`manage_connections`: status hamesha, connect/reconnect
     * gateway aane par) aur catalog plugins/skills khoje
     * (`manage_catalog` search; install card par atka hai).
     * PARITY_LIST §6 (computer_use): `computer_use` bhi yaha hai —
     * model phone ki screen dekhe aur (anumati se) chalaye
     * (accessibility service chalu ho tabhi tool dikhta hai —
     * `isAvailable()`).
     * PARITY_LIST §11 (project/desktop_ui): `project` bhi yaha hai —
     * model named workspaces (Projects) banaye/badle; store app ke
     * apne data me hai, workspace badlav sirf usi session ka hota
     * hai (asal ka session-move niyam).
     */
    val API_SERVER: Set<String> = setOf(FILE, ANDROID, MEMORY, SKILLS, CRONJOB, SESSION_SEARCH, TERMINAL, WEB, TODO, VISION, IMAGE_GEN, PLUGINS, CLARIFY, CODE_EXECUTION, TTS, TRANSCRIPTION, DISK_CLEANUP, VIDEO, SKILL_MANAGE, VIDEO_GEN, KANBAN, DELEGATION, X_SEARCH, FEISHU_DOC, FEISHU_DRIVE, DESKTOP_UI, YUANBAO, CONNECTIONS, CATALOG, COMPUTER_USE, PROJECT)

    /** Saare jaane hue toolsets (jaanch/report ke liye). */
    val ALL: Set<String> = setOf(FILE, ANDROID, MEMORY, SKILLS, CRONJOB, SESSION_SEARCH, TERMINAL, WEB, TODO, VISION, IMAGE_GEN, PLUGINS, CLARIFY, CODE_EXECUTION, TTS, TRANSCRIPTION, DISK_CLEANUP, VIDEO, SKILL_MANAGE, VIDEO_GEN, KANBAN, DELEGATION, X_SEARCH, FEISHU_DOC, FEISHU_DRIVE, DESKTOP_UI, YUANBAO, CONNECTIONS, CATALOG, COMPUTER_USE, PROJECT)
}
