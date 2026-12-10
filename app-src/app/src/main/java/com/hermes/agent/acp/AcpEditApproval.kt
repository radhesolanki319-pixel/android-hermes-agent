package com.hermes.agent.acp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * ACP edit approval — asal `edit_approval.py` ka port.
 *
 * ACP turn ke dauraan file badalne se pehle client se poochha jata hai.
 * Yeh guard sirf ACP session me bandha hota hai (ThreadLocal) — CLI,
 * gateway aur baaki sessions ise chhoo-te bhi nahi hain.
 *
 * Policies (mode se aati hain):
 * - "ask" — har baar poochho.
 * - "workspace_session" — workspace + temp-dir ke edits auto-allow,
 *   sensitive paths phir bhi poochhe jayenge.
 * - "session" — is session ke saare edits auto-allow, sensitive ko chhod kar.
 */
object AcpEditApproval {

    const val AUTO_APPROVE_ASK = "ask"
    const val AUTO_APPROVE_WORKSPACE = "workspace_session"
    const val AUTO_APPROVE_SESSION = "session"

    /** Sensitive naam — in par auto-approve kabhi nahi chalta. */
    val SENSITIVE_AUTO_APPROVE_NAMES = setOf(
        ".env", ".env.local", ".env.production", "id_rsa", "id_ed25519",
    )

    /** Ek proposed single-file edit jo client ko dikhaya ja sakta hai. */
    data class EditProposal(
        val toolName: String,
        val path: String,
        val oldText: String?,
        val newText: String,
        val arguments: Map<String, Any?>,
        /** Asal me chhooe jane wale saare paths (V4A multi-file me). */
        val paths: List<String> = emptyList(),
    )

    private val v4aFileRegex = Regex("""^\*\*\*\s+(?:Update|Add|Delete)\s+File:\s*(.+)$""", RegexOption.MULTILINE)
    private val v4aMoveRegex = Regex("""^\*\*\*\s+Move\s+File:\s*(.+?)\s*->\s*(.+)$""", RegexOption.MULTILINE)

    private var editApprovalCounter = 0L

    /** ACP edit approval requester — ek turn ke liye bandha hota hai. */
    fun interface EditApprovalRequester {
        fun request(proposal: EditProposal): Boolean
    }

    /** ContextVar ka Kotlin roop — ek thread par ek requester. */
    private val requesterHolder = ThreadLocal<EditApprovalRequester?>()

    /** Is thread par requester bandho; pehle wala wapas milta hai. */
    fun setEditApprovalRequester(requester: EditApprovalRequester?): EditApprovalRequester? {
        val previous = requesterHolder.get()
        requesterHolder.set(requester)
        return previous
    }

    /** Pehle wala requester wapas lagao. */
    fun resetEditApprovalRequester(previous: EditApprovalRequester?) {
        requesterHolder.set(previous)
    }

    /** Abhi bandha requester (na ho toh null). */
    fun currentRequester(): EditApprovalRequester? = requesterHolder.get()

    private fun readTextIfExists(path: String): String? {
        val file = File(path)
        if (file.isFile) return file.readText(Charsets.UTF_8)
        if (file.exists()) throw IllegalStateException("Cannot edit non-file path: $path")
        return null
    }

    private fun requiredPath(arguments: Map<String, Any?>): String {
        val path = arguments["path"]?.toString().orEmpty()
        if (path.isEmpty()) throw IllegalArgumentException("path required")
        return path
    }

    /** Fuzzy find-and-replace ka chhota roop: exact, phir whitespace-tolerant. */
    fun fuzzyFindAndReplace(oldText: String, oldString: String, newString: String, replaceAll: Boolean): Pair<String, Int> {
        if (oldString.isEmpty()) return oldText to 0
        if (oldText.contains(oldString)) {
            val count = oldText.split(oldString).size - 1
            val replaced = if (replaceAll) oldText.replace(oldString, newString) else oldText.replaceFirst(oldString, newString)
            return replaced to count
        }
        // Whitespace-tolerant: dono taraf whitespace runs ko ek space me badlo.
        fun normalize(text: String): String = text.replace("\\s+".toRegex(), " ")
        val normalizedOld = normalize(oldText)
        val normalizedNeedle = normalize(oldString)
        val index = normalizedOld.indexOf(normalizedNeedle)
        if (index < 0) return oldText to 0
        // Normalized index ko asal index me badlo (whitespace run gin kar).
        var realIndex = 0
        var normIndex = 0
        while (normIndex < index && realIndex < oldText.length) {
            if (oldText[realIndex].isWhitespace()) {
                while (realIndex < oldText.length && oldText[realIndex].isWhitespace()) realIndex++
                normIndex++
            } else {
                realIndex++
                normIndex++
            }
        }
        // Asal span ka end nikalo: normalized needle ke har char ko asal
        // text me chalao (whitespace run = ek char). Needle ki length se
        // nahi — needle me extra spaces ho sakte hain.
        var end = realIndex
        var needleIndex = 0
        while (needleIndex < normalizedNeedle.length && end < oldText.length) {
            val needleChar = normalizedNeedle[needleIndex]
            if (needleChar == ' ') {
                if (!oldText[end].isWhitespace()) return oldText to 0
                while (end < oldText.length && oldText[end].isWhitespace()) end++
                needleIndex++
            } else {
                if (oldText[end] != needleChar) return oldText to 0
                end++
                needleIndex++
            }
        }
        if (needleIndex < normalizedNeedle.length) return oldText to 0
        val replaced = oldText.substring(0, realIndex) + newString + oldText.substring(end)
        return replaced to 1
    }

