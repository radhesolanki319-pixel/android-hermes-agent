package com.hermes.agent.core

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Model-ke-hisaab se kharcha + state_meta — §2 ke do hisse (PARITY_LIST
 * line 95).
 *
 * Asal roop: Hermes ke `hermes_state_common.py` /
 * `hermes_state_schema.py` ki do tables + `hermes_state_usage.py` ka
 * `_MODEL_USAGE_UPSERT_SQL`:
 * - `session_model_usage` — har (session, model, billing route, task)
 *   ke liye API-call/token/kharcha ka jod. `task` khaali ho toh main
 *   agent loop; aux kaam apna task naam likhte hain (`compression`,
 *   `title_generation`, `background_review` aadi — asal
 *   `record_auxiliary_usage`).
 * - `state_meta` — DB bhar ki chhoti key/value state (jaise
 *   generation stamp, FTS rebuild progress — asal `hermes_state.py`
 *   ka `get_state_meta` / `set_state_meta`).
 *
 * Android roop ki seemayein (saaf likhi hui):
 * - `sessions` wali billing-route columns (`billing_provider` /
 *   `billing_base_url` / `billing_mode`) yaha NAHI hain — woh
 *   dashboard/billing ka hissa hain; is table me route har record
 *   par seedha likha jata hai (asal upsert wahi karta hai).
 * - Cost (`estimated_cost_usd` / `actual_cost_usd`) yaha 0.0 rehta
 *   hai — app me pricing table nahi hai (asal niyam bhi yahi tha:
 *   cost-aware budget bekaar hai — `agent/TurnGuards.kt` dekho).
 *   Token counts hi asal hisaab hain.
 * - Room ke column naam Kotlin field wale camelCase hain
 *   (`sessionId`, `apiCallCount` — baaki entities ki tarah).
 */
@Entity(
    tableName = "session_model_usage",
    primaryKeys = [
        "sessionId", "model", "billingProvider",
        "billingBaseUrl", "billingMode", "task"
    ],
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["model"])
    ]
)
data class SessionModelUsageEntity(
    val sessionId: String,
    val model: String,
    val billingProvider: String = "",
    val billingBaseUrl: String = "",
    val billingMode: String = "",
    /** Khaali = main agent loop; warna aux task ka naam. */
    val task: String = "",
    val apiCallCount: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val estimatedCostUsd: Double = 0.0,
    val actualCostUsd: Double = 0.0,
    val costStatus: String? = null,
    val costSource: String? = null,
    /** Epoch seconds (Double) — baaki entities ki tarah. */
    val firstSeen: Double = 0.0,
    val lastSeen: Double = 0.0
)

@Entity(tableName = "state_meta")
data class StateMetaEntity(
    @PrimaryKey val key: String,
    val value: String
)

/** Ek session ka kul kharcha (saare models/tasks ka jod). */
data class ModelUsageTotals(
    val apiCallCount: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val estimatedCostUsd: Double = 0.0,
    val actualCostUsd: Double = 0.0
)

/** Ek aux task ka kul kharcha (asal `auxiliary_usage_by_task`). */
data class TaskUsage(
    val task: String,
    val apiCallCount: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val estimatedCostUsd: Double = 0.0
)
