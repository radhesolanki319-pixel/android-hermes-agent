package com.hermes.agent.cron

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.hermes.agent.HermesApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Cron ko Android par jagana — FINAL_PLAN Kadam 8.
 *
 * Asal roop: gateway har 60s `tick()` bulata tha (background thread).
 * Android par woh loop nahi chal sakta (Doze + background seema),
 * isliye do raaste:
 *
 * 1. **WorkManager tick (har 15 min)** — sabse bharosemand raasta.
 *    15 min WorkManager ki minimum periodic seema hai, isliye isse
 *    chhota interval (jaise "every 5m") tick par nahi, alarm par chalega.
 * 2. **AlarmManager exact alarm** — agle due job ke liye
 *    `setExactAndAllowWhileIdle` (Doze me bhi bajta hai). `SCHEDULE_EXACT_ALARM`
 *    anumati user band kar de toh alarm nahi lagta — tab sirf WorkManager
 *    tick bachta hai (15 min ki deri ke saath, par kaam rukta nahi).
 *
 * Phone restart par schedule bachta hai: jobs `filesDir/cron/jobs.json`
 * me hain (CronStore), aur [CronBootReceiver] restart par tick + alarm
 * dobara lagata hai (FINAL_PLAN Kadam 8 ka saboot — restart ke baad bhi
 * schedule bacha rahe).
 *
 * Alarm fire par [CronAlarmReceiver] due jobs chalata hai (goAsync +
 * coroutine — receiver ko turant khatm hona hota hai, kaam peeche chalta hai).
 */
object CronScheduler {

    private const val TICK_WORK_NAME = "hermes_cron_tick"
    private const val TICK_INTERVAL_MINUTES = 15L
    private const val ALARM_REQUEST_CODE = 864201

    /** Tick + alarm dono lagao — app khulne par aur job badalne par bulao. */
    fun ensureScheduled(context: Context) {
        ensureTickWork(context)
        // Alarm lagana store padhta hai (suspend) — peeche wale thread par.
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            try {
                armNextAlarm(context.applicationContext)
            } catch (ignored: Throwable) {
            }
        }
    }

    /** 15-min periodic tick — KEEP (pehle se laga ho toh dobara nahi). */
    fun ensureTickWork(context: Context) {
        val request = PeriodicWorkRequestBuilder<CronTickWorker>(
            TICK_INTERVAL_MINUTES, TimeUnit.MINUTES
        )
            // Pehla tick turant nahi — app khulte hi cron tick
            // startup ke saath takrata tha (crash ki ek wajah).
            .setInitialDelay(TICK_INTERVAL_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            TICK_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    /**
     * Agle due job par exact alarm lagao. Koi due job na ho, ya exact
     * alarm ki anumati na ho, toh kuch nahi hota (tick hi sahara hai).
     * Alarm ke baad dobara arm karna receiver/worker ka kaam hai.
     */
    suspend fun armNextAlarm(context: Context) {
        val app = HermesApp.from(context)
        val now = System.currentTimeMillis()
        val nextRun = app.cronStore.nextDueRunAt(now) ?: return
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            return // Anumati nahi — WorkManager tick se kaam chalega.
        }
        val intent = Intent(context, CronAlarmReceiver::class.java).apply {
            action = ACTION_CRON_ALARM
        }
        val pending = PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, nextRun, pending
            )
        } catch (e: SecurityException) {
            // Exact alarm anumati beech me band hui — tick hi sahara.
        }
    }

    /** Alarm/tick ke baad: due chalao + agla alarm dobara lagao. */
    suspend fun runTickAndRearm(context: Context) {
        val app = HermesApp.from(context)
        try {
            app.cronRunner.runDueJobs()
        } finally {
            try {
                armNextAlarm(context.applicationContext)
            } catch (ignored: Throwable) {
            }
        }
    }

    const val ACTION_CRON_ALARM = "com.hermes.agent.cron.ALARM"
}

/** WorkManager ka 15-min tick — due jobs chalao, agla alarm lagao. */
class CronTickWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            CronScheduler.runTickAndRearm(applicationContext)
            Result.success()
        } catch (e: Throwable) {
            // Agli baar dobara koshish — tick kabhi terminal fail nahi hota.
            Result.retry()
        }
    }
}

/** Exact alarm baja — due jobs chalao (goAsync, kaam peeche). */
class CronAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            try {
                CronScheduler.runTickAndRearm(context.applicationContext)
            } catch (ignored: Throwable) {
                // Alarm tick ki galti app NAHI girayegi.
            } finally {
                pending.finish()
            }
        }
    }
}

/** Phone restart — tick + alarm dobara lagao (schedule bachta hai). */
class CronBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            CronScheduler.ensureScheduled(context.applicationContext)
        } catch (ignored: Throwable) {
        }
    }
}