    private fun proposalForWriteFile(arguments: Map<String, Any?>): EditProposal {
        val path = requiredPath(arguments)
        val content = arguments["content"] ?: throw IllegalArgumentException("content required")
        return EditProposal("write_file", path, readTextIfExists(path), content.toString(), arguments)
    }

    private fun proposalForPatchReplace(arguments: Map<String, Any?>): EditProposal {
        val path = requiredPath(arguments)
        val oldString = arguments["old_string"] ?: throw IllegalArgumentException("old_string and new_string required")
        val newString = arguments["new_string"] ?: throw IllegalArgumentException("old_string and new_string required")
        val oldText = readTextIfExists(path) ?: throw IllegalArgumentException("Failed to read file: $path")
        val replaceAll = arguments["replace_all"] == true
        val (newText, matchCount) = fuzzyFindAndReplace(oldText, oldString.toString(), newString.toString(), replaceAll)
        if (matchCount == 0) throw IllegalArgumentException("Could not find match for old_string in $path")
        return EditProposal("patch", path, oldText, newText, arguments)
    }

    private fun extractV4aPatchPaths(patchBody: String): List<String> {
        val paths = ArrayList<String>()
        for (match in v4aFileRegex.findAll(patchBody)) {
            paths += match.groupValues[1].trim()
        }
        for (match in v4aMoveRegex.findAll(patchBody)) {
            paths += match.groupValues[1].trim()
            paths += match.groupValues[2].trim()
        }
        return paths.filter { it.isNotEmpty() }
    }

    private fun proposalForPatchV4a(arguments: Map<String, Any?>): EditProposal {
        val patchBody = arguments["patch"] as? String
            ?: throw IllegalArgumentException("patch content required")
        if (patchBody.isEmpty()) throw IllegalArgumentException("patch content required")
        val paths = extractV4aPatchPaths(patchBody)
        if (paths.isEmpty()) throw IllegalArgumentException("no file paths found in V4A patch")
        val single = paths.size == 1
        return EditProposal(
            toolName = "patch",
            path = if (single) paths[0] else paths.joinToString(", "),
            oldText = if (single) readTextIfExists(paths[0]) else null,
            newText = patchBody,
            arguments = arguments,
            paths = paths,
        )
    }

