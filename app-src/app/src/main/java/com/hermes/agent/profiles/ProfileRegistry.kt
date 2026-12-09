package com.hermes.agent.profiles

import com.hermes.agent.agent.GoalStore
import com.hermes.agent.config.HermesConfig
import com.hermes.agent.core.SessionDB
import com.hermes.agent.cron.CronStore
import com.hermes.agent.memory.MemoryStore
import com.hermes.agent.persona.PersonaStore
import com.hermes.agent.providers.CredentialPool
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.skills.SkillManager
import com.hermes.agent.tools.FileSandbox
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.FileAlreadyExistsException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Profiles — PARITY_LIST §4 (asal `hermes_cli/profiles.py` +
 * `hermes_constants.py` ke profile hisse ka Android roop).
 *
 * Asal model: har profile ek alag HERMES_HOME hai — **default
 * profile ka home installation root khud hai**, naam wale
 * profiles `<root>/profiles/<id>/` me rehte hain. Profiles
 * jaan-bujh kar alag dweep (islands) hain: koi live inheritance
 * nahi; `--clone` sirf banne ke samay copy karta hai, uske baad
 * har profile apni raah par hai. Sticky active profile
 * `<root>/active_profile` text file me rehta hai ("default" =
 * file hi nahi).
 *
 * Android mapping (ek hi app, ek hi process):
 * - App ka `filesDir` hi Hermes root hai. **Default profile =
 *   aaj ka layout hu-ba-hu** — wahi prefs naam, wahi Room DB
 *   naam, wahi `hermes_memory`/`skills`/`cron` folders. Koi data
 *   kahin move NAHI hota; maujooda files hi default profile ka
 *   data hain.
 * - Naam wala profile: file-based stores uske home
 *   (`filesDir/profiles/<id>/`) ke andar Python wale naam se
 *   (`memories/`, `skills/`, `cron/`, `workspace/`...), aur
 *   prefs/Room wale stores **naam-suffix** se alag hote hain
 *   (jaise `hermes_persona_coder`, `hermes_sessions_coder.db`) —
 *   Android par SharedPreferences/Room naam se hi bante hain,
 *   isliye alagav ka yahi saaf roop hai.
 * - Active pointer asal ki tarah ek text file hai
 *   (`filesDir/active_profile`). HermesApp apne saare stores
 *   isi registry se resolve karke banata hai — is process me
 *   bane hue stores switch ke baad bhi wahi rehte hain (asal me
 *   bhi chalta hua gateway apna home nahi badalta; `profile use`
 *   aane wale invocations ke liye sticky default badalta hai).
 *
 * Pehchan (identity): profiles/ ke neeche koi folder tabhi
 * profile hai jab usme pehchan ka koi nishan ho (asal
 * `_PROFILE_IDENTITY_MARKERS` + Android ka `profile.json`) aur
 * woh tombstone (`.deleted/<name>`) na ho — side-effect se bane
 * khaali folder kabhi list nahi hote.
 *
 * Yeh class sirf `java.io.File` par chalti hai (koi Android
 * dependency nahi) taaki iske niyam saaf jaanche ja saken.
 * Saare tareeke synchronous file IO hain — asal Python ki
 * tarah; lambe kaam (clone/delete) caller background thread
 * par rakhe.
 */

/** Ek profile ki saar-jankari — asal `ProfileInfo` ka Android roop. */
data class ProfileInfo(
    val name: String,
    val homeDir: File,
    val isDefault: Boolean,
    val isActive: Boolean,
    val displayName: String = "",
    val description: String = "",
    val descriptionAuto: Boolean = false,
    val previousNames: List<String> = emptyList(),
    val skillCount: Int = 0
) {
    /** Asal `format_profile_label` — `display_name (id)` ya sirf id. */
    val label: String
        get() = if (displayName.isNotBlank() && displayName != name) {
            "$displayName ($name)"
        } else {
            name
        }
}

/** `profile.json` ki field-waard jankari — asal `profile.yaml` meta ka roop. */
@Serializable
data class ProfileMeta(
    val description: String = "",
    @SerialName("description_auto") val descriptionAuto: Boolean = false,
    @SerialName("display_name") val displayName: String = "",
    @SerialName("previous_names") val previousNames: List<String> = emptyList()
)

class ProfileRegistry(private val rootDir: File) {

