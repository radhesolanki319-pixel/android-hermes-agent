package com.hermes.agent.surfaces

import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Web dashboard ka data dil — PARITY_LIST §11 (Web dashboard).
 *
 * Asal roop: `hermes_cli/web_server*.py` + `web_routers/` —
 * FastAPI server dashboard ki website ko yeh data deta hai:
 * - GET /api/status — version, gateway ki halat, active
 *   sessions/agents, auth gate (`web_routers/status.py`).
 * - GET /api/sessions + stats — sessions ki soochi
 *   (`web_routers/sessions.py`).
 * - GET /api/analytics/usage — din-bhar aur model-bhar token
 *   ginati: daily / by_model / by_task / totals
 *   (`web_routers/analytics.py`, asal SQL wahi aakaar banati
 *   hai jo yaha jama karke banta hai).
 * - GET /api/analytics/models — model-bhar ginati.
 * - Cron/jobs, config, skills ki ginati — dashboard ke baaki
 *   hisse (`web_routers/cron.py` aadi).
 *
 * Android roop: phone par website nahi chalti — app khud
 * dashboard hai. Yaha wohi jama-ki-hui jaankari ek data
 * provider se milti hai jo app ke asal store (SessionDB,
 * CronStore, HermesConfig) par seam ke peeche chalta hai; koi
 * bhi app screen ya API route isse wahi payload bana sakti
 * hai jo asal dashboard ko milta tha. Jo data peeche na ho
 * (seam khaali), woh hissa khaali/ginati-shunya aata hai —
 * nakli aankde kabhi nahi bante.
 */

data class DashboardSessionRow(
    val id: String,
    val title: String?,
    val source: String,
    val startedAtSec: Double,
    val updatedAtSec: Double,
    val endedAtSec: Double?,
    val messageCount: Int,
    val toolCallCount: Int,
    val model: String?
)

data class DashboardUsageRow(
    val sessionId: String,
    val model: String?,
    val startedAtSec: Double,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val reasoningTokens: Long,
    val apiCalls: Long,
    val estimatedCostUsd: Double,
    val actualCostUsd: Double
)

data class DashboardAuxUsageRow(
    val model: String,
    val task: String?,
    val inputTokens: Long,
    val outputTokens: Long,
    val apiCalls: Long
)

data class DashboardJobRow(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val nextRunAtMillis: Long?,
    val lastRunAtMillis: Long?,
    val lastStatus: String?
)

data class DashboardExecutionRow(
    val jobId: String,
    val status: String,
    val startedAtMillis: Long
)

/** Dashboard ke peeche ke asal store — wiring inhe bharti hai. */
interface DashboardBackend {
    fun appVersion(): String
    fun gatewayRunning(): Boolean
    fun gatewayState(): String
    fun activeTurns(): Int
    fun canUpdate(): Boolean
    suspend fun sessions(limit: Int): List<DashboardSessionRow>
    suspend fun usageRows(cutoffSec: Double): List<DashboardUsageRow>
    suspend fun auxUsageRows(cutoffSec: Double): List<DashboardAuxUsageRow>
    suspend fun jobs(): List<DashboardJobRow>
    suspend fun recentExecutions(limit: Int): List<DashboardExecutionRow>
    fun configSummary(): JsonObject
    fun skillsCount(): Int
}

