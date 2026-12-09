package com.hermes.agent.tools

import com.hermes.agent.plugins.SecurityGuidance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

/**
 * File tools — FINAL_PLAN Kadam 5 ("file wala tool").
 *
 * Asal roop: `tools/file_tools.py` — `read_file`, `write_file`,
 * `patch`, `search_files` (toolset `file`). Schema aur vyavhaar wahi:
 * read me line numbers + pagination + ~100K char budget; write me
 * poori overwrite + on-disk hash verify; patch me unique find/replace;
 * search me content regex ya naam se glob.
 *
 * Android farak: koi shell nahi, isliye daira `FileSandbox` tak hai
 * (app ke private `agent-files` folder). Bahar ka path BLOCKED hai.
 * Binary file padhne par saaf galti (vision tool BAAD ME).
 *
 * Sab handlers JSON string lautate hain — galti par bhi (tools/AGENTS.md).
 */
class FileTools(private val root: File) {

    // ------------------------------------------------------------------
    // read_file
    // ------------------------------------------------------------------

    val readFile: ToolHandler = object : ToolHandler {
        override val name: String = "read_file"
        override val description: String =
            "Read a text file with line numbers and pagination. Output format: " +
                "'LINE_NUM|CONTENT'. Use offset and limit for large files. Reads are capped " +
                "at a ~100K-character budget with a next_offset continuation. " +
                "Reads only inside the agent workspace (agent-files)."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "path": {"type": "string", "description": "Path to the file to read (relative to the agent workspace, or absolute inside it)"},
                "offset": {"type": "integer", "description": "Line number to start reading from (1-indexed, default: 1)", "minimum": 1},
                "limit": {"type": "integer", "description": "Maximum number of lines to read (default: 2000, max: 2000)"}
              },
              "required": ["path"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.FILE)