    // ------------------------------------------------------------------
    // Naam ke niyam (asal normalize/validate/suggest)
    // ------------------------------------------------------------------

    /**
     * Canonical profile id — asal `normalize_profile_name`:
     * trim + lowercase, `default` case-insensitive roop se wahi.
     * Khaali naam par [IllegalArgumentException].
     */
    fun normalizeProfileName(name: String): String {
        val stripped = name.trim()
        require(stripped.isNotEmpty()) { "profile name cannot be empty" }
        if (stripped.equals(DEFAULT_PROFILE, ignoreCase = true)) return DEFAULT_PROFILE
        return stripped.lowercase()
    }

    /**
     * Asal `validate_profile_name` — pehle se canonical naam ke
     * liye. `default` hamesha chalti hai; reserved naam aur
     * regex se bahar ke naam par [IllegalArgumentException].
     */
    fun validateProfileName(name: String) {
        if (name == DEFAULT_PROFILE) return
        if (!PROFILE_ID_REGEX.matches(name)) {
            throw IllegalArgumentException(invalidNameMessage(name))
        }
        if (name in RESERVED_NAMES) {
            throw IllegalArgumentException(
                "Profile name '$name' is reserved — it collides with either " +
                    "the Hermes installation itself or a common system binary. " +
                    "Pick a different name."
            )
        }
    }

    /** normalize + validate ek saath — canonical id wapas. */
    fun canonicalValidName(name: String): String {
        val canon = normalizeProfileName(name)
        validateProfileName(canon)
        return canon
    }

    /** Asal `_suggest_profile_name` — galat naam se behtar sujhav. */
    fun suggestProfileName(name: String): String {
        val candidate = name.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .trim('-', '_')
            .take(64)
        return if (PROFILE_ID_REGEX.matches(candidate)) candidate else "my-work"
    }

    private fun invalidNameMessage(name: String): String {
        val suggestion = suggestProfileName(name)
        return "'$name' is not a valid profile name. $NAME_RULE " +
            "(for example: $suggestion). Then create it with that name."
    }

    private fun missingProfileError(canon: String): FileNotFoundException =
        FileNotFoundException(
            "Profile '$canon' does not exist. Create it first (profile create $canon)."
        )

    private fun unknownProfileError(canon: String): FileNotFoundException =
        FileNotFoundException("No profile named '$canon'. See your profiles with: profile list")

    private fun profileExistsError(canon: String): FileAlreadyExistsException =
        FileAlreadyExistsException(
            File(profilesRoot(), canon).path,
            null,
            "A profile named '$canon' already exists. Switch to it, " +
                "see all profiles with: profile list, or choose a different name."
        )

    // ------------------------------------------------------------------
    // Raaste (paths)
    // ------------------------------------------------------------------

    /** Default profile ka home — root khud (asal `~/.hermes`). */
    fun defaultHome(): File = rootDir

    /** Naam wale profiles ki jad — hamesha root ke neeche (asal `_get_profiles_root`). */
    fun profilesRoot(): File = File(rootDir, PROFILES_DIR_NAME)

    /**
     * Profile naam → uska home folder. Asal `get_profile_dir` ki
     * tarah fail-closed: `default` → root; naam wala → regex
     * jaanch ke baad `profiles/<id>` (reserved-soochi yaha lagu
     * NAHI hoti — pehle se bana koi folder resolve hota rehta
     * hai, asal ki tarah).
     */
    fun profileDir(name: String): File {
        val canon = normalizeProfileName(name)
        if (canon == DEFAULT_PROFILE) return rootDir
        if (!PROFILE_ID_REGEX.matches(canon)) {
            throw IllegalArgumentException(invalidNameMessage(canon))
        }
        return File(profilesRoot(), canon)
    }

    // ------------------------------------------------------------------
    // Store resolution — har store ka per-profile naam/folder.
    // Default profile par har value aaj ki hi hai (koi badlav nahi).
    // ------------------------------------------------------------------

    /** Sessions ki Room DB ka naam (asal state.db ka per-profile roop). */
    fun sessionDbName(name: String): String {
        val canon = normalizeProfileName(name)
        if (canon == DEFAULT_PROFILE) return SessionDB.DB_NAME
        return SessionDB.DB_NAME.removeSuffix(".db") + "_" + canon + ".db"
    }

