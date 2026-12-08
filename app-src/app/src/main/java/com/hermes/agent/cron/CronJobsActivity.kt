package com.hermes.agent.cron

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.hermes.agent.HermesApp
import kotlinx.coroutines.runBlocking
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tay-samay wale kaam (cron jobs) ki screen — FINAL_PLAN Kadam 8.
 *
 * Saada UI (MainActivity jaisa programmatic layout):
 * - Upar: naya job banane ka form (naam, prompt, schedule, provider/
 *   model optional, repeat optional).
 * - Neeche: jobs ki list — naam, schedule, agla run, halat, aakhri
 *   natija + Pause/Resume, Abhi chalao, Delete.
 *
 * Schedule ke roop (CronSchedule): '30m', 'every 2h', 'in 30m',
 * 'every monday 9am', 'weekdays at 9am', '0 9 * * *',
 * '2026-02-03T14:00:00'. Galat schedule par saaf galti dikhti hai.
 */
class CronJobsActivity : Activity() {

    private lateinit var jobsLayout: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var nameInput: EditText
    private lateinit var promptInput: EditText
    private lateinit var scheduleInput: EditText
    private lateinit var providerInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var repeatInput: EditText

    private val dateFormat = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        statusView = TextView(this).apply {
            textSize = 15f
            text = "Jobs load ho rahe hain…"
        }
        nameInput = EditText(this).apply { hint = "Naam (jaise: Subah ki briefing)" }
        promptInput = EditText(this).apply {
            hint = "Prompt — agent ko kya karna hai (jaise: aaj ki khabrein batao)"
            minLines = 2
        }
        scheduleInput = EditText(this).apply {
            hint = "Schedule (jaise: every day at 9am, 30m, 0 9 * * *)"
        }
        providerInput = EditText(this).apply { hint = "Provider (optional — khaali = main)" }
        modelInput = EditText(this).apply { hint = "Model (optional — khaali = main)" }
        repeatInput = EditText(this).apply { hint = "Repeat kitni baar (optional — khaali = hamesha)" }

