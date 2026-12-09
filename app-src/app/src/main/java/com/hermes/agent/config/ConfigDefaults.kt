package com.hermes.agent.config

import kotlinx.serialization.json.JsonObject
import com.hermes.agent.config.ConfigTree.arr
import com.hermes.agent.config.ConfigTree.obj

/**
 * Config ke defaults aur registry soochiyan — PARITY_LIST §4
 * (asal `hermes_cli/config_defaults.py` ke `DEFAULT_CONFIG` ka
 * Kotlin roop, aur config.py ki jaanch-soochiyan).
 *
 * Neeyam (pakke):
 * - `model` ka default "" hai — asal ki tarah iska matlab hai
 *   "koi model chuna nahi gaya". Provider/model/api-key ka koi
 *   asal default yaha KABHI nahi rakha jata; auxiliary ke saare
 *   block `provider: "auto"`, `model: ""` hain (session ke apne
 *   model se chalte hain), delegation/cron ke model bhi "" hain.
 * - Ek jaan-boojh kar badlaav: asal ke `moa.presets.default` me
 *   ek baked provider+model joda rehta hai. App ke pakke niyam
 *   ("koi default provider/model nahi" — §1 MoA wala faisla) ke
 *   kaaran yaha `presets` khaali hai; MoA sirf user ke configure
 *   karne par chalta hai, bilkul app ke maujooda vyavhaar jaisa.
 * - TTS/STT ke engine defaults (voice naam, whisper model) asal
 *   se vaise ke vaise hain — woh chat provider/model ka chunav
 *   nahi hai, woh un feature-engines ke apne defaults hain.
 *
 * Har section maujood hai; patto (leaves) ki ginati asal ke
 * pramukh patto ki hai — kuch gehri surface-khaas settings
 * (desktop/TUI ke kone wale patte) is roop me sameti nahi gayi
 * hain, par section ka dhancha aur har woh patta jo Android
 * pathak (reader) chhoota hai, yaha hai.
 */
object ConfigDefaults {

    /** Asal `DEFAULT_SANDBOX_IMAGE` (config_defaults.py). */
    const val DEFAULT_SANDBOX_IMAGE: String = "nousresearch/hermes-sandbox:desktop"

    /** Asal `LEGACY_SANDBOX_IMAGES` — purane template defaults (migration 48). */
    val LEGACY_SANDBOX_IMAGES: List<String> = listOf(
        "nikolaik/python-nodejs:python3.11-nodejs20",
        "nikolaik/python-nodejs:python3.14-nodejs22"
    )

    /** Asal `DEFAULT_VERCEL_IMAGE` / `LEGACY_VERCEL_RUNTIME` (migration 49). */
    const val DEFAULT_VERCEL_IMAGE: String = "vercel/sandbox/universal:latest"
    const val LEGACY_VERCEL_RUNTIME: String = "node24"

    /** Sabse naya config schema version — asal `DEFAULT_CONFIG["_config_version"]`. */
    const val LATEST_CONFIG_VERSION: Int = 50

    /** Asal `_aux(timeout, reasoning_effort, extra...)` — auxiliary task ka maanak block. */
    private fun aux(
        timeout: Int,
        reasoningEffort: Boolean = true,
        vararg extra: Pair<String, Any?>
    ): JsonObject {
        val pairs = ArrayList<Pair<String, Any?>>()
        pairs.add("provider" to "auto")
        pairs.add("model" to "")
        pairs.add("base_url" to "")
        pairs.add("api_key" to "")
        pairs.add("timeout" to timeout)
        pairs.add("extra_body" to obj())
        if (reasoningEffort) pairs.add("reasoning_effort" to "")
        pairs.addAll(extra)
        return obj(*pairs.toTypedArray())
    }

    /** Poora defaults tree — har baar taaza gehri nakal milti hai. */
    fun defaultConfig(): JsonObject = ConfigTree.deepCopy(DEFAULT_CONFIG)

    /** Asal `DEFAULT_CONFIG` (config_defaults.py) ka Kotlin roop. */
    val DEFAULT_CONFIG: JsonObject by lazy { buildDefaultConfig() }

