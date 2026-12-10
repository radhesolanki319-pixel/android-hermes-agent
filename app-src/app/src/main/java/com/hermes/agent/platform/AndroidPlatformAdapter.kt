package com.hermes.agent.platform

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import java.io.File
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `hermes_platform/termux_adapter.py` ka Android roop — §16 ki 🚫 line.
 *
 * Asal adapter Termux ke andar chalte Hermes ko Android ki cheezein
 * deta tha: platform pehchan, shared storage ka rasta, battery ki
 * halat, aur ZERO-BACKGROUND policy. Nayi app me Termux hai hi nahi —
 * app khud Android hai — isliye wahi saare kaam Android ke seedhe
 * APIs se hote hain:
 *
 * - `is_android()` → hamesha true; `is_termux()` → imaandaar false
 *   (Termux userland is app me maujood hi nahi).
 * - Storage → `Environment` ke shared storage / Download folder,
 *   asal candidate-fallback tark ke saath.
 * - Battery → `BatteryManager` sticky intent, bina Termux-API ke.
 *   Natija ka JSON aakar wahi hai jo asal upbhokta
 *   (`tools/android_tools.py` ka `android_battery_tool`) padhta tha —
 *   aur jo is app ka apna `android_battery` tool pehle se deta hai.
 * - `is_zero_daemon_required()` → Android par hamesha true (asal
 *   usool: phone par background daemon nahi; app foreground service
 *   model par chalti hai).
 *
 * Dhyaan: yeh adapter library hai, tool nahi. `android_battery` tool
 * pehle se `tools/AndroidTools.kt` me hai — yaha usi ka data-tark
 * platform layer me rakha hai taaki doosre upbhokta (system status,
 * doctor) bhi wahi battery roop payein; koi dusra tool nahi bana.
 */

/** Battery ki kachchi naap — BatteryManager ke codes jaise ke waise. */
data class BatteryReading(
    val level: Int,
    val scale: Int,
    val statusCode: Int,
    val healthCode: Int,
    /** Temperature dasven hisse me (285 matlab 28.5°C); na mile toh null. */
    val temperatureTenths: Int?,
    val pluggedCode: Int,
)

/** Battery padhne ka seam — asal wala sticky intent se, fixture wala nakli. */
interface BatteryProbe {
    /** Abhi ki battery naap; intent hi na mile toh null. */
    fun read(): BatteryReading?
}

/** Asal probe — ACTION_BATTERY_CHANGED sticky intent se seedha. */
class AndroidBatteryProbe(context: Context) : BatteryProbe {
    private val appContext: Context = context.applicationContext

    override fun read(): BatteryReading? {
        val intent = appContext.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return null
        val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return BatteryReading(
            level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
            scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
            statusCode = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1),
            healthCode = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1),
            temperatureTenths = if (temp == Int.MIN_VALUE) null else temp,
            pluggedCode = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1),
        )
    }
}

/**
 * Asal `get_android_storage` ki candidate tark — pehla maujood folder
 * jeet-ta hai; koi na mile toh pehla candidate hi default.
 */
fun resolveStorageDir(candidates: List<File>): File {
    for (candidate in candidates) {
        if (candidate.isDirectory) return candidate
    }
    return candidates.first()
}

/**
 * Battery naap se JSON — shabdawali is app ke `android_battery` tool
 * wali hi hai (CHARGING / GOOD / AC ...), jo Termux-API ke jawab se
 * bhi mel khati hai. Naap hi na mile toh asal fallback aakar:
 * status "unknown", level aur temperature null.
 *
 * Temperature ka farq: asal sysfs fallback raw value 100 se badi ho
 * toh 10 se baant-ti thi; BatteryManager hamesha dasven hisse me
 * deta hai, isliye yaha hamesha 10.0 se bhaag hai.
 */
fun batteryStatusJson(reading: BatteryReading?): JsonObject {
    if (reading == null) {
        return buildJsonObject {
            put("status", "unknown")
            put("level", JsonNull)
            put("temperature", JsonNull)
        }
    }
    val percentage = if (reading.level >= 0 && reading.scale > 0) {
        reading.level * 100 / reading.scale
    } else {
        null
    }
    val status = when (reading.statusCode) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "CHARGING"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "DISCHARGING"
        BatteryManager.BATTERY_STATUS_FULL -> "FULL"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "NOT_CHARGING"
        else -> "UNKNOWN"
    }
    val health = when (reading.healthCode) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "GOOD"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "OVERHEAT"
        BatteryManager.BATTERY_HEALTH_DEAD -> "DEAD"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "OVER_VOLTAGE"
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "UNSPECIFIED_FAILURE"
        BatteryManager.BATTERY_HEALTH_COLD -> "COLD"
        else -> "UNKNOWN"
    }
    val plugged = when (reading.pluggedCode) {
        BatteryManager.BATTERY_PLUGGED_AC -> "AC"
        BatteryManager.BATTERY_PLUGGED_USB -> "USB"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "WIRELESS"
        else -> "UNPLUGGED"
    }
    return buildJsonObject {
        if (percentage != null) {
            put("percentage", percentage)
        } else {
            put("percentage", JsonNull)
        }
        put("status", status)
        put("health", health)
        if (reading.temperatureTenths != null) {
            put("temperature", reading.temperatureTenths / 10.0)
        } else {
            put("temperature", JsonNull)
        }
        put("plugged", plugged)
        put("level", reading.level)
    }
}

/**
 * Termux adapter ka Android roop — platform pehchan, storage aur
 * battery, bina Termux ke.
 */
class AndroidPlatformAdapter(
    private val batteryProbe: BatteryProbe,
    private val storageCandidates: List<File>,
    private val downloadCandidates: List<File>,
) {

    /** Asal `is_android` — yeh app khud Android hai. */
    fun isAndroid(): Boolean = true

    /**
     * Asal `is_termux` — imaandaar false. Nayi app Termux userland
     * me nahi chalti; jhootha true kehna galat pehchan hoti.
     */
    fun isTermux(): Boolean = false

    /** Asal `has_termux_api` — Termux-API is app me hai hi nahi. */
    fun hasTermuxApi(): Boolean = false

    /** Asal `get_android_storage` — shared internal storage ka folder. */
    fun androidStorageDir(): File = resolveStorageDir(storageCandidates)

    /** Asal `get_android_download_dir` — user ke saamne wala Download folder. */
    fun androidDownloadDir(): File = resolveStorageDir(downloadCandidates)

    /** Asal `get_battery_status` — BatteryManager se, Termux-API ke bina. */
    fun batteryStatus(): JsonObject = batteryStatusJson(batteryProbe.read())

    /**
     * Asal `is_zero_daemon_required` — Android par hamesha true:
     * phone par background daemon nahi chalte; jo kaam chalna hai
     * woh foreground service se chalta hai.
     */
    fun isZeroDaemonRequired(): Boolean = true

    companion object {
        /** Asal app ke liye factory — Environment ke asal folder candidates ke saath. */
        fun create(context: Context): AndroidPlatformAdapter {
            val storage = Environment.getExternalStorageDirectory()
            val download = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            )
            return AndroidPlatformAdapter(
                batteryProbe = AndroidBatteryProbe(context),
                storageCandidates = listOf(storage, File("/sdcard")),
                downloadCandidates = listOf(download, File(storage, "Download")),
            )
        }
    }
}