        val createButton = Button(this).apply {
            text = "Job banao"
            setOnClickListener { createJob() }
        }
        val refreshButton = Button(this).apply {
            text = "Dobara dikhao"
            setOnClickListener { loadJobs() }
        }
        jobsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            addView(statusView)
            addView(nameInput)
            addView(promptInput)
            addView(scheduleInput)
            addView(providerInput)
            addView(modelInput)
            addView(repeatInput)
            addView(createButton)
            addView(refreshButton)
            addView(jobsLayout)
        }
        // Scroll na ho toh bhi form + list dikhe — layout seedha hai,
        // badi list par neeche wala hissa kat sakta hai (pehla roop).
        setContentView(layout)
        loadJobs()
    }

    override fun onResume() {
        super.onResume()
        loadJobs()
    }

    private fun createJob() {
        val prompt = promptInput.text.toString()
        val schedule = scheduleInput.text.toString()
        if (prompt.isBlank()) {
            statusView.text = "Prompt likho — khaali job nahi banta."
            return
        }
        if (schedule.isBlank()) {
            statusView.text = "Schedule likho — jaise 'every day at 9am' ya '30m'."
            return
        }
        Thread {
            val result = try {
                val store = HermesApp.from(this).cronStore
                val repeat = repeatInput.text.toString().trim().toIntOrNull()
                val job = runBlocking {
                    store.createJob(
                        prompt = prompt,
                        scheduleText = schedule,
                        name = nameInput.text.toString().trim().ifEmpty { null },
                        repeatTimes = repeat,
                        provider = providerInput.text.toString().trim().ifEmpty { null },
                        model = modelInput.text.toString().trim().ifEmpty { null }
                    )
                }
                CronScheduler.ensureScheduled(this)
                "Job ban gaya: ${job.name} — agla run ${formatTime(job.nextRunAt)}"
            } catch (e: Exception) {
                "Job nahi bana: ${e.message}"
            }
            runOnUiThread {
                statusView.text = result
                promptInput.text.clear()
                scheduleInput.text.clear()
                loadJobs()
            }
        }.start()
    }

    private fun loadJobs() {
        Thread {
            val jobs = try {
                runBlocking { HermesApp.from(this@CronJobsActivity).cronStore.loadJobs() }
            } catch (e: Exception) {
                emptyList()
            }
            runOnUiThread {
                jobsLayout.removeAllViews()
                if (jobs.isEmpty()) {
                    statusView.text = "Koi job nahi — upar se pehla banao."
                } else {
                    statusView.text = "${jobs.size} job(s) — neeche dekho."
                }
                for (job in jobs) {
                    jobsLayout.addView(jobRow(job))
                }
            }
        }.start()
    }

    private fun jobRow(job: CronJob): LinearLayout {
        val jobText = TextView(this).apply {
            textSize = 15f
            text = buildString {
                append("• ${job.name}\n")
                append("  ${job.scheduleDisplay} — halat: ${job.state}\n")
                append("  Agla run: ${formatTime(job.nextRunAt)}\n")
                append("  Chala: ${job.repeatCompleted} baar")
                if (job.repeatTimes != null) append(" / ${job.repeatTimes}")
                job.lastStatus?.let { append(" — aakhri: $it") }
                job.lastError?.let { append("\n  Galti: ${it.take(200)}") }
                if (job.failureStreak > 0) append("\n  Lagatar fail: ${job.failureStreak}")
                if (job.model != null || job.provider != null) {
                    append("\n  Pin: ${job.provider ?: "-"} / ${job.model ?: "-"}")
                }
            }
        }
        val pauseResume = Button(this).apply {
            text = if (job.enabled) "Pause karo" else "Wapas chalao"
            setOnClickListener { toggleJob(job) }
        }
        val runNow = Button(this).apply {
            text = "Abhi chalao"
            setOnClickListener { runJobNow(job) }
        }
        val delete = Button(this).apply {
            text = "Delete"
            setOnClickListener { deleteJob(job) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 24, 0, 24)
            addView(jobText)
            addView(pauseResume)
            addView(runNow)
            addView(delete)
        }
        return row
    }

    private fun toggleJob(job: CronJob) {
        Thread {
            val result = try {
                val store = HermesApp.from(this).cronStore
                runBlocking {
                    if (job.enabled) store.pauseJob(job.id, "User ne pause kiya.")
                    else store.resumeJob(job.id)
                }
                CronScheduler.ensureScheduled(this)
                "Job ${if (job.enabled) "pause" else "wapas chalu"} ho gaya."
            } catch (e: Exception) {
                "Nahi ho paya: ${e.message}"
            }
            runOnUiThread {
                statusView.text = result
                loadJobs()
            }
        }.start()
    }

    private fun runJobNow(job: CronJob) {
        Thread {
            val result = try {
                val ok = runBlocking {
                    HermesApp.from(this@CronJobsActivity).cronRunner.runJobNow(job.id)
                }
                if (ok) "Job chal gaya — natija notification + session me hai."
                else "Job fail hua ya pehle se chal raha tha."
            } catch (e: Exception) {
                "Nahi chala: ${e.message}"
            }
            runOnUiThread {
                statusView.text = result
                loadJobs()
            }
        }.start()
    }

    private fun deleteJob(job: CronJob) {
        Thread {
            val result = try {
                val removed = runBlocking {
                    HermesApp.from(this@CronJobsActivity).cronStore.deleteJob(job.id)
                }
                CronScheduler.ensureScheduled(this)
                if (removed) "Job delete ho gaya." else "Job mila nahi."
            } catch (e: Exception) {
                "Delete nahi hua: ${e.message}"
            }
            runOnUiThread {
                statusView.text = result
                loadJobs()
            }
        }.start()
    }

    private fun formatTime(millis: Long?): String =
        if (millis == null) "—" else dateFormat.format(Date(millis))
}