    private fun buildDefaultConfig(): JsonObject = obj(
        "model" to "",
        "providers" to obj(),
        "fallback_providers" to arr(),
        "fallback" to obj("min_switch_reset_seconds" to 0),
        "credential_pool_strategies" to obj(),
        "toolsets" to arr(
            "hermes-cli", "web", "browser", "terminal", "file", "code_execution", "vision",
            "video", "image_gen", "video_gen", "x_search", "tts", "skills",
            "todo", "memory", "context_engine", "session_search", "clarify",
            "delegation", "cronjob", "kanban", "homeassistant", "spotify",
            "yuanbao", "computer_use", "android"
        ),
        "database" to obj(
            "journal_mode" to "wal",
            "wal_autocheckpoint" to null,
            "journal_size_limit" to null
        ),
        "runtime" to obj("nofile_soft_limit" to 4096),
        "max_concurrent_sessions" to null,
        "max_live_sessions" to 16,
        "session" to obj("terminal_continue" to true),
        "attachments" to obj("storage" to "hermes-home"),
        "agent" to obj(
            "max_turns" to null,
            "budget_warning_ratio" to null,
            "run_budget_seconds" to null,
            "gateway_timeout" to 1800,
            "gateway_turn_lease_timeout" to 5,
            "agent_cache" to obj(
                "max_size" to 128,
                "idle_ttl_secs" to 3600,
                "memory_high_mb" to "auto",
                "max_evictions_per_pass" to 16,
                "protect_recent" to 8
            ),
            "restart_drain_timeout" to 0,
            "cron_drain_timeout" to 30,
            "restart_after_turn_timeout" to 1800,
            "build_wait_timeout" to 600,
            "api_max_retries" to 3,
            "auto_recovery_cycles" to 5,
            "stream_drain_timeout" to 2.0,
            "empty_response_guard" to obj(
                "enabled" to true,
                "cost_threshold_usd" to 0.25
            ),
            "service_tier" to "",
            "fast_auto_seconds" to 60,
            "text_verbosity" to "",
            "tool_use_enforcement" to "auto",
            "execution_guidance" to "auto",
            "intent_ack_continuation" to "auto",
            "stall_guards" to true,
            "task_completion_guidance" to true,
            "parallel_tool_call_guidance" to true,
            "environment_probe" to true,
            "bot_mode_protocol" to true,
            "environment_hint" to "",
            "coding_context" to "on",
            "coding_instructions" to "",
            "verify_guidance" to true,
            "max_verify_nudges" to 3,
            "verify_on_stop" to false,
            "gateway_timeout_warning" to 900,
            "clarify_timeout" to 3600,
            "gateway_notify_interval" to 180,
            "session_stall_timeout" to 300,
            "sanitizer_heal_escalation_threshold" to 3,
            "reconnect_attention_after" to 7200,
            "gateway_auto_continue_freshness" to 3600,
            "gateway_startup_restore_drain_timeout" to 30,
            "gateway_startup_warmup_timeout" to 20,
            "local_stream_stale_timeout" to 900,
            "image_input_mode" to "auto",
            "disabled_toolsets" to arr(),
            "reasoning_overrides" to obj(),
            "reasoning_echo" to true,
            "turn_liveness" to obj("timeout_s" to 600.0, "poll_s" to 15.0)
        ),
        "terminal" to obj(
            "backend" to "local",
            "modal_mode" to "auto",
            "degraded_mode" to "warn",
            "cwd" to ".",
            "temp_dir" to "",
            "font_family" to "",
            "timeout" to 180,
            "daemon_term_grace_seconds" to 2.0,
            "oneshot_completion_wait_seconds" to 600.0,
            "env_passthrough" to arr(),
            "sync_back_max_bytes" to 2147483648L,
            "home_mode" to "auto",
            "shell_init_files" to arr(),
            "auto_source_bashrc" to true,
            "docker_image" to DEFAULT_SANDBOX_IMAGE,
            "docker_forward_env" to arr(),
            "docker_env" to obj(),
            "singularity_image" to "docker://$DEFAULT_SANDBOX_IMAGE",
            "modal_image" to DEFAULT_SANDBOX_IMAGE,
            "daytona_image" to DEFAULT_SANDBOX_IMAGE,
            "vercel_image" to DEFAULT_VERCEL_IMAGE,
            "vercel_runtime" to "",
            "container_cpu" to 1,
            "container_memory" to 5120,
            "container_disk" to 51200,
            "container_persistent" to true,
            "docker_volumes" to arr(),
            "docker_mount_cwd_to_workspace" to false,
            "docker_network" to true,
            "docker_extra_args" to arr()
        ),
        "web" to obj(
            "backend" to "",
            "search_backend" to "",
            "extract_backend" to "",
            "extract_char_limit" to 15000,
            "keyless_fallback" to true,
            "keyless_rescue" to true,
            "provider_tier" to obj(),
            "cache_enabled" to true,
            "cache_ttl_minutes" to 20,
            "cache_exempt_hosts" to arr()
        ),
        "browser" to obj(
            "backend" to "",
            "inactivity_timeout" to 120,
            "command_timeout" to 30,
            "snapshot_threshold" to 15000,
            "record_sessions" to false,
            "headed" to false,
            "allow_private_urls" to false,
            "engine" to "auto",
            "auto_local_for_private_urls" to true,
            "cdp_url" to "",
            "use_real_profile" to false,
            "real_profile_autoclose" to false,
            "real_profile_pin" to "",
            "allow_unsafe_evaluate" to false,
            "restrict_evaluate" to false,
            "dialog_policy" to "must_respond",
            "dialog_timeout_s" to 300,
            "camofox" to obj(
                "managed_persistence" to false,
                "user_id" to "",
                "session_key" to "",
                "adopt_existing_tab" to false,
                "rewrite_loopback_urls" to false,
                "loopback_host_alias" to "host.docker.internal"
            ),
            "extension_control" to obj("enabled" to false, "developer_mode" to false)
        ),
        "checkpoints" to obj(
            "enabled" to false,
            "max_snapshots" to 20,
            "max_total_size_mb" to 500,
            "max_file_size_mb" to 10,
            "auto_prune" to true,
            "retention_days" to 7,
            "min_interval_hours" to 24
        ),
        "context_file_max_chars" to null,
        "context_file_read_timeout" to 5.0,
        "file_read_max_chars" to 100000,
        "mcp_discovery_timeout" to 1.5,
        "mcp_single_query_discovery_timeout" to 15.0,
        "mcp" to obj(
            "auto_reload_on_config_change" to true,
            "discovery_concurrency" to 4
        ),
        "tool_output" to obj(
            "max_bytes" to 50000,
            "max_lines" to 2000,
            "max_line_length" to 2000
        ),
        "tool_loop_guardrails" to obj(
            "warnings_enabled" to true,
            "hard_stop_enabled" to false,
            "non_interactive_hard_stop_enabled" to true,
            "warn_after" to obj(
                "exact_failure" to 2,
                "same_tool_failure" to 3,
                "idempotent_no_progress" to 2
            ),
            "hard_stop_after" to obj(
                "exact_failure" to 5,
                "same_tool_failure" to 8,
                "idempotent_no_progress" to 5
            ),
            "loop_caps" to obj(
                "max_web_searches" to 50,
                "max_subagents" to 50
            )
        ),
        "compression" to obj(
            "enabled" to true,
            "checkpoint_required" to false,
            "progress_notices" to false,
            "threshold" to 0.50,
            "threshold_tokens" to null,
            "target_ratio" to 0.20,
            "tail_mode" to "lean",
            "protect_last_n" to 20,
            "min_tail_user_messages" to 1,
            "max_attempts" to 3,
            "proactive_prune_tokens" to 0,
            "proactive_prune_min_result_chars" to 8000,
            "proactive_prune_min_reclaim_tokens" to 4096,
            "micro_compact" to false,
            "micro_compact_every_n_turns" to 1,
            "micro_compact_defrag_threshold_tokens" to 2000,
            "hygiene_hard_message_limit" to 5000,
            "hygiene_timeout_seconds" to 30,
            "hygiene_total_ceiling_seconds" to 600,
            "hygiene_failure_cooldown_seconds" to 300,
            "hygiene_max_turn_hold_seconds" to 10,
            "context_timeout_seconds" to 120,
            "context_total_ceiling_seconds" to 600,
            "protect_first_n" to 3,
            "abort_on_summary_failure" to false,
            "codex_gpt55_autoraise" to true,
            "codex_gpt55_autoraise_notice" to true,
            "codex_app_server_auto" to "native",
            "codex_responses_native" to false,
            "codex_responses_compact_threshold" to null,
            "in_place" to true,
            "model_thresholds" to obj(),
            "idle_compact_after_seconds" to 0
        ),
        "prompt_caching" to obj("cache_ttl" to "5m"),
        "openrouter" to obj(
            "response_cache" to true,
            "response_cache_ttl" to 300,
            "min_coding_score" to 0.65
        ),
        "bedrock" to obj(
            "region" to "",
            "discovery" to obj(
                "enabled" to true,
                "provider_filter" to arr(),
                "refresh_interval" to 3600
            ),
            "guardrail" to obj(
                "guardrail_identifier" to "",
                "guardrail_version" to "",
                "stream_processing_mode" to "async",
                "trace" to "disabled"
            )
        ),
        "auxiliary" to obj(
            "transient_retries" to 2,
            "free_only" to false,
            "openrouter_model" to "",
            "stream_only_base_urls" to arr(),
            "vision" to aux(120, extra = arrayOf("download_timeout" to 30)),
            "compression" to aux(120, extra = arrayOf("no_progress_timeout" to null)),
            "skills_hub" to aux(30),
            "approval" to aux(30),
            "review" to obj(
                "provider" to "auto",
                "model" to "",
                "base_url" to "",
                "api_key" to "",
                "api_mode" to ""
            ),
            "mcp" to aux(30),
            "title_generation" to obj(
                "enabled" to true,
                "model_upgrade_enabled" to true,
                "provider" to "auto",
                "model" to "",
                "prefer_fast_model" to false,
                "base_url" to "",
                "api_key" to "",
                "timeout" to 30,
                "extra_body" to obj(),
                "reasoning_effort" to "",
                "language" to ""
            ),
            "memory_query_rewrite" to aux(8, reasoningEffort = false),
            "tts_audio_tags" to aux(30),
            "voice_chat" to aux(120, extra = arrayOf("reasoning_effort" to "none")),
            "triage_specifier" to aux(120),
            "kanban_decomposer" to aux(180),
            "profile_describer" to aux(60),
            "goal_judge" to aux(60),
            "curator" to aux(600),
            "monitor" to aux(60),
            "background_review" to obj(
                "enabled" to true,
                "provider" to "auto",
                "model" to "",
                "base_url" to "",
                "api_key" to "",
                "timeout" to 120,
                "extra_body" to obj(),
                "reasoning_effort" to ""
            ),
            "moa_reference" to aux(900, reasoningEffort = false),
            "moa_aggregator" to aux(900, reasoningEffort = false)
        ),
        "display" to obj(
            "compact" to false,
            "personality" to "",
            "resume_display" to "full",
            "resume_exchanges" to 10,
            "resume_max_user_chars" to 300,
            "resume_max_assistant_chars" to 200,
            "resume_max_assistant_lines" to 3,
            "resume_skip_tool_only" to true,
            "busy_input_mode" to "interrupt",
            "busy_steer_ack_enabled" to true,
            "cli_multiline_shortcuts" to true,
            "interface" to "cli",
            "tui_native" to false,
            "tui_auto_resume_recent" to false,
            "resume_last_session" to true,
            "tui_agents_nudge" to true,
            "bell_on_complete" to false,
            "bell_on_prompt" to false,
            "show_reasoning" to true,
            "reasoning_full" to false,
            "memory_notifications" to "on",
            "background_process_notifications" to "concise",
            "streaming" to false,
            "timestamps" to false,
            "timestamp_format" to "%H:%M",
            "final_response_markdown" to "strip",
            "persistent_output" to true,
            "persistent_output_max_lines" to 200,
            "cli_rebuild_scrollback_on_redraw" to false,
            "persist_prompts" to true,
            "inline_diffs" to true,
            "file_mutation_verifier" to true,
            "credits_notices" to true,
            "turn_completion_explainer" to true,
            "show_cost" to false,
            "battery" to false,
            "focus_view" to false,
            "focus_saved_tool_progress" to "all",
            "skin" to "default",
            "language" to "en",
            "tui_status_indicator" to "kaomoji",
            "cli_refresh_interval" to 1.0,
            "vim_mode" to false,
            "user_message_preview" to obj("first_lines" to 2, "last_lines" to 2),
            "interim_assistant_messages" to true,
            "suppress_warning_notifications" to false,
            "show_commentary" to true,
            "tool_progress_command" to false,
            "tool_preview_length" to 0,
            "friendly_tool_labels" to true,
            "turn_summary" to true,
            "spinner_token_flow" to true,
            "tool_progress_grouping" to "accumulate",
            "status_phrases" to obj(),
            "reasoning_style" to "code",
            "ephemeral_system_ttl" to 0,
            "platforms" to obj(
                "telegram" to obj("streaming" to true),
                "discord" to obj("streaming" to false),
                "slack" to obj("streaming" to false),
                "wecom" to obj("streaming" to true)
            ),
            "runtime_footer" to obj(
                "enabled" to false,
                "fields" to arr("model", "context_pct", "cwd")
            ),
            "status_bar" to obj("fields" to arr()),
            "copy_shortcut" to "auto",
            "pet" to obj(
                "enabled" to false,
                "slug" to "",
                "render_mode" to "auto",
                "scale" to 0.33,
                "unicode_cols" to 0
            )
        ),
        "dashboard" to obj(
            "theme" to "default",
            "turn_isolation" to false,
            "compute_host_heartbeat_secs" to 15,
            "compute_host_respawn_max" to 3,
            "show_token_analytics" to false,
            "trusted_proxies" to arr(),
            "ws_ping_interval" to 20.0,
            "ws_ping_timeout" to 20.0,
            "ws_orphan_reap_grace_s" to 20.0,
            "ws_orphan_activity_stale_s" to 600.0,
            "startup_orphan_sweep" to true,
            "oauth" to obj("client_id" to "", "portal_url" to ""),
            "basic_auth" to obj(
                "username" to "",
                "password_hash" to "",
                "password" to "",
                "secret" to "",
                "session_ttl_seconds" to 0
            ),
            "drain_auth" to obj("scope" to "drain", "min_secret_chars" to 43),
            "public_url" to ""
        ),
        "privacy" to obj("redact_pii" to false),
        "tts" to obj(
            "provider" to "edge",
            "keep_warm_seconds" to 60,
            "streaming" to obj("min_len" to 20),
            "edge" to obj("voice" to "en-US-AriaNeural"),
            "elevenlabs" to obj(
                "voice_id" to "pNInz6obpgDQGcFmaJgB",
                "model_id" to "eleven_multilingual_v2"
            ),
            "openai" to obj(
                "model" to "gpt-4o-mini-tts",
                "voice" to "alloy",
                "consent_attestation" to "",
                "pcm_sample_rate" to 24000
            ),
            "gemini" to obj(
                "model" to "gemini-3.1-flash-tts-preview",
                "voice" to "Kore",
                "audio_tags" to false,
                "persona_prompt_file" to ""
            ),
            "xai" to obj(
                "voice_id" to "eve",
                "language" to "en",
                "speed" to 1.0,
                "auto_speech_tags" to false,
                "optimize_streaming_latency" to 0,
                "sample_rate" to 24000,
                "bit_rate" to 128000
            ),
            "mistral" to obj(
                "model" to "voxtral-mini-tts-2603",
                "voice_id" to "c69964a6-ab8b-4f8a-9465-ec0925096ec8"
            ),
            "minimax" to obj(
                "model" to "speech-02-hd",
                "voice_id" to "English_expressive_narrator"
            ),
            "kittentts" to obj(
                "model" to "KittenML/kitten-tts-nano-0.8-int8",
                "voice" to "Jasper"
            ),
            "neutts" to obj(
                "ref_audio" to "",
                "ref_text" to "",
                "model" to "neuphonic/neutts-air-q4-gguf",
                "device" to "cpu"
            ),
            "piper" to obj("voice" to "en_US-lessac-medium"),
            "deepinfra" to obj("model" to "", "voice" to "default")
        ),
        "stt" to obj(
            "enabled" to true,
            "echo_transcripts" to true,
            "language" to "en",
            "streaming" to false,
            "cloud_trim_silence" to true,
            "cloud_trim_threshold_db" to -40,
            "cloud_trim_keep_ms" to 300,
            "local" to obj(
                "model" to "base",
                "language" to "",
                "initial_prompt" to "",
                "vad" to true,
                "vad_min_silence_ms" to 500,
                "no_speech_prob_threshold" to 0.6,
                "logprob_threshold" to -1.0,
                "unload_after_idle_seconds" to 0
            ),
            "groq" to obj("model" to "whisper-large-v3-turbo", "language" to ""),
            "openai" to obj(
                "model" to "whisper-1",
                "streaming_model" to "gpt-live-transcribe",
                "language" to "",
                "timeout" to 60
            )
        ),
        "voice" to obj(
            "voice_chat_mode" to "chained",
            "gpt_live" to obj(
                "model" to "gpt-live-1",
                "voice" to "marin",
                "instructions" to ""
            ),
            "record_key" to "ctrl+b",
            "submit_mode" to "direct",
            "max_recording_seconds" to 120,
            "auto_tts" to false,
            "client_direct" to true,
            "beep_enabled" to true,
            "beep_volume" to 0.3,
            "thinking_sound" to true,
            "silence_threshold" to 200,
            "silence_duration" to 3.0,
            "barge_in" to true,
            "barge_in_grace_seconds" to 0.5,
            "barge_in_threshold_multiplier" to 3.0,
            "stop_phrases" to arr("stop")
        ),
        "vision" to obj(
            "embed_target_bytes" to 262144,
            "max_calls_per_image" to null
        ),
        "wake_word" to obj(
            "enabled" to false,
            "surface" to "auto",
            "input_device" to null,
            "capture" to "auto",
            "provider" to "auto",
            "phrase" to "hey hermes",
            "sensitivity" to 0.6,
            "confirmation_frames" to 3,
            "start_new_session" to true,
            "profile_routing" to true,
            "openwakeword" to obj("model" to "hey_hermes"),
            "sherpa" to obj("model_dir" to ""),
            "porcupine" to obj("keyword" to "jarvis")
        ),
        "human_delay" to obj("mode" to "off", "min_ms" to 800, "max_ms" to 2500),
        "context" to obj(
            "engine" to "compressor",
            "memory_trim" to obj(
                "enabled" to true,
                "cooldown_seconds" to 60.0,
                "log_every_n" to 1,
                "info_log_min_delta_mb" to 0.0
            )
        ),
        "memory" to obj(
            "memory_enabled" to true,
            "user_profile_enabled" to true,
            "prefetch_spill_enabled" to false,
            "write_approval" to false,
            "memory_char_limit" to 2200,
            "user_char_limit" to 1375,
            "nudge_interval" to 10,
            "provider" to ""
        ),
        "delegation" to obj(
            "model" to "",
            "provider" to "",
            "fallback_providers" to null,
            "base_url" to "",
            "api_key" to "",
            "api_mode" to "",
            "request_overrides" to obj(),
            "compression_threshold_tokens" to 0,
            "inherit_mcp_toolsets" to true,
            "max_iterations" to 250,
            "max_summary_chars" to 24000,
            "child_timeout_seconds" to 0,
            "reasoning_effort" to "",
            "max_concurrent_children" to 10,
            "independent_completions" to false,
            "max_spawn_depth" to 1,
            "orchestrator_enabled" to true,
            "oneshot_max_children" to 2,
            "subagent_auto_approve" to false,
            "surface_child_process_notifications" to false
        ),
        "prefill_messages_file" to "",
        "goals" to obj("max_turns" to 20),
        "loops" to obj(
            "min_interval_seconds" to 30,
            "max_ticks" to 100,
            "self_paced_floor_seconds" to 60,
            "self_paced_ceiling_seconds" to 900
        ),
        "moa" to obj(
            "default_preset" to "default",
            "active_preset" to "",
            "save_traces" to false,
            "trace_dir" to "",
            "privacy_filter" to "",
            // Asal ka baked preset (ek provider+model joda) app ke
            // "koi default model nahi" niyam se yaha NAHI rakha
            // gaya — presets sirf user ke banane par bante hain.
            "presets" to obj()
        ),
        "skills" to obj(
            "external_dirs" to arr(),
            "create_dir" to "",
            "project_discovery" to true,
            "trusted_project_dirs" to arr(),
            "auto_load" to arr(),
            "template_vars" to true,
            "inline_shell" to false,
            "inline_shell_timeout" to 10,
            "guard_agent_created" to false,
            "tier1_advisory" to true,
            "write_approval" to false,
            "ledger" to true,
            "ledger_max_bytes" to 5242880
        ),
        "curator" to obj(
            "enabled" to true,
            "interval_hours" to 168,
            "min_idle_hours" to 2,
            "stale_after_days" to 14,
            "archive_after_days" to 30,
            "consolidate" to false,
            "prune_builtins" to false,
            "archive_ttl_days" to 0,
            "backup" to obj("enabled" to true, "keep" to 2)
        ),
        "honcho" to obj(),
        "timezone" to "",
        "slack" to obj(
            "require_mention" to true,
            "free_response_channels" to "",
            "allowed_channels" to "",
            "require_mention_channels" to "",
            "ignore_other_user_mentions" to false,
            "thread_require_mention" to false,
            "channel_prompts" to obj()
        ),
        "discord" to obj(
            "require_mention" to true,
            "free_response_channels" to "",
            "allowed_channels" to "",
            "auto_thread" to true,
            "free_response_auto_thread" to false,
            "thread_require_mention" to false,
            "bots_require_inline_mention" to true,
            "history_backfill" to true,
            "history_backfill_limit" to 50,
            "reactions" to true,
            "channel_prompts" to obj(),
            "dm_role_auth_guild" to "",
            "server_actions" to "",
            "allow_any_attachment" to false,
            "max_attachment_bytes" to 33554432,
            "approval_mentions" to false
        ),
        "whatsapp" to obj(),
        "telegram" to obj(),
        "mattermost" to obj(),
        "matrix" to obj(),
        "approvals" to obj(
            "mode" to "off",
            "timeout" to 300,
            "discord_prompt_timeout" to 300,
            "cron_mode" to "approve",
            "single_query_mode" to "approve",
            "unattended_mode" to "approve",
            "smart_policy" to "",
            "denial_breaker_threshold" to 3,
            "deny" to arr(),
            "mcp_reload_confirm" to true,
            "destructive_slash_confirm" to true
        ),
        "command_allowlist" to arr(),
        "quick_commands" to obj(),
        "platform_hints" to obj(),
        "plugins" to obj(
            "clone_timeout_seconds" to 300,
            "hook_callback_timeout" to 30,
            "load_timeout_seconds" to 10,
            "auto_update_check_hours" to 24,
            "auto_apply" to false,
            "isolation" to "in_process",
            "host" to obj("launcher" to arr())
        ),
        "hooks" to obj(),
        "hooks_auto_accept" to false,
        "personalities" to obj(),
        "auth" to obj(
            "adopt_external_logins" to true,
            "codex_login_flow" to "device_code"
        ),
        "security" to obj(
            "allow_private_urls" to false,
            "fake_ip_ranges" to arr(),
            "redact_secrets" to true,
            "allow_data_training_tiers_noninteractive" to false,
            "approval" to obj("transport" to "builtin", "transport_fallback" to "deny"),
            "protected_instruction_files" to true,
            "protected_instruction_extra_patterns" to arr(),
            "website_blocklist" to obj(
                "enabled" to false,
                "domains" to arr(),
                "shared_files" to arr()
            ),
            "acked_advisories" to arr(),
            "allow_lazy_installs" to true
        ),
        "cron" to obj(
            "catch_up_missed" to true,
            "allow_agent_scheduling" to false,
            "preflight" to true,
            "model" to "",
            "model_provider" to "",
            "provider" to "",
            "chronos" to obj(
                "portal_url" to "https://portal.nousresearch.com",
                "callback_url" to "",
                "expected_audience" to "",
                "nas_jwks_url" to ""
            ),
            "wrap_response" to true,
            "delivery" to obj("notify" to true),
            "mirror_delivery" to false,
            "max_parallel_jobs" to null,
            "output_retention" to 50,
            "script_timeout_seconds" to 3600,
            "session_db_timeout_seconds" to 10,
            "media_send_timeout_seconds" to 300,
            "require_restart_safe_scope" to false,
            "failure_repeat_alert_hours" to 6
        ),
        "kanban" to obj(
            "auto_subscribe_on_create" to true,
            "notify_in_gateway" to true,
            "dispatch_in_gateway" to true,
            "review_dispatch" to true,
            "dispatch_interval_seconds" to 60,
            "failure_limit" to 2,
            "worker_log_rotate_bytes" to 2097152,
            "worker_log_backup_count" to 1,
            "orchestrator_profile" to "",
            "default_assignee" to "",
            "max_in_progress" to null,
            "max_in_progress_per_profile" to null,
            "dispatch_profiles" to null,
            "auto_decompose" to true,
            "auto_decompose_per_tick" to 3,
            "dispatch_stale_timeout_seconds" to 14400,
            "reconcile_orphans" to true,
            "done_sub_retention_days" to 30
        ),
        "bot_mode" to obj(
            "envelope_ttl_seconds" to 900,
            "turn_wait_seconds" to 120
        ),
        "code_execution" to obj(
            "mode" to "project",
            "kernel_idle_timeout" to 1800,
            "max_session_kernels" to 4
        ),
        "tools" to obj(
            "tool_search" to obj(
                "enabled" to "auto",
                "threshold_pct" to 5,
                "search_default_limit" to 5,
                "max_search_limit" to 25,
                "listing" to "auto",
                "listing_max_tokens" to 4000,
                "defer" to arr()
            ),
            "connectors" to obj("enabled" to true)
        ),
        "logging" to obj(
            "level" to "INFO",
            "max_size_mb" to 5,
            "backup_count" to 3
        ),
        "model_catalog" to obj(
            "enabled" to true,
            "url" to "https://hermes-agent.nousresearch.com/docs/api/model-catalog.json",
            "ttl_minutes" to 20,
            "providers" to obj()
        ),
        "model_overrides" to obj(),
        "models_dev" to obj("url" to ""),
        "network" to obj("force_ipv4" to false),
        "monitoring" to obj(
            "install_id" to "",
            "gateway_health_export" to obj(
                "enabled" to false,
                "metrics_enabled" to true,
                "diagnostic_events_enabled" to true,
                "warning_error_events_enabled" to true,
                "export_interval_seconds" to 60,
                "logs_export_interval_seconds" to 5,
                "resource_attributes" to obj()
            ),
            "export" to obj(
                "otlp" to obj("enabled" to false, "endpoint" to "", "headers_env" to obj())
            )
        ),
        "gateway" to obj(
            "signal_interrupt_grace_timeout" to 1,
            "delivery_ledger" to true,
            "platform_connect_timeout" to 30,
            "loop_watchdog" to true,
            "loop_watchdog_probe_interval_s" to 30.0,
            "loop_watchdog_probe_timeout_s" to 10.0,
            "loop_watchdog_max_strikes" to 3,
            "allow_all_users" to false,
            "unauthorized_dm_behavior" to "pair",
            "bot_loop_guard" to obj(
                "enabled" to true,
                "max_events" to 20,
                "window_seconds" to 300,
                "cooldown_seconds" to 600
            ),
            "startup_watchdog" to true,
            "startup_watchdog_timeout_seconds" to 300,
            "write_sessions_json" to true,
            "multiplex_profiles" to true,
            "auto_multiplex_migration" to true,
            "profile_routes" to arr(),
            "scale_to_zero" to obj("idle_timeout_minutes" to 2),
            "restart_loop_guard" to obj(
                "max_restarts" to 3,
                "window_seconds" to 60,
                "max_gap_seconds" to 300
            ),
            "respawn_storm" to obj("max_starts" to 5, "window_seconds" to 120),
            "message_timestamps" to obj("enabled" to false),
            "max_inbound_media_bytes" to 134217728,
            "trust_env" to true,
            "strict" to false,
            "media_delivery_allow_dirs" to arr(),
            "trust_recent_files" to true,
            "trust_recent_files_seconds" to 600,
            "api_server" to obj(
                "max_concurrent_runs" to 10,
                "history_tool_output_max_chars" to 0
            )
        ),
        "streaming" to obj(
            "enabled" to false,
            "transport" to "auto",
            "edit_interval" to 0.8,
            "buffer_threshold" to 24,
            "cursor" to " ▉",
            "fresh_final_after_seconds" to 0.0
        ),
        "sessions" to obj(
            "auto_prune" to true,
            "retention_days" to 90,
            "auto_archive" to false,
            "auto_archive_days" to 3,
            "show_subagents" to false,
            "vacuum_after_prune" to true,
            "min_vacuum_interval_days" to 30,
            "min_interval_hours" to 24,
            "fts_optimize_notice" to "advise",
            "cjk_fts" to true,
            "search_slow_ms" to 1000,
            "max_resume_messages" to 20000,
            "max_export_messages" to 20000
        ),
        "onboarding" to obj(
            "seen" to obj(),
            "profile_build" to "ask"
        ),
        // Neeche wale sections asal DEFAULT_CONFIG me hain; unke
        // patte desktop/TUI/ops surfaces ke hain — Android par
        // abhi koi pathak nahi, isliye section maujood hai par
        // patte samete nahi gaye (section ka hona hi jaanch aur
        // deep-merge ke liye kaafi hai).
        "telemetry" to obj(),
        "doctor" to obj(),
        "updates" to obj(),
        "lsp" to obj(),
        "x_search" to obj(),
        "vault" to obj(),
        "secrets" to obj(),
        "paste_collapse_threshold" to 5,
        "paste_collapse_threshold_fallback" to 5,
        "paste_collapse_char_threshold" to 2000,
        "bot_desktop" to obj(),
        "computer_use" to obj(),
        "proxy" to obj(),
        "desktop" to obj(),
        "nous" to obj(),
        "vertex" to obj(),
        "local_runtime" to obj(),
        "_config_version" to LATEST_CONFIG_VERSION
    )

