package com.hermes.agent.cron

/** Test stub — real CronStore ki jagah (sirf createJob signature). */
data class CronJob(val id: String, val name: String)

class CronStore {
    @Suppress("UNUSED_PARAMETER")
    suspend fun createJob(
        prompt: String,
        scheduleText: String,
        name: String? = null,
        repeatTimes: Int? = null,
        deliver: String? = null,
        skills: List<String> = emptyList(),
        model: String? = null,
        provider: String? = null,
        baseUrl: String? = null
    ): CronJob {
        val jobName = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: prompt.take(50).trim().ifEmpty { "cron job" }
        return CronJob(id = "stubjob12345", name = jobName)
    }
}
