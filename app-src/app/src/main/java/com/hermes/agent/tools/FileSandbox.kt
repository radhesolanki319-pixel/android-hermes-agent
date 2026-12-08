package com.hermes.agent.tools

import java.io.File

/**
 * File sandbox — agent ke file tools sirf is root ke andar kaam karte
 * hain (FINAL_PLAN Kadam 5).
 *
 * Asal roop: `tools/file_tools.py` + `file_tools_paths.py` ki path
 * guards (aur `write_approval.py`). Android app ke paas asal shell
 * nahi hai, isliye file tools ka daira app ke apne private folder
 * (`filesDir/agent-files`) tak seemit hai — bahar ki file (dusri app
 * ki private files, system files) chhooi hi nahi ja sakti.
 *
 * Niyam:
 * - Relative path root ke andar jodta hai; absolute path sirf tab jab
 *   woh root ke andar ho.
 * - `..` se bahar nikalne ki koshish par `null` (BLOCKED — ApprovalGate
 *   bhi yahi dekhta hai).
 * - Symlink se bahar nikalna bhi canonical path se pakda jata hai.
 */
object FileSandbox {
    /** Sandbox folder ka naam (app ke filesDir ke andar). */
    const val DIR_NAME: String = "agent-files"

    /**
     * Diye gaye path ko sandbox ke andar suljhao. Bahar jaye toh null.
     * Khaali path bhi null hai.
     */
    fun resolve(root: File, path: String): File? {
        if (path.isBlank()) return null
        val cleaned = path.trim().replace('\\', '/')
        val candidate = if (cleaned.startsWith("/")) {
            File(cleaned)
        } else {
            File(root, cleaned)
        }
        return try {
            val canonicalRoot = root.canonicalFile
            val canonical = candidate.canonicalFile
            if (canonical == canonicalRoot || canonical.path.startsWith(canonicalRoot.path + File.separator)) {
                canonical
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Root banao (na ho toh) — na bane toh false. */
    fun ensureRoot(root: File): Boolean = try {
        if (root.exists()) root.isDirectory else root.mkdirs()
    } catch (e: Exception) {
        false
    }
}