    /** Persona ki SharedPreferences file ka naam. */
    fun personaPrefsName(name: String): String = prefsNameFor(PersonaStore.PREFS_NAME, name)

    /** Provider chunav (ProviderConfigStore) ki prefs file ka naam. */
    fun providerConfigPrefsName(name: String): String =
        prefsNameFor(ProviderConfigStore.PREFS_NAME, name)

    /** Provider keys (ProviderKeyStore, encrypted) ki prefs file ka naam. */
    fun providerKeysPrefsName(name: String): String =
        prefsNameFor(ProviderKeyStore.PREFS_NAME, name)

    /** Kendriya config tree (HermesConfig) ki prefs file ka naam. */
    fun configPrefsName(name: String): String = prefsNameFor(HermesConfig.PREFS_FILE, name)

    /** Credential pool ke haal (cooldown wagairah) ki prefs file ka naam. */
    fun credentialPoolPrefsName(name: String): String =
        prefsNameFor(CredentialPool.PREFS_NAME, name)

    private fun prefsNameFor(base: String, name: String): String {
        val canon = normalizeProfileName(name)
        return if (canon == DEFAULT_PROFILE) base else base + "_" + canon
    }

    /**
     * Built-in memory files (MEMORY.md/USER.md) ka folder.
     * Default profile par aaj wala `hermes_memory` hi rehta hai
     * (data wahi hai, move nahi hota); naam wale profile me
     * asal layout wala `memories/`.
     */
    fun memoryDir(name: String): File {
        val canon = normalizeProfileName(name)
        return if (canon == DEFAULT_PROFILE) {
            File(rootDir, MemoryStore.DIR_NAME)
        } else {
            File(profileDir(canon), "memories")
        }
    }

    /** Skills ka folder — dono roop me home ke andar `skills/`. */
    fun skillsDir(name: String): File = File(profileDir(name), SkillManager.DIR_NAME)

    /** Cron jobs ka folder — dono roop me home ke andar `cron/`. */
    fun cronDir(name: String): File = File(profileDir(name), CronStore.DIR_NAME)

    /** Goals ka folder — dono roop me home ke andar `goals/`. */
    fun goalsDir(name: String): File = File(profileDir(name), GoalStore.DIR_NAME)

    /**
     * File tools ka sandbox root. Default par aaj wala
     * `agent-files`; naam wale profile me asal bootstrap
     * layout ka `workspace/`.
     */
    fun sandboxRoot(name: String): File {
        val canon = normalizeProfileName(name)
        return if (canon == DEFAULT_PROFILE) {
            File(rootDir, FileSandbox.DIR_NAME)
        } else {
            File(profileDir(canon), "workspace")
        }
    }

    // ------------------------------------------------------------------
    // Pehchan aur tombstone (asal hermes_constants ke niyam)
    // ------------------------------------------------------------------

    /** Folder me profile ki pehchan ka koi nishan hai? */
    fun hasIdentity(dir: File): Boolean =
        IDENTITY_MARKERS.any { marker ->
            val f = File(dir, marker)
            f.isFile || f.isSymbolicLink()
        }

    private fun tombstoneFile(dir: File): File =
        File(File(profilesRoot(), DELETED_DIR_NAME), dir.name)

    /** Profile mitaya gaya tha (tombstone maujood hai)? */
    fun isDeleted(dir: File): Boolean = tombstoneFile(dir).exists()

    /** Tombstone lagao — asal `mark_named_profile_deleted`. */
    fun markDeleted(dir: File) {
        val marker = tombstoneFile(dir)
        marker.parentFile?.mkdirs()
        marker.writeText("deleted\n")
    }

    /** Tombstone hatao — asal `clear_named_profile_deleted`. */
    fun clearDeleted(dir: File) {
        tombstoneFile(dir).delete()
    }

    /** Naam wala profile zinda hai: folder + pehchan + tombstone nahi. */
    fun isLiveProfile(name: String): Boolean {
        val canon = try {
            normalizeProfileName(name)
        } catch (e: IllegalArgumentException) {
            return false
        }
        if (canon == DEFAULT_PROFILE) return true
        val dir = try {
            profileDir(canon)
        } catch (e: IllegalArgumentException) {
            return false
        }
        return dir.isDirectory && hasIdentity(dir) && !isDeleted(dir)
    }