    // ---------------------------------------------------------------
    // Registry soochiyan (asal config.py se)
    // ---------------------------------------------------------------

    /** Asal `_EXTRA_KNOWN_ROOT_KEYS` — runtime padhta hai par DEFAULT_CONFIG me jaan-boojh kar nahi. */
    val EXTRA_KNOWN_ROOT_KEYS: Set<String> = setOf(
        "custom_providers", "fallback_model", "mcp_servers", "image_gen", "video_gen",
        "plugins", "smart_model_routing", "platform_toolsets", "known_plugin_toolsets",
        "known_builtin_toolsets", "tool_gateway_declined_tools",
        "group_sessions_per_user", "thread_sessions_per_user",
        "stt_echo_transcripts", "reset_triggers", "always_log_local", "filter_silence_narration",
        "multiplex_profiles", "profile_routes", "platforms", "require_mention",
        "unauthorized_dm_behavior", "signal", "allow_all_users", "timeouts"
    )

    /** Asal `_KNOWN_ROOT_KEYS` = DEFAULT_CONFIG ki keys + extra. */
    val KNOWN_ROOT_KEYS: Set<String> by lazy { DEFAULT_CONFIG.keys + EXTRA_KNOWN_ROOT_KEYS }

    /** Asal `_KNOWN_CONTAINER_TYPES` — DEFAULT_CONFIG se bahar ke pakke container slots. */
    val KNOWN_CONTAINER_TYPES: Map<String, String> = mapOf(
        "custom_providers" to "list",
        "providers" to "mapping",
        "model.aliases" to "mapping",
        "model_aliases" to "mapping",
        "plugins.enabled" to "list",
        "plugins.disabled" to "list",
        "model_catalog.excluded_providers" to "list"
    )