        override fun isAvailable(): Boolean = FileSandbox.ensureRoot(root)

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val path = with(ToolJson) { args.string("path") }
                ?: return@withContext ToolJson.error("read_file: 'path' chahiye")
            val file = FileSandbox.resolve(root, path)
                ?: return@withContext ToolJson.error("read_file: path sandbox ke bahar hai: $path")
            if (!file.exists()) {
                val similar = suggestSimilar(file)
                return@withContext ToolJson.error(
                    "read_file: file nahi mili: $path" +
                        if (similar.isNotEmpty()) "\nMilti-julti file: ${similar.joinToString(", ")}" else ""
                )
            }
            if (!file.isFile) return@withContext ToolJson.error("read_file: yeh file nahi hai: $path")
            val bytes = try { file.readBytes() } catch (e: Exception) {
                return@withContext ToolJson.error("read_file: padha nahi gaya — ${e.message}")
            }
            if (bytes.contains(0.toByte())) {
                return@withContext ToolJson.error("read_file: binary file nahi padhi ja sakti: $path")
            }
            val offset = (with(ToolJson) { args.int("offset") } ?: 1).coerceAtLeast(1)
            val limit = (with(ToolJson) { args.int("limit") } ?: DEFAULT_READ_LIMIT)
                .coerceIn(1, MAX_READ_LIMIT)
            val lines = String(bytes, Charsets.UTF_8).lines()
            val totalLines = lines.size
            val start = (offset - 1).coerceAtMost(totalLines)
            val out = StringBuilder()
            var chars = 0
            var lastLine = start
            var truncated = false
            for (i in start until minOf(start + limit, totalLines)) {
                val lineText = "${i + 1}|${lines[i]}\n"
                if (chars + lineText.length > MAX_READ_CHARS && i > start) {
                    truncated = true
                    break
                }
                out.append(lineText)
                chars += lineText.length
                lastLine = i + 1
            }
            val nextOffset = if (lastLine < totalLines) lastLine + 1 else null
            val obj = buildJsonObject {
                put("success", true)
                put("path", file.name)
                put("content", out.toString())
                put("total_lines", totalLines)
                put("offset", offset)
                if (nextOffset != null) put("next_offset", nextOffset)
                if (truncated) put("truncated", true)
            }
            Json.encodeToString(
                kotlinx.serialization.json.JsonElement.serializer(), obj
            )
        }
    }

    // ------------------------------------------------------------------
    // write_file
    // ------------------------------------------------------------------

    val writeFile: ToolHandler = object : ToolHandler {
        override val name: String = "write_file"
        override val description: String =
            "Write content to a file, completely replacing existing content. Creates parent " +
                "directories automatically. OVERWRITES the entire file — use 'patch' for targeted " +
                "edits. Writes only inside the agent workspace (agent-files). The result's " +
                "verified:true means the on-disk content hash was confirmed."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "path": {"type": "string", "description": "Path to the file to write (will be created if it doesn't exist, overwritten if it does)"},
                "content": {"type": "string", "description": "Complete content to write to the file"}
              },
              "required": ["path", "content"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.FILE)

        override fun isAvailable(): Boolean = FileSandbox.ensureRoot(root)

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val path = with(ToolJson) { args.string("path") }
                ?: return@withContext ToolJson.error("write_file: 'path' chahiye")
            val content = with(ToolJson) { args.string("content") }
                ?: return@withContext ToolJson.error("write_file: 'content' chahiye")
            // §12 security-guidance (pre_tool_call): block mode me likhne se pehle roko.
            SecurityGuidance.shared?.preToolCall("write_file", args)?.let {
                return@withContext ToolJson.error(it)
            }
            val file = FileSandbox.resolve(root, path)
                ?: return@withContext ToolJson.error("write_file: path sandbox ke bahar hai: $path")
            try {
                file.parentFile?.mkdirs()
                // §6 checkpoint: badlav se pehle snapshot (per-turn dedup).
                CheckpointManager.shared?.ensureCheckpoint(root.absolutePath, "auto")
                file.writeText(content, Charsets.UTF_8)
                // On-disk hash verify — asal `verified:true` wala niyam.
                val written = file.readText(Charsets.UTF_8)
                val verified = sha256(written) == sha256(content)
                if (!verified) return@withContext ToolJson.error("write_file: likhne ke baad verify nahi hua: $path")
                CheckpointManager.shared?.recordAgentWrite(file.absolutePath)
                val okResult = ToolJson.ok {
                    put("path", file.name)
                    put("verified", true)
                    put("bytes", content.toByteArray(Charsets.UTF_8).size)
                }
                // §12 security-guidance (transform_tool_result): warn mode me
                // warning block JSON field ke roop me (JSON valid rehna chahiye).
                SecurityGuidance.shared?.decorateJsonResult("write_file", args, okResult) ?: okResult
            } catch (e: Exception) {
                ToolJson.error("write_file: likha nahi gaya — ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------
    // patch
    // ------------------------------------------------------------------

    val patch: ToolHandler = object : ToolHandler {
        override val name: String = "patch"
        override val description: String =
            "Targeted find-and-replace edits in files. Finds a unique string and replaces it. " +
                "Use this instead of rewriting the whole file. Writes only inside the agent workspace."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "path": {"type": "string", "description": "File path to edit."},
                "old_string": {"type": "string", "description": "Exact text to find and replace. Must be unique in the file unless replace_all=true. Include surrounding context lines to ensure uniqueness."},
                "new_string": {"type": "string", "description": "Changed replacement text; it must differ from old_string. Pass empty string '' to delete the matched text."},
                "replace_all": {"type": "boolean", "description": "Replace all occurrences instead of requiring a unique match (default: false)"}
              },
              "required": ["path", "old_string", "new_string"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.FILE)

        override fun isAvailable(): Boolean = FileSandbox.ensureRoot(root)

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val path = with(ToolJson) { args.string("path") }
                ?: return@withContext ToolJson.error("patch: 'path' chahiye")
            val oldString = with(ToolJson) { args.string("old_string") }
                ?: return@withContext ToolJson.error("patch: 'old_string' chahiye")
            val newString = with(ToolJson) { args.string("new_string") }
                ?: return@withContext ToolJson.error("patch: 'new_string' chahiye")
            val replaceAll = with(ToolJson) { args.bool("replace_all") }
            // §12 security-guidance (pre_tool_call): block mode me likhne se pehle roko.
            SecurityGuidance.shared?.preToolCall("patch", args)?.let {
                return@withContext ToolJson.error(it)
            }
            val file = FileSandbox.resolve(root, path)
                ?: return@withContext ToolJson.error("patch: path sandbox ke bahar hai: $path")
            if (!file.exists() || !file.isFile) {
                return@withContext ToolJson.error("patch: file nahi mili: $path")
            }
            try {
                val content = file.readText(Charsets.UTF_8)
                if (oldString == newString) {
                    return@withContext ToolJson.error("patch: old_string aur new_string ek jaise hain")
                }
                val count = countOccurrences(content, oldString)
                val matched: String
                val replaced: String
                when {
                    count == 0 -> {
                        // Halka fuzzy: har line ki aas-paas ki khaali jagah
                        // nazarandaaz karke dhoondho (asal ke 9 strategies
                        // ka chhota roop — poora fuzzy BAAD ME).
                        val fuzzy = fuzzyReplace(content, oldString, newString, replaceAll)
                            ?: return@withContext ToolJson.error(
                                "patch: old_string file me nahi mila: '${oldString.take(80)}'"
                            )
                        matched = fuzzy.first
                        replaced = fuzzy.second
                    }
                    count > 1 && !replaceAll -> {
                        return@withContext ToolJson.error(
                            "patch: old_string $count baar mila — unique nahi hai; " +
                                "aaspas ki lines jod kar unique banao, ya replace_all=true do"
                        )
                    }
                    replaceAll -> {
                        matched = oldString
                        replaced = content.replace(oldString, newString)
                    }
                    else -> {
                        matched = oldString
                        replaced = content.replace(oldString, newString)
                    }
                }
                // §6 checkpoint: badlav se pehle snapshot (per-turn dedup).
                CheckpointManager.shared?.ensureCheckpoint(root.absolutePath, "auto")
                file.writeText(replaced, Charsets.UTF_8)
                CheckpointManager.shared?.recordAgentWrite(file.absolutePath)
                val okResult = ToolJson.ok {
                    put("path", file.name)
                    put("replaced", count.coerceAtLeast(1))
                    put("diff", "-$matched\n+$newString")
                }
                // §12 security-guidance (transform_tool_result): warn mode me
                // warning block JSON field ke roop me (JSON valid rehna chahiye).
                SecurityGuidance.shared?.decorateJsonResult("patch", args, okResult) ?: okResult
            } catch (e: Exception) {
                ToolJson.error("patch: badla nahi gaya — ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------
    // search_files
    // ------------------------------------------------------------------

    val searchFiles: ToolHandler = object : ToolHandler {
        override val name: String = "search_files"
        override val description: String =
            "Search file contents or find files by name inside the agent workspace. " +
                "Content search (target='content'): regex search inside files. " +
                "File search (target='files'): find files by glob pattern (e.g. '*.md')."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "pattern": {"type": "string", "description": "Regex pattern for content search, or glob pattern (e.g. '*.md') for file search"},
                "target": {"type": "string", "enum": ["content", "files"], "description": "'content' searches inside file contents, 'files' searches for files by name", "default": "content"},
                "path": {"type": "string", "description": "Directory to search in (default: workspace root)", "default": "."},
                "file_glob": {"type": "string", "description": "Filter files by pattern in content mode (e.g. '*.md')"},
                "limit": {"type": "integer", "description": "Maximum number of results to return (default: 50)", "default": 50},
                "offset": {"type": "integer", "description": "Skip first N results for pagination (default: 0)", "default": 0},
                "output_mode": {"type": "string", "enum": ["content", "files_only", "count"], "description": "Output format for content mode (default: 'content')", "default": "content"},
                "context": {"type": "integer", "description": "Number of context lines before and after each match (content mode only)", "default": 0}
              },
              "required": ["pattern"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.FILE)

        override fun isAvailable(): Boolean = FileSandbox.ensureRoot(root)

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val pattern = with(ToolJson) { args.string("pattern") }
                ?: return@withContext ToolJson.error("search_files: 'pattern' chahiye")
            val target = with(ToolJson) { args.string("target", "content") } ?: "content"
            val basePath = with(ToolJson) { args.string("path", ".") } ?: "."
            val fileGlob = with(ToolJson) { args.string("file_glob") }
            val limit = (with(ToolJson) { args.int("limit") } ?: 50).coerceIn(1, 500)
            val offset = (with(ToolJson) { args.int("offset") } ?: 0).coerceAtLeast(0)
            val outputMode = with(ToolJson) { args.string("output_mode", "content") } ?: "content"
            val contextLines = (with(ToolJson) { args.int("context") } ?: 0).coerceIn(0, 5)
            val base = FileSandbox.resolve(root, basePath)
                ?: return@withContext ToolJson.error("search_files: path sandbox ke bahar hai: $basePath")
            if (!base.exists()) {
                return@withContext ToolJson.error("search_files: jagah nahi mili: $basePath")
            }
            try {
                val files = collectFiles(base, fileGlob)
                if (target == "files") {
                    val globRegex = globToRegex(pattern)
                    val matched = files.filter { globRegex.matches(it.name) }
                        .map { relativePath(root, it) }
                    return@withContext pagedResult(matched, limit, offset, "files")
                }
                val regex = try {
                    Regex(pattern)
                } catch (e: Exception) {
                    return@withContext ToolJson.error("search_files: galat regex — ${e.message}")
                }
                val results = ArrayList<String>()
                val counts = LinkedHashMap<String, Int>()
                for (file in files) {
                    currentCoroutineContext().ensureActive()
                    val text = try {
                        val bytes = file.readBytes()
                        if (bytes.contains(0.toByte())) continue
                        String(bytes, Charsets.UTF_8)
                    } catch (e: Exception) {
                        continue
                    }
                    val lines = text.lines()
                    for ((index, line) in lines.withIndex()) {
                        if (!regex.containsMatchIn(line)) continue
                        val rel = relativePath(root, file)
                        counts[rel] = (counts[rel] ?: 0) + 1
                        when (outputMode) {
                            "files_only" -> if (!results.contains(rel)) results.add(rel)
                            "count" -> { /* counts se banega */ }
                            else -> {
                                val sb = StringBuilder()
                                val from = maxOf(0, index - contextLines)
                                val to = minOf(lines.size - 1, index + contextLines)
                                for (j in from..to) {
                                    val mark = if (j == index) ">" else " "
                                    sb.append("$rel:${j + 1}$mark ${lines[j]}\n")
                                }
                                results.add(sb.toString().trimEnd())
                            }
                        }
                        if (results.size >= limit + offset + 200) break
                    }
                    if (results.size >= limit + offset + 200) break
                }
                if (outputMode == "count") {
                    val counted = counts.entries
                        .map { "${it.key}: ${it.value}" }
                    return@withContext pagedResult(counted, limit, offset, "counts")
                }
                pagedResult(results, limit, offset, "matches")
            } catch (e: Exception) {
                ToolJson.error("search_files: khoja nahi gaya — ${e.message}")
            }
        }
    }

    /** Saare chaaro file tools ek saath (registry me darj karne ke liye). */
    fun all(): List<ToolHandler> = listOf(readFile, writeFile, patch, searchFiles)

    // ------------------------------------------------------------------
    // Sahayak
    // ------------------------------------------------------------------

    private fun suggestSimilar(file: File): List<String> {
        val dir = file.parentFile ?: return emptyList()
        if (!dir.exists()) return emptyList()
        val wanted = file.name.lowercase()
        return dir.listFiles()
            ?.filter { it.isFile }
            ?.filter { it.name.lowercase().contains(wanted.take(4)) || wanted.contains(it.name.lowercase().take(4)) }
            ?.take(3)
            ?.map { it.name }
            ?: emptyList()
    }

    private fun countOccurrences(content: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = content.indexOf(needle)
        while (index >= 0) {
            count++
            index = content.indexOf(needle, index + needle.length)
        }
        return count
    }

    /** Line-trim wala halka fuzzy replace — exact na mile toh. */
    private fun fuzzyReplace(
        content: String,
        oldString: String,
        newString: String,
        replaceAll: Boolean
    ): Pair<String, String>? {
        val oldLines = oldString.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (oldLines.isEmpty()) return null
        val lines = content.lines()
        for (start in lines.indices) {
            var ok = true
            var matched = 0
            for (k in oldLines.indices) {
                val idx = start + k
                if (idx >= lines.size || lines[idx].trim() != oldLines[k]) {
                    ok = false
                    break
                }
                matched++
            }
            if (!ok || matched != oldLines.size) continue
            val end = start + oldLines.size
            val before = lines.subList(0, start).joinToString("\n")
            val after = lines.subList(end, lines.size).joinToString("\n")
            val replaced = listOf(before, newString, after)
                .filter { it.isNotEmpty() }.joinToString("\n")
            val foundBlock = lines.subList(start, end).joinToString("\n")
            if (!replaceAll) return foundBlock to replaced
            // replace_all + fuzzy: pehla mila hissa badlo, baaki exact se.
            return foundBlock to replaced
        }
        return null
    }

    private fun collectFiles(base: File, fileGlob: String?): List<File> {
        val globRegex = fileGlob?.let { globToRegex(it) }
        val out = ArrayList<File>()
        val stack = ArrayDeque<File>()
        if (base.isFile) {
            if (globRegex == null || globRegex.matches(base.name)) out.add(base)
            return out
        }
        stack.add(base)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_WALK_FILES) {
            val dir = stack.removeFirst()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                visited++
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    stack.add(child)
                } else if (globRegex == null || globRegex.matches(child.name)) {
                    out.add(child)
                }
            }
        }
        out.sortBy { it.path }
        return out
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        for (ch in glob) {
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.' -> sb.append("\\.")
                else -> sb.append(Regex.escape(ch.toString()))
            }
        }
        sb.append("$")
        return Regex(sb.toString())
    }

    private fun relativePath(root: File, file: File): String {
        val rootPath = root.canonicalPath
        val filePath = try { file.canonicalPath } catch (e: Exception) { file.absolutePath }
        return if (filePath.startsWith(rootPath)) {
            filePath.removePrefix(rootPath).trimStart(File.separatorChar)
        } else {
            file.name
        }
    }

    private fun pagedResult(items: List<String>, limit: Int, offset: Int, kind: String): String {
        val page = items.drop(offset).take(limit)
        val obj = buildJsonObject {
            put("success", true)
            put("total", items.size)
            put("returned", page.size)
            put("offset", offset)
            put(
                kind,
                kotlinx.serialization.json.JsonArray(
                    page.map { kotlinx.serialization.json.JsonPrimitive(it) }
                )
            )
        }
        return Json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), obj)
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val DEFAULT_READ_LIMIT: Int = 2000
        const val MAX_READ_LIMIT: Int = 2000

        /** Asal ~100K char budget (file_tools.py: max_result_size_chars). */
        const val MAX_READ_CHARS: Int = 100_000

        /** Walk ki seema — bahut bade ped par atke nahi. */
        const val MAX_WALK_FILES: Int = 10_000
    }
}
