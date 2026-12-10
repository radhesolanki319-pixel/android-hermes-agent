package com.hermes.agent.surfaces

import com.hermes.agent.core.SessionDao
import com.hermes.agent.cron.CronStore
import kotlinx.serialization.json.JsonObject

/**
 * [DashboardBackend] ka asal Android roop — HermesApp wiring.
 *
 * Data asal storeon se aata hai: sessions/usage SessionDB ke
 * DAO se, jobs/executions CronStore se. Jo cheez app me hai
 * hi nahi woh imaandari se khaali rehti hai:
 * - activeTurns: agent loop me turn counter ka seam nahi
 *   hai — provider jo de wahi (HermesApp abhi 0 deta hai;
 *   nakli ginti kabhi nahi).
 * - canUpdate: update-jaanch ka raasta app me nahi hai,
 *   isliye false (asal desktop git-check se jhoota daava
 *   nahi).
 * - Session ka model: session_model_usage se aata hai;
 *   badi list (status() ki 500 wali) me har session par
 *   alag query nahi chalti — model sirf chhoti list
 *   (<= 50) me bharta hai, warna null.
 */
class AppDashboardBackend(
    private val dao: SessionDao,
    private val cronStore: CronStore,
    private val appVersionProvider: () -> String,
    private val gatewayRunningProvider: () -> Boolean,
    private val configSummaryProvider: () -> JsonObject,
    private val skillsCountProvider: () -> Int,
    private val activeTurnsProvider: () -> Int = { 0 }
) : DashboardBackend {

    override fun appVersion(): String = appVersionProvider()

    override fun gatewayRunning(): Boolean = gatewayRunningProvider()

    override fun gatewayState(): String = if (gatewayRunning()) "running" else "stopped"

    override fun activeTurns(): Int = activeTurnsProvider()

    override fun canUpdate(): Boolean = false

    override suspend fun sessions(limit: Int): List<DashboardSessionRow> {
        val rows = dao.listSessions(limit)
        val withModel = limit <= 50
        return rows.map { session ->
            DashboardSessionRow(
                id = session.id,
                title = session.title,
                source = session.source,
                startedAtSec = session.startedAt,
                updatedAtSec = session.lastActivityAt ?: session.startedAt,
                endedAtSec = session.endedAt,
                messageCount = session.messageCount,
                toolCallCount = session.toolCallCount,
                model = if (withModel) {
                    dao.getModelUsageForSession(session.id)
                        .firstOrNull { it.task.isEmpty() }?.model
                } else {
                    null
                }
            )
        }
    }

    override suspend fun usageRows(cutoffSec: Double): List<DashboardUsageRow> {
        val totals = dao.getUsageTotalsBySession().associateBy { it.sessionId }
        return dao.listSessions(500)
            .filter { it.startedAt >= cutoffSec }
            .mapNotNull { session ->
                val total = totals[session.id] ?: return@mapNotNull null
                DashboardUsageRow(
                    sessionId = session.id,
                    model = dao.getModelUsageForSession(session.id)
                        .firstOrNull { it.task.isEmpty() }?.model,
                    startedAtSec = session.startedAt,
                    inputTokens = total.inputTokens,
                    outputTokens = total.outputTokens,
                    cacheReadTokens = session.cacheReadTokens,
                    reasoningTokens = session.reasoningTokens,
                    apiCalls = total.apiCallCount,
                    estimatedCostUsd = total.estimatedCostUsd,
                    actualCostUsd = total.actualCostUsd
                )
            }
    }

    override suspend fun auxUsageRows(cutoffSec: Double): List<DashboardAuxUsageRow> {
        val byKey = LinkedHashMap<Pair<String, String>, DashboardAuxUsageRow>()
        for (session in dao.listSessions(200)) {
            if (session.startedAt < cutoffSec) continue
            for (usage in dao.getModelUsageForSession(session.id)) {
                if (usage.task.isEmpty()) continue
                val key = usage.model to usage.task
                val prev = byKey[key]
                byKey[key] = DashboardAuxUsageRow(
                    model = usage.model,
                    task = usage.task,
                    inputTokens = (prev?.inputTokens ?: 0L) + usage.inputTokens,
                    outputTokens = (prev?.outputTokens ?: 0L) + usage.outputTokens,
                    apiCalls = (prev?.apiCalls ?: 0L) + usage.apiCallCount.toLong()
                )
            }
        }
        return byKey.values.toList()
    }

    override suspend fun jobs(): List<DashboardJobRow> =
        cronStore.loadJobs().map { job ->
            DashboardJobRow(
                id = job.id,
                name = job.name,
                enabled = job.enabled,
                nextRunAtMillis = job.nextRunAt,
                lastRunAtMillis = job.lastRunAt,
                lastStatus = job.lastStatus
            )
        }

    override suspend fun recentExecutions(limit: Int): List<DashboardExecutionRow> =
        cronStore.listExecutions(null, limit).map { execution ->
            DashboardExecutionRow(
                jobId = execution.jobId,
                status = execution.status,
                startedAtMillis = execution.startedAt ?: execution.claimedAt
            )
        }

    override fun configSummary(): JsonObject = configSummaryProvider()

    override fun skillsCount(): Int = skillsCountProvider()
}