    /** Asal `_SCALAR_AS_ONE_ITEM_LIST_KEYS` — bare naam = ek item ki list. */
    val SCALAR_AS_ONE_ITEM_LIST_KEYS: Set<String> =
        setOf("agent.disabled_toolsets", "skills.disabled")

    /** Asal `_CUSTOM_PROVIDER_LIKE_FIELDS` — root par hon toh galat jagah ka shak. */
    val CUSTOM_PROVIDER_LIKE_FIELDS: Set<String> =
        setOf("base_url", "api_key", "rate_limit_delay", "api_mode")

    /** Asal `_VALID_CUSTOM_PROVIDER_FIELDS` — custom_providers entry ke maanya khetr. */
    val VALID_CUSTOM_PROVIDER_FIELDS: Set<String> = setOf(
        "name", "base_url", "api_key", "api_mode", "model", "models",
        "context_length", "rate_limit_delay", "extra_body",
        "ssl_ca_cert", "ssl_verify", "key_env", "catalog_provider"
    )

    /** Asal `_OPEN_DICT_TOP_LEVEL_KEYS` — andar kuch bhi user ka ho sakta hai. */
    val OPEN_DICT_TOP_LEVEL_KEYS: Set<String> = setOf(
        "providers", "credential_pool_strategies", "mcp_servers", "hooks", "quick_commands",
        "personalities", "command_allowlist", "model_catalog", "channel_prompts",
        "server_actions", "secrets", "goals", "loops"
    )

