package com.hermes.agent.platform

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Machine ki pehchan (identity) — §16 ka Android roop.
 *
 * Asal `hermes_platform` me koi persistent machine-id hota hi nahi —
 * waha pehchan matlab host tathya hain (dekho HostFacts). Android par
 * pehchan ke teen imaandaar srot hain aur yeh file unhi ko deti hai:
 *
 * 1. Android ID (SSAID) — `Settings.Secure.ANDROID_ID`. Yeh per-app
 *    (signing key), per-user, per-device scoped hai; factory reset par
 *    badal jata hai. Yeh hardware serial NAHI hai aur waisa pesh bhi
 *    nahi kiya jata.
 * 2. Install ID — app ke apne files folder me ek baar bana UUID, jo
 *    install ke jeevan bhar wahi rehta hai. Hosted rooms wale hisse
 *    ko `home_install_id` ke roop me yahi pehchan chahiye hoti hai.
 * 3. Device label — `Build.MANUFACTURER` + `Build.MODEL`, sirf
 *    dikhane ke liye.
 *
 * Jo Android ek aam app ko deta hi nahi — IMEI, hardware serial —
 * woh yaha ghada nahi jata: `hardwareSerial()` hamesha null deta hai
 * aur wajah saaf likhi hai.
 */

/** Android ID padhne ka seam — asal wala Settings.Secure se, fixture wala nakli. */
interface MachineIdentityProvider {
    /** SSAID; na mile toh null. */
    fun androidId(): String?
}

/** Asal provider — `Settings.Secure.ANDROID_ID` seedha. */
class AndroidMachineIdentityProvider(context: Context) : MachineIdentityProvider {
    private val appContext: Context = context.applicationContext

    override fun androidId(): String? = try {
        Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
    } catch (e: Exception) {
        null
    }
}

/**
 * Is install ki pehchan.
 *
 * @param identityDir pehchan wali files ka folder (app ke files ke andar)
 * @param provider Android ID ka srot
 * @param manufacturer device banane wala (asal me `Build.MANUFACTURER`)
 * @param model device model (asal me `Build.MODEL`)
 */
class MachineIdentity(
    private val identityDir: File,
    private val provider: MachineIdentityProvider,
    private val manufacturer: String,
    private val model: String,
) {

    private var cachedInstallId: String? = null

    /**
     * Android ID (SSAID), jab asal me uplabdh ho.
     *
     * Kuch purane emulators se mashhoor kharab value
     * "9774d56d682e549c" aati hai jo har device par ek hi hoti hai —
     * use pehchan manna jhooth hoga, isliye woh aur khaali value
     * dono "uplabdh nahi" (null) mani jati hain.
     */
    fun androidId(): String? {
        val raw = provider.androidId()?.trim()
        if (raw.isNullOrEmpty()) return null
        if (raw.equals(BROKEN_ANDROID_ID, ignoreCase = true)) return null
        return raw
    }

    /**
     * Install ID — is app-install ki sthayi pehchan.
     *
     * Pehli baar ek UUID bana kar `install_id.txt` me likh diya jata
     * hai; uske baad har baar wahi padha jata hai. File kharab ho
     * (khaali ya UUID jaisi na ho) toh naya bana kar likh dete hain.
     * Likha hi na jaye (disk kharab) toh is process ke liye bhool
     * jane wala id deta hai — jhoothi sthayita ka daava nahi karta,
     * agli baar phir koshish hogi.
     */
    @Synchronized
    fun installId(): String {
        cachedInstallId?.let { return it }
        val file = File(identityDir, INSTALL_ID_FILE)
        val existing = try {
            if (file.isFile) file.readText().trim() else ""
        } catch (e: Exception) {
            ""
        }
        if (isUuidLike(existing)) {
            cachedInstallId = existing
            return existing
        }
        val fresh = UUID.randomUUID().toString()
        val persisted = try {
            identityDir.mkdirs()
            val tmp = File(identityDir, "$INSTALL_ID_FILE.tmp")
            tmp.writeText(fresh)
            tmp.renameTo(file) || run {
                file.writeText(fresh)
                true
            }
        } catch (e: Exception) {
            false
        }
        if (persisted) {
            cachedInstallId = fresh
        }
        return fresh
    }

    /** Dikhane layak device naam, jaise "Google Pixel 8" — hissa khaali ho toh wohi chhoot jata hai. */
    fun deviceLabel(): String =
        listOf(manufacturer.trim(), model.trim()).filter { it.isNotEmpty() }.joinToString(" ")

    /**
     * Hardware serial — hamesha null.
     *
     * Android 10+ par `Build.getSerial()` ko privileged permission
     * (READ_PRIVILEGED_PHONE_STATE) chahiye jo ek aam installed app ko
     * mil hi nahi sakti, aur IMEI bhi band hai. Isliye yaha koi value
     * ghadne ke bajaye saaf null hai.
     */
    fun hardwareSerial(): String? = null

    /**
     * Pehchan ka JSON — sirf naapi gayi keys aati hain. `install_id`
     * hamesha hai; `android_id` sirf jab asal me mili ho;
     * `hardware_serial` kabhi nahi aata (uplabdh hi nahi).
     */
    fun identityJson(): JsonObject = buildJsonObject {
        androidId()?.let { put("android_id", it) }
        put("install_id", installId())
        val label = deviceLabel()
        if (label.isNotEmpty()) put("device_label", label)
        if (manufacturer.trim().isNotEmpty()) put("manufacturer", manufacturer.trim())
        if (model.trim().isNotEmpty()) put("model", model.trim())
    }

    private fun isUuidLike(value: String): Boolean =
        value.length >= 32 && value.all { it.isLetterOrDigit() || it == '-' }

    companion object {
        /** Kuch emulators ki mashhoor kharab SSAID value — pehchan ke layak nahi. */
        const val BROKEN_ANDROID_ID = "9774d56d682e549c"

        const val INSTALL_ID_FILE = "install_id.txt"

        /** Asal app ke liye factory — files folder ke andar `machine_identity` folder. */
        fun create(context: Context): MachineIdentity = MachineIdentity(
            identityDir = File(context.applicationContext.filesDir, "machine_identity"),
            provider = AndroidMachineIdentityProvider(context),
            manufacturer = Build.MANUFACTURER ?: "",
            model = Build.MODEL ?: "",
        )
    }
}