    /** Supported file-mutation calls ke liye proposal banao, warna null. */
    fun buildEditProposal(toolName: String, arguments: Map<String, Any?>): EditProposal? {
        return try {
            when {
                toolName == "write_file" -> proposalForWriteFile(arguments)
                toolName == "patch" && (arguments["mode"]?.toString() ?: "replace") == "replace" ->
                    proposalForPatchReplace(arguments)
                toolName == "patch" && arguments["mode"]?.toString() == "patch" ->
                    proposalForPatchV4a(arguments)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Kya yeh path auto-approve se hamesha bahar hai (.git/.ssh/secrets)? */
    fun isSensitiveAutoApprovePath(path: String): Boolean {
        val file = File(path)
        val parts = file.absolutePath.split(File.separatorChar).map { it.lowercase() }.toSet()
        if (".git" in parts || ".ssh" in parts) return true
        return file.name.lowercase() in SENSITIVE_AUTO_APPROVE_NAMES
    }

    /**
     * Kya yeh proposal bina poochhe chal sakta hai? Session-scoped aur
     * conservative: sensitive paths autonomous policies me bhi poochhe
     * jayenge. V4A multi-file me har asal target alag se jaancha jata hai.
     */
    fun shouldAutoApproveEdit(proposal: EditProposal, policy: String, cwd: String? = null, tempDir: File? = null): Boolean {
        val cleanPolicy = policy.trim().ifEmpty { AUTO_APPROVE_ASK }
        val paths = if (proposal.paths.isNotEmpty()) proposal.paths else listOf(proposal.path)
        if (cleanPolicy == AUTO_APPROVE_ASK) return false
        if (paths.any { isSensitiveAutoApprovePath(it) }) return false
        if (cleanPolicy == AUTO_APPROVE_SESSION) return true
        if (cleanPolicy == AUTO_APPROVE_WORKSPACE) {
            val tmp = (tempDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")).canonicalFile
            val workspace = cwd?.let { File(it).canonicalFile }
            return paths.all { raw ->
                val resolved = File(raw).canonicalFile
                resolved.path.startsWith(tmp.path) ||
                    (workspace != null && resolved.path.startsWith(workspace.path))
            }
        }
        return false
    }

    private fun deniedJson(message: String): String =
        AcpJsonRpc.json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            buildJsonObject { put("error", JsonPrimitive(message)) },
        )

    /**
     * ACP edit approval chalao (agar requester bandha ho).
     * Block hone par JSON tool-error string milti hai, warna null.
     * Requester ki galti = deny (fail-closed).
     */
    fun maybeRequireEditApproval(toolName: String, arguments: Map<String, Any?>): String? {
        val requester = currentRequester() ?: return null
        val proposal = try {
            buildEditProposal(toolName, arguments)
        } catch (e: Exception) {
            return deniedJson("Edit approval denied: could not prepare diff ($e)")
        } ?: return null
        val approved = try {
            requester.request(proposal)
        } catch (e: Exception) {
            false
        }
        return if (approved) null else deniedJson("Edit approval denied by ACP client; file was not modified.")
    }

    /** ACP request_permission ke liye edit wala ToolCallUpdate payload. */
    fun buildAcpEditToolCall(proposal: EditProposal): JsonObject {
        editApprovalCounter++
        return AcpUpdates.toolCallStart(
            toolCallId = "edit-approval-$editApprovalCounter",
            title = "Approve edit: ${proposal.path}",
            kind = "edit",
            content = buildJsonArray {
                add(AcpUpdates.diffContent(proposal.path, proposal.oldText, proposal.newText))
            },
            rawInput = buildJsonObject {
                put("tool", JsonPrimitive(proposal.toolName))
                put("arguments", AcpTools.mapToJsonObject(proposal.arguments))
            },
        )
    }

    /**
     * ACP permission bridge se juda edit requester — asal
     * `make_acp_edit_approval_requester`. Pehle auto-approve policy
     * dekhta hai, phir client se allow_once/deny poochhta hai.
     */
    class AcpEditApprovalRequester(
        private val sessionId: String,
        private val requestPermission: suspend (params: JsonObject) -> JsonObject?,
        private val autoApproveGetter: (() -> Pair<String, String?>)? = null,
        private val sendUpdate: ((JsonObject) -> Unit)? = null,
        private val timeoutSeconds: Float? = null,
        private val configuredTimeoutSeconds: Float? = null,
    ) : EditApprovalRequester {
        override fun request(proposal: EditProposal): Boolean {
            // Sync raasta hai (tool dispatch se bulaya jata hai) — permission
            // request ke liye runBlocking istemal hota hai; server isse
            // worker thread par bulata hai, loop thread par kabhi nahi.
            return kotlinx.coroutines.runBlocking {
                requestAsync(proposal)
            }
        }

        suspend fun requestAsync(proposal: EditProposal): Boolean {
            val getter = autoApproveGetter
            if (getter != null) {
                try {
                    val (policy, cwd) = getter()
                    if (shouldAutoApproveEdit(proposal, policy, cwd)) return true
                } catch (e: Exception) {
                    // Policy check fail = poochho, auto-allow nahi.
                }
            }
            val options = listOf(
                AcpPermissions.PermissionOption("allow_once", "allow_once", "Allow edit"),
                AcpPermissions.PermissionOption("deny", "reject_once", "Deny"),
            )
            val toolCall = buildAcpEditToolCall(proposal)
            val timeoutMs = (AcpPermissions.resolvePermissionTimeout(timeoutSeconds, configuredTimeoutSeconds) * 1000).toLong()
            val result = try {
                kotlinx.coroutines.withTimeout(timeoutMs) {
                    requestPermission(
                        AcpPermissions.requestPermissionParams(sessionId, toolCall, options)
                    )
                }
            } catch (e: Exception) {
                null
            }
            val outcome = AcpPermissions.parsePermissionResult(result)
            val allowed = outcome?.outcome == "selected" && outcome.optionId == "allow_once"
            sendUpdate?.invoke(
                AcpUpdates.toolCallUpdate(
                    toolCallId = toolCall["toolCallId"]?.jsonPrimitive?.contentOrNull ?: "",
                    kind = "edit",
                    status = if (allowed) "completed" else "failed",
                )
            )
            return allowed
        }
    }
}