    /** Asal `profile_exists` — default hamesha, naam wala sirf zinda ho toh. */
    fun profileExists(name: String): Boolean = isLiveProfile(name)

    // ------------------------------------------------------------------
    // Soochi (list)
    // ------------------------------------------------------------------

    /** Sirf naam — asal `list_profile_names` (default + zinda naam wale). */
    fun listProfileNames(): List<String> {
        val names = mutableListOf(DEFAULT_PROFILE)
        names.addAll(namedProfileDirs().map { it.name })
        return names
    }

    /** Poori jankari ke saath soochi — asal `list_profiles`. */
    fun listProfiles(): List<ProfileInfo> {
        val active = resolveActiveProfile()
        val out = ArrayList<ProfileInfo>()
        if (rootDir.isDirectory) {
            out.add(profileInfo(DEFAULT_PROFILE, rootDir, isDefault = true, active = active))
        }
        for (dir in namedProfileDirs()) {
            out.add(profileInfo(dir.name, dir, isDefault = false, active = active))
        }
        return out
    }

    private fun namedProfileDirs(): List<File> {
        val root = profilesRoot()
        if (!root.isDirectory) return emptyList()
        val entries = root.listFiles() ?: return emptyList()
        return entries
            .filter { entry ->
                entry.isDirectory &&
                    entry.name != DEFAULT_PROFILE &&
                    PROFILE_ID_REGEX.matches(entry.name) &&
                    hasIdentity(entry) &&
                    !isDeleted(entry)
            }
            .sortedBy { it.name }
    }

    private fun profileInfo(
        name: String,
        dir: File,
        isDefault: Boolean,
        active: String
    ): ProfileInfo {
        val meta = readProfileMeta(dir)
        return ProfileInfo(
            name = name,
            homeDir = dir,
            isDefault = isDefault,
            isActive = name == active,
            displayName = meta.displayName,
            description = meta.description,
            descriptionAuto = meta.descriptionAuto,
            previousNames = meta.previousNames,
            skillCount = countSkills(dir)
        )
    }

    /** Skills ginati — asal `_count_skills` (SKILL.md wali files). */
    fun countSkills(profileDir: File): Int {
        val skills = File(profileDir, SkillManager.DIR_NAME)
        if (!skills.isDirectory) return 0
        var count = 0
        skills.walkTopDown().forEach { f ->
            if (f.isFile && f.name == SkillManager.SKILL_FILE) count++
        }
        return count
    }

    // ------------------------------------------------------------------
    // profile.json meta (asal profile.yaml ka Android roop)
    // ------------------------------------------------------------------

    /**
     * Meta padho — asal `read_profile_meta`. File na ho ya kharab
     * ho toh khaali meta; kabhi crash nahi (ek profile ki kharab
     * file poori soochi nahi todti).
     */
    fun readProfileMeta(profileDir: File): ProfileMeta {
        val file = File(profileDir, META_FILE_NAME)
        if (!file.isFile) return ProfileMeta()
        return try {
            json.decodeFromString(ProfileMeta.serializer(), file.readText())
        } catch (e: Exception) {
            ProfileMeta()
        }
    }

    /**
     * Meta likho — asal `write_profile_meta`: sirf diye gaye
     * field badalte hain, baaki (anjaan field samet) bache
     * rehte hain. Likhai atomic hai (tmp + rename).
     */
    fun writeProfileMeta(
        profileDir: File,
        description: String? = null,
        descriptionAuto: Boolean? = null,
        displayName: String? = null,
        previousNames: List<String>? = null
    ) {
        require(profileDir.isDirectory) { "profile directory does not exist: $profileDir" }
        val path = File(profileDir, META_FILE_NAME)
        val existing = readMetaObject(path)
        val merged = buildJsonObject {
            for ((key, value) in existing) put(key, value)
            if (description != null) put("description", JsonPrimitive(description.trim()))
            if (descriptionAuto != null) put("description_auto", JsonPrimitive(descriptionAuto))
            if (displayName != null) {
                val cleaned = displayName.trim()
                if (cleaned.isNotEmpty()) {
                    put("display_name", JsonPrimitive(cleaned))
                } else {
                    // Khaali = key hi hatao (asal display_name saaf karna).
                    // buildJsonObject me remove nahi hota — neeche dekho.
                }
            }
            if (previousNames != null) {
                val cleaned = cleanPreviousNames(previousNames)
                if (cleaned.isNotEmpty()) {
                    put(
                        "previous_names",
                        JsonArray(cleaned.map { JsonPrimitive(it) })
                    )
                }
            }
        }
        // display_name/previous_names ki khaali-hatana wali shakha:
        // buildJsonObject ke baad mutable nakal par lagu hoti hai.
        val finalObj = JsonObject(
            merged.toMutableMap().apply {
                if (displayName != null && displayName.isBlank()) remove("display_name")
                if (previousNames != null && cleanPreviousNames(previousNames).isEmpty()) {
                    remove("previous_names")
                }
            }
        )
        atomicWriteText(path, json.encodeToString(JsonObject.serializer(), finalObj))
    }