class DashboardDataProvider(
    private val backend: DashboardBackend,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val nowSec: () -> Double = { System.currentTimeMillis() / 1000.0 }
) {
    /** /api/status ka Android roop. */
    suspend fun status(): JsonObject {
        val sessionRows = backend.sessions(500)
        val activeSessions = sessionRows.count { it.endedAtSec == null }
        val turns = backend.activeTurns()
        val running = backend.gatewayRunning()
        return buildJsonObject {
            put("version", backend.appVersion())
            put("gateway_running", running)
            put("gateway_state", backend.gatewayState())
            put("gateway_busy", running && turns > 0)
            put("active_sessions", activeSessions)
            put("active_agents", turns)
            put("can_update_hermes", backend.canUpdate())
            put("auth", buildJsonObject {
                put("required", true)
                put("type", "bearer")
            })
        }
    }

    /** /api/sessions ka saransh roop. */
    suspend fun sessionsSummary(limit: Int = 20): JsonObject {
        val rows = backend.sessions(limit)
        val all = backend.sessions(500)
        return buildJsonObject {
            put("total", all.size)
            put("active", all.count { it.endedAtSec == null })
            put("sessions", buildJsonArray {
                for (row in rows) {
                    add(buildJsonObject {
                        put("id", row.id)
                        row.title?.let { put("title", it) }
                        put("source", row.source)
                        put("started_at", row.startedAtSec)
                        put("updated_at", row.updatedAtSec)
                        put("active", row.endedAtSec == null)
                        put("message_count", row.messageCount)
                        put("tool_call_count", row.toolCallCount)
                        row.model?.let { put("model", it) }
                    })
                }
            })
        }
    }

    /** /api/analytics/usage ka Android roop (asal aakaar). */
    suspend fun usageAnalytics(days: Int = 30): JsonObject {
        val cutoff = nowSec() - days * 86400.0
        val rows = backend.usageRows(cutoff)
        val aux = backend.auxUsageRows(cutoff)

        // Din-bhar jama (sthaniya calendar din, asal jaisa).
        val byDay = sortedMapOf<String, UsageAcc>()
        for (row in rows) {
            val day = Instant.ofEpochMilli((row.startedAtSec * 1000).toLong())
                .atZone(zoneId).toLocalDate().toString()
            byDay.getOrPut(day) { UsageAcc() }.add(row)
        }
        // Model-bhar jama (bina model wali kataar asal SQL me bhi nahi aati).
        val byModel = mutableMapOf<String, ModelAcc>()
        for (row in rows) {
            val model = row.model ?: continue
            byModel.getOrPut(model) { ModelAcc() }.add(row)
        }
        // Auxiliary (vision/compression aadi) usage model ginati
        // me judti hai — asal merge jaisa, sessions ginati nahi badhti.
        for (auxRow in aux) {
            val acc = byModel.getOrPut(auxRow.model) { ModelAcc() }
            acc.inputTokens += auxRow.inputTokens
            acc.outputTokens += auxRow.outputTokens
            acc.apiCalls += auxRow.apiCalls
        }
        val totals = UsageAcc()
        for (row in rows) totals.add(row)

        return buildJsonObject {
            put("period_days", days)
            put("daily", buildJsonArray {
                for ((day, acc) in byDay) {
                    add(buildJsonObject {
                        put("day", day)
                        put("input_tokens", acc.inputTokens)
                        put("output_tokens", acc.outputTokens)
                        put("cache_read_tokens", acc.cacheReadTokens)
                        put("reasoning_tokens", acc.reasoningTokens)
                        put("estimated_cost", acc.estimatedCost)
                        put("actual_cost", acc.actualCost)
                        put("sessions", acc.sessions)
                        put("api_calls", acc.apiCalls)
                    })
                }
            })
            put("by_model", buildJsonArray {
                val sorted = byModel.entries.sortedByDescending { it.value.inputTokens + it.value.outputTokens }
                for ((model, acc) in sorted) {
                    add(buildJsonObject {
                        put("model", model)
                        put("input_tokens", acc.inputTokens)
                        put("output_tokens", acc.outputTokens)
                        put("estimated_cost", acc.estimatedCost)
                        put("sessions", acc.sessions)
                        put("api_calls", acc.apiCalls)
                    })
                }
            })
            put("by_task", buildJsonArray {
                val byTask = mutableMapOf<String, ModelAcc>()
                for (auxRow in aux) {
                    val task = auxRow.task ?: continue
                    val acc = byTask.getOrPut(task) { ModelAcc() }
                    acc.inputTokens += auxRow.inputTokens
                    acc.outputTokens += auxRow.outputTokens
                    acc.apiCalls += auxRow.apiCalls
                }
                for ((task, acc) in byTask) {
                    add(buildJsonObject {
                        put("task", task)
                        put("input_tokens", acc.inputTokens)
                        put("output_tokens", acc.outputTokens)
                        put("api_calls", acc.apiCalls)
                    })
                }
            })
            put("totals", buildJsonObject {
                put("total_input", totals.inputTokens)
                put("total_output", totals.outputTokens)
                put("total_cache_read", totals.cacheReadTokens)
                put("total_reasoning", totals.reasoningTokens)
                put("total_estimated_cost", totals.estimatedCost)
                put("total_actual_cost", totals.actualCost)
                put("total_sessions", totals.sessions)
                put("total_api_calls", totals.apiCalls)
            })
        }
    }

    /** /api/analytics/models ka Android roop. */
    suspend fun modelsAnalytics(days: Int = 30): JsonObject {
        val usage = usageAnalytics(days)
        return buildJsonObject {
            put("period_days", days)
            put("models", usage["by_model"] as? JsonArray ?: JsonArray(emptyList()))
            put("totals", usage["totals"] as? JsonObject ?: JsonObject(emptyMap()))
        }
    }

    /** Cron/jobs hisse ka saransh. */
    suspend fun jobsSummary(): JsonObject {
        val jobs = backend.jobs()
        val executions = backend.recentExecutions(20)
        val nextDue = jobs.filter { it.enabled }.mapNotNull { it.nextRunAtMillis }.minOrNull()
        return buildJsonObject {
            put("total", jobs.size)
            put("enabled", jobs.count { it.enabled })
            put("paused", jobs.count { !it.enabled })
            if (nextDue != null) put("next_due_at", nextDue)
            put("recent_executions", buildJsonArray {
                for (exec in executions) {
                    add(buildJsonObject {
                        put("job_id", exec.jobId)
                        put("status", exec.status)
                        put("started_at", exec.startedAtMillis)
                    })
                }
            })
        }
    }

    /** Dashboard ke pehle panne ka mila-jula payload. */
    suspend fun overview(): JsonObject = buildJsonObject {
        put("status", status())
        put("sessions", sessionsSummary(5))
        put("jobs", jobsSummary())
        put("usage", usageAnalytics(30)["totals"] as? JsonObject ?: JsonObject(emptyMap()))
        put("config", backend.configSummary())
        put("skills_count", backend.skillsCount())
    }

    private class UsageAcc {
        var inputTokens = 0L
        var outputTokens = 0L
        var cacheReadTokens = 0L
        var reasoningTokens = 0L
        var estimatedCost = 0.0
        var actualCost = 0.0
        var sessions = 0
        var apiCalls = 0L

        fun add(row: DashboardUsageRow) {
            inputTokens += row.inputTokens
            outputTokens += row.outputTokens
            cacheReadTokens += row.cacheReadTokens
            reasoningTokens += row.reasoningTokens
            estimatedCost += row.estimatedCostUsd
            actualCost += row.actualCostUsd
            sessions += 1
            apiCalls += row.apiCalls
        }
    }

    private class ModelAcc {
        var inputTokens = 0L
        var outputTokens = 0L
        var estimatedCost = 0.0
        var sessions = 0
        var apiCalls = 0L

        fun add(row: DashboardUsageRow) {
            inputTokens += row.inputTokens
            outputTokens += row.outputTokens
            estimatedCost += row.estimatedCostUsd
            sessions += 1
            apiCalls += row.apiCalls
        }
    }
}
