package com.hermes.agent.tools.environments

import java.security.MessageDigest

/**
 * Path-component helpers — asal roop: `tools/environments/path_utils.py`.
 *
 * Persistent sandbox ka host directory task_id se banta hai, aur woh naam phir
 * Docker bind spec ya Singularity overlay directory ka source banta hai —
 * isliye har backend ek hi collision-safe mapping use karta hai.
 */
private val SANDBOX_DIR_UNSAFE_RE: Regex = Regex("[^A-Za-z0-9._-]")
private const val SANDBOX_DIR_MAX_LEN: Int = 128
private const val SANDBOX_DIR_HASH_LEN: Int = 12

/**
 * Bind-mountable directory naam task_id ke liye. Pehle se safe naam waisa hi
 * laut-ta hai (existing sandbox locations bachte hain); rewritten naam digest
 * carry karta hai (substitution injective nahi hai: `a:b` aur `a_b` state share
 * na karein).
 */
fun sanitizeTaskIdForPath(taskId: String): String {
    if (taskId.isEmpty()) return "default"
    val cleaned = SANDBOX_DIR_UNSAFE_RE.replace(taskId, "_")
    if (cleaned == taskId && taskId.length <= SANDBOX_DIR_MAX_LEN &&
        taskId != "." && taskId != ".." && !taskId.endsWith(".") && !taskId.endsWith(" ")
    ) {
        return taskId
    }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(taskId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .substring(0, SANDBOX_DIR_HASH_LEN)
    val stem = cleaned.substring(0, minOf(cleaned.length, SANDBOX_DIR_MAX_LEN - SANDBOX_DIR_HASH_LEN - 1))
        .trim('.', '_')
    return "${stem.ifEmpty { "task" }}-$digest"
}