    private fun readMetaObject(path: File): JsonObject {
        if (!path.isFile) return JsonObject(emptyMap())
        return try {
            json.parseToJsonElement(path.readText()).jsonObject
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
    }

    /** Asal `_clean_previous_names` — saaf, bina dohraaye, kram ke saath. */
    fun cleanPreviousNames(raw: List<String>): List<String> {
        val cleaned = ArrayList<String>()
        val seen = HashSet<String>()
        for (item in raw) {
            val name = item.trim()
            if (name.isNotEmpty() && seen.add(name)) cleaned.add(name)
        }
        return cleaned
    }

    /**
     * Presentation-only display naam rakho/saaf karo — asal
     * `set_profile_display_name`. 64 akshar se lamba mana hai.
     * Rakha hua saaf naam wapas milta hai.
     */
    fun setProfileDisplayName(profileName: String, displayName: String): String {
        val (_, dir) = existingProfileDir(profileName)
        val cleaned = displayName.trim()
        require(cleaned.length <= 64) {
            "Display name too long (${cleaned.length} chars, max 64)."
        }
        writeProfileMeta(dir, displayName = cleaned)
        return cleaned
    }

    // ------------------------------------------------------------------
    // Active profile (sticky pointer — asal active_profile file)
    // ------------------------------------------------------------------

    private fun activeProfileFile(): File = File(rootDir, ACTIVE_PROFILE_FILE_NAME)

    /**
     * Rakha hua sticky naam — asal `get_active_profile`. File na
     * ho/khaali ho/kharab ho toh "default". Naam ki maujoodgi
     * yaha NAHI jaanchi jaati (asal bhi nahi jaanchta).
     */
    fun getActiveProfile(): String {
        val file = activeProfileFile()
        return try {
            val name = file.readText().removePrefix("\uFEFF").trim()
            if (name.isEmpty()) DEFAULT_PROFILE else name
        } catch (e: Exception) {
            DEFAULT_PROFILE
        }
    }

    /**
     * Asli kaam ka active naam: rakha hua naam agar zinda
     * profile hai toh wahi, warna "default" — HermesApp apne
     * stores isi se resolve karta hai, taaki miti hui profile
     * ka bacha hua pointer khaali stores na bana de.
     */
    fun resolveActiveProfile(): String {
        val stored = getActiveProfile()
        if (stored == DEFAULT_PROFILE) return DEFAULT_PROFILE
        return if (isLiveProfile(stored)) normalizeProfileName(stored) else DEFAULT_PROFILE
    }

    /**
     * Sticky active profile badlo — asal `set_active_profile`.
     * `default` = pointer file mitana. Naam wala profile pehle
     * se maujood (zinda) hona chahiye.
     */
    fun setActiveProfile(name: String) {
        val canon = canonicalValidName(name)
        if (canon != DEFAULT_PROFILE && !profileExists(canon)) {
            throw missingProfileError(canon)
        }
        val path = activeProfileFile()
        path.parentFile?.mkdirs()
        if (canon == DEFAULT_PROFILE) {
            path.delete()
        } else {
            atomicWriteText(path, canon + "\n")
        }
    }

    /** Active pointer agar *old* par tha toh *new* par le jao — kabhi crash nahi. */
    private fun retargetActiveProfile(old: String, new: String) {
        try {
            if (getActiveProfile() == old) setActiveProfile(new)
        } catch (e: Exception) {
            // Asal bhi suppress karta hai — rename/delete isse nahi rukta.
        }
    }

    // ------------------------------------------------------------------
    // Create
    // ------------------------------------------------------------------

    /**
     * Naya profile banao — asal `create_profile` ka Android roop.
     *
     * Layout pehle ek chhupe staging folder
     * (`profiles/.<name>.staging`) me banta hai, phir ek rename
     * se publish hota hai — aadha bana profile kabhi soochi me
     * nahi aata (asal ki staging wali chaal).
     *
     * [cloneFrom] diya ho toh file-based hissa copy hota hai:
     * skills ka poora ped + `memories/MEMORY.md`/`USER.md`
     * (asal `_CLONE_SUBDIR_FILES` + skills copy). Prefs-based
     * hissa (persona incl. SOUL text, provider chunav/config
     * tree, encrypted keys — asal `config.yaml`/`.env`/`SOUL.md`
     * ke Android roop) [ProfileStateCloner] se banta hai;
     * HermesApp ka `createProfile` dono ko jodta hai. Sessions,
     * cron jobs aur goals history hain — clone me NAHI aate
     * (asal clone-all bhi inhe chhodta hai).
     *
     * Bina clone ke naya profile khaali prefs se shuru hota
     * hai (persona/config ke code-defaults apne aap lagte
     * hain); model chunav ka seed HermesApp apne star par
     * karta hai (asal `_seed_model_config` ka roop).
     *
     * @return naye profile ka home folder.
     */
    fun createProfile(
        name: String,
        cloneFrom: String? = null,
        description: String? = null,
        noSkills: Boolean = false
    ): File {
        require(!(noSkills && cloneFrom != null)) {
            "noSkills is mutually exclusive with cloneFrom (cloning explicitly " +
                "copies skills from the source profile)."
        }
        val canon = canonicalValidName(name)
        require(canon != DEFAULT_PROFILE) {
            "Cannot create a profile named 'default' — it is the built-in profile."
        }
        val targetDir = profileDir(canon)
        if (targetDir.exists() && !hasIdentity(targetDir)) {
            if (isDeleted(targetDir)) {
                // Mitane ke baad ka khaali khol — soochi me kabhi
                // tha hi nahi, surakshit badla ja sakta hai.
                targetDir.deleteRecursively()
            } else {
                // Zinda par pehchan-rahit folder: andar user ki
                // files ho sakti hain — fail closed, kabhi udao mat.
                throw FileAlreadyExistsException(
                    targetDir.path,
                    null,
                    "Cannot create profile '$canon': $targetDir exists but " +
                        "carries no profile identity file, so it is not listed as a " +
                        "profile. Move or remove that directory first."
                )
            }
        }
        if (targetDir.exists()) throw profileExistsError(canon)

        val sourceDir: File? = if (cloneFrom != null) {
            val sourceCanon = canonicalValidName(cloneFrom)
            val dir = profileDir(sourceCanon)
            if (sourceCanon != DEFAULT_PROFILE && !isLiveProfile(sourceCanon)) {
                throw missingProfileError(sourceCanon)
            }
            if (!dir.isDirectory) throw missingProfileError(sourceCanon)
            dir
        } else {
            null
        }

        clearDeleted(targetDir)
        val staging = stagingDirFor(targetDir)
        try {
            bootstrapProfileDir(staging, sourceDir)
            finishProfileLayout(staging, noSkills = noSkills, description = description)
            if (!staging.renameTo(targetDir)) {
                // Ek hi filesystem par rename aam taur par hota
                // hai; na ho toh copy + delete ka fallback.
                staging.copyRecursively(targetDir, overwrite = false)
                staging.deleteRecursively()
            }
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw e
        }
        return targetDir
    }

    private fun stagingDirFor(profileDir: File): File {
        val staging = File(profilesRoot(), ".${profileDir.name}.staging")
        profilesRoot().mkdirs()
        if (staging.isFile) {
            staging.delete()
        } else if (staging.isDirectory) {
            staging.deleteRecursively()
        }
        return staging
    }

    /** Bootstrap layout + (clone ho toh) file-based copy — asal `_bootstrap_profile_dir`. */
    private fun bootstrapProfileDir(staging: File, sourceDir: File?) {
        staging.mkdirs()
        for (subdir in PROFILE_DIRS) {
            File(staging, subdir).mkdirs()
        }
        if (sourceDir == null) return
        // Skills ka poora ped (asal copytree, gair-zaroori
        // kachra chhod kar).
        val sourceName = if (sourceDir == rootDir) {
            DEFAULT_PROFILE
        } else {
            sourceDir.name
        }
        val sourceSkills = skillsDir(sourceName)
        if (sourceSkills.isDirectory) {
            copyTree(sourceSkills, File(staging, SkillManager.DIR_NAME))
        }
        // Memory identity files (asal _CLONE_SUBDIR_FILES).
        val sourceMemory = memoryDir(sourceName)
        for (fileName in listOf("MEMORY.md", "USER.md")) {
            val src = File(sourceMemory, fileName)
            if (src.isFile) {
                src.copyTo(File(File(staging, "memories"), fileName), overwrite = true)
            }
        }
    }

    /** Pehle din wale seed — asal `_finish_profile_layout` ka Android roop. */
    private fun finishProfileLayout(staging: File, noSkills: Boolean, description: String?) {
        if (noSkills) {
            File(staging, NO_BUNDLED_SKILLS_MARKER).writeText(
                "This profile opted out of bundled-skill seeding " +
                    "(profile create with noSkills).\n" +
                    "Delete this file to re-enable sync.\n"
            )
        }
        // profile.json hi Android ki pehchan hai — har naye
        // profile me banta hai (asal .env/SOUL.md seed ka roop).
        writeProfileMeta(
            staging,
            description = description?.trim()?.takeIf { it.isNotEmpty() },
            descriptionAuto = if (description.isNullOrBlank()) null else false
        )
    }

    // ------------------------------------------------------------------
    // Delete
    // ------------------------------------------------------------------

    /**
     * Profile mitayo — asal `delete_profile` ka Android roop.
     * Default kabhi nahi mit-ta. Pehle tombstone lagta hai
     * (taaki koi aur pathak aadhi-miti haalat ko zinda na
     * samjhe), phir poora ped udta hai, phir active pointer
     * (agar isi par tha) default par wapas jata hai.
     *
     * @return mitaye gaye profile ka (purana) home folder.
     */
    fun deleteProfile(name: String): File {
        val canon = normalizeProfileName(name)
        require(canon != DEFAULT_PROFILE) {
            "Cannot delete the default profile. To remove everything, uninstall the app."
        }
        val (_, profileDir) = existingProfileDir(canon)

        markDeleted(profileDir)
        val removed = profileDir.deleteRecursively()
        val removeFailed = profileDir.exists() && !removed
        retargetActiveProfile(canon, DEFAULT_PROFILE)
        if (removeFailed) {
            throw IllegalStateException("Could not remove profile directory $profileDir")
        }
        return profileDir
    }

    // ------------------------------------------------------------------
    // Rename
    // ------------------------------------------------------------------

    /**
     * Naam badlo — asal `rename_profile`. Default profile ka
     * "rename" sirf presentation hai: canonical id `default`
     * rehta hai, naya naam display_name ban jata hai. Naam wale
     * profile ka folder sach me move hota hai, purana naam
     * `previous_names` me darj hota hai, aur active pointer
     * (agar isi par tha) saath chalta hai.
     *
     * @return profile ka (naya) home folder.
     */
    fun renameProfile(oldName: String, newName: String): File {
        val oldCanon = canonicalValidName(oldName)
        if (oldCanon == DEFAULT_PROFILE) {
            require(newName.trim().isNotEmpty()) { "Display name cannot be empty." }
            setProfileDisplayName(DEFAULT_PROFILE, newName)
            return rootDir
        }
        val newCanon = canonicalValidName(newName)
        require(newCanon != DEFAULT_PROFILE) {
            "Cannot rename to 'default' — it is reserved."
        }
        val oldDir = profileDir(oldCanon)
        if (!oldDir.isDirectory) throw unknownProfileError(oldCanon)
        val newDir = profileDir(newCanon)
        if (newDir.exists()) throw profileExistsError(newCanon)

        if (!oldDir.renameTo(newDir)) {
            // Fallback: copy + delete (asal rename fail par ruk
            // jata hai; Android par ek hi parent me rename aam
            // taur par safal hota hai, yeh sirf bachaav hai).
            oldDir.copyRecursively(newDir, overwrite = false)
            if (!oldDir.deleteRecursively() && oldDir.exists()) {
                newDir.deleteRecursively()
                throw IllegalStateException("Could not rename $oldDir to $newDir")
            }
        }
        // Naye naam ke liye purana tombstone (agar us naam ka
        // koi purana mita profile tha) saaf — warna naya
        // profile mita hua dikhega.
        clearDeleted(newDir)
        // Rename ka nishan: purana naam previous_names me
        // (asal _record_profile_rename). Galti par rename
        // fail NAHI hota — yeh sirf meta hai.
        try {
            val meta = readProfileMeta(newDir)
            writeProfileMeta(
                newDir,
                previousNames = cleanPreviousNames(meta.previousNames + oldCanon)
            )
        } catch (e: Exception) {
            // best-effort — asal ki tarah
        }
        retargetActiveProfile(oldCanon, newCanon)
        return newDir
    }

    // ------------------------------------------------------------------
    // Sahayak (helpers)
    // ------------------------------------------------------------------

    /** (canon, dir) maujooda profile ke liye; na ho toh FileNotFoundException. */
    private fun existingProfileDir(name: String): Pair<String, File> {
        val canon = canonicalValidName(name)
        val dir = profileDir(canon)
        if (!dir.isDirectory) throw unknownProfileError(canon)
        return canon to dir
    }

    /** Atomic text write — tmp + rename, fallback copy (CronStore wala pakka pattern). */
    private fun atomicWriteText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    /**
     * Ped copy — asal `_non_exportable_entries` ke niyam se:
     * `__pycache__`, `*.sock`/`*.tmp`/`*.pyc`/`*.pyo` aur
     * gair-aam files (socket/FIFO) chhod di jati hain.
     */
    private fun copyTree(source: File, target: File) {
        if (!source.isDirectory) return
        target.mkdirs()
        val entries = source.listFiles() ?: return
        for (entry in entries) {
            if (entry.name == "__pycache__" ||
                entry.name.endsWith(".sock") || entry.name.endsWith(".tmp") ||
                entry.name.endsWith(".pyc") || entry.name.endsWith(".pyo")
            ) {
                continue
            }
            val dest = File(target, entry.name)
            if (entry.isDirectory) {
                copyTree(entry, dest)
            } else if (entry.isFile) {
                entry.copyTo(dest, overwrite = true)
            }
            // Symlink/dukan-daar khaas files: asal ki tarah
            // symlink banta hai toh copyTo uska content le
            // aata hai; baaki khaas files chhod di jati hain.
        }
    }

    private fun File.isSymbolicLink(): Boolean =
        java.nio.file.Files.isSymbolicLink(toPath())

    companion object {
        /** Built-in profile ka canonical naam. */
        const val DEFAULT_PROFILE: String = "default"

        /** Asal `hermes_constants.PROFILE_ID_RE` hu-ba-hu. */
        val PROFILE_ID_REGEX: Regex = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

        /** Naam jo profile ke liye kabhi nahi milte (asal `_RESERVED_NAMES`). */
        val RESERVED_NAMES: Set<String> = setOf("hermes", "default", "test", "tmp", "root", "sudo")

        /** Naam ka niyam — asal `_PROFILE_NAME_RULE` akshar-dar-akshar. */
        const val NAME_RULE: String =
            "Use lowercase letters, numbers, '-' or '_', starting with a letter or number, " +
                "up to 64 characters"

        /** Har naye profile me bante wale folder — asal `_PROFILE_DIRS`. */
        val PROFILE_DIRS: List<String> = listOf(
            "memories", "sessions", "skills", "skins", "logs",
            "plans", "workspace", "cron", "home"
        )

        /**
         * Pehchan ke nishan — asal `_PROFILE_IDENTITY_MARKERS`
         * + Android ka `profile.json` (uska meta file roop).
         */
        val IDENTITY_MARKERS: List<String> = listOf(
            "config.yaml", ".env", "SOUL.md", "profile.yaml",
            "auth.json", "state.db", "profile.json"
        )

        /** Bundled skills na seed karne ka nishan — asal `NO_BUNDLED_SKILLS_MARKER`. */
        const val NO_BUNDLED_SKILLS_MARKER: String = ".no-bundled-skills"

        const val PROFILES_DIR_NAME: String = "profiles"
        const val DELETED_DIR_NAME: String = ".deleted"
        const val ACTIVE_PROFILE_FILE_NAME: String = "active_profile"
        const val META_FILE_NAME: String = "profile.json"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            prettyPrint = true
        }
    }
}
