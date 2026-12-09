package com.hermes.agent.cron

/**
 * [CronStore] par bana [ChronosJobStore] — Chronos provider ko app ke
 * asal job store se jodta hai. Alag file me hai taaki oracle harness
 * `ChronosCronProvider.kt` ko bina Android (`Context`) ke compile kar sake.
 */
class CronStoreChronosJobs(private val store: CronStore) : ChronosJobStore {
    override suspend fun loadJobs(): List<CronJob> = store.loadJobs()
    override suspend fun getJob(jobId: String): CronJob? = store.getJob(jobId)
    override suspend fun recoverInterruptedExecutions(nowMillis: Long): Int =
        store.recoverInterruptedExecutions(nowMillis)
}