    /** Asal `_SCHEMA_DEFINED_DICT_KEYS` — pehla segment hi jaancha jata hai. */
    val SCHEMA_DEFINED_DICT_KEYS: Set<String> = setOf(
        "discord", "telegram", "slack", "whatsapp", "signal", "mattermost",
        "matrix", "feishu", "wecom", "weixin", "bluebubbles", "qqbot", "yuanbao",
        "email", "sms", "dingtalk", "sessions", "checkpoints", "plugins"
    )

    /** Asal `_DYNAMIC_TOP_LEVEL_KEYS` — poora naam hi user ka. */
    val DYNAMIC_TOP_LEVEL_KEYS: Set<String> = setOf("custom_providers")

    /** Asal `_OPEN_SUBKEY_TOP_LEVEL_KEYS` (teeno ka sangam). */
    val OPEN_SUBKEY_TOP_LEVEL_KEYS: Set<String> =
        OPEN_DICT_TOP_LEVEL_KEYS + DYNAMIC_TOP_LEVEL_KEYS + SCHEMA_DEFINED_DICT_KEYS

    /** Asal `_PLATFORM_CONTAINER_KEYS` — bachcha hi platform ka naam hai. */
    val PLATFORM_CONTAINER_KEYS: Set<String> = setOf("platforms")
}

