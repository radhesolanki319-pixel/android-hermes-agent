package com.hermes.agent.agent.eval

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.time.LocalDateTime

/**
 * Mini-SWE runner ka Android roop — PARITY_LIST §15.
 *
 * Asal roop: `mini_swe_runner.py` ka `MiniSWERunner`. Kaam: ek
 * task ko sirf `terminal` tool wale chhote agent loop se chalana
 * — model command deta hai, environment chalata hai, jawab
 * `<tool_response>` bankar wapas jata hai — aur aakhir me poori
 * baat-cheet Hermes trajectory format me badal jati hai. Kaam
 * khatm hone ka sanket output me `MINI_SWE_AGENT_FINAL_OUTPUT`
 * aana hai; tool call band ho jaye toh bhi kaam poora mana
 * jata hai.
 *
 * Android badlav (imaandari se):
 * - Execution environment (local/Docker/Modal) phone par hai
 *   hi nahi — `SweEnvironment` seam hai. Docker/Modal ke liye
 *   wiring ko asal backend jodna hoga; factory null lautaaye
 *   toh run imaandari se nakam hota hai, nakli output NAHI
 *   banta. "local" ke liye wiring app ke apne terminal
 *   environment ko seam ke peeche rakh sakti hai.
 * - Model call `SweModelCaller` seam se hai — koi model
 *   default NAHI (asal CLI me Claude ka default tha; phone
 *   par model Settings se aata hai).
 * - Trajectory badlav asal `_convert_to_hermes_format` ka
 *   seedha port hai (yeh batch runner wale badlav se thoda
 *   alag hai — asal me bhi dono alag hain).
 */

/** Environment me ek command ka natija (asal `{output, exit_code, error}`). */
data class SweExecResult(
    val output: String,
    val exitCode: Int,
    val error: String? = null
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("output", output)
        put("exit_code", exitCode)
        if (error == null) put("error", kotlinx.serialization.json.JsonNull) else put("error", error)
    }
}

/** Execution environment ka seam — asal `tools.environments` ki jagah. */
interface SweEnvironment {
    suspend fun execute(command: String, timeoutSeconds: Int): SweExecResult
    suspend fun cleanup()
}

/**
 * Environment banane ka seam. Jo env phone par uplabdh nahi
 * (docker/modal bina backend ke), uske liye null lautaao —
 * runner use saaf nakami darj karega.
 */
fun interface SweEnvironmentFactory {
    fun create(envType: String, image: String, cwd: String?, timeoutSeconds: Int): SweEnvironment?
}

/** Model ki ek baari — content + tool calls, ya API galti par null (asal `_call_model`). */
data class SweAssistantReply(
    val content: String? = null,
    val reasoning: String? = null,
    val toolCalls: List<EvalToolCall> = emptyList()
)

/** Model bulane ka seam; API galti par null lautao (asal vyavhaar). */
fun interface SweModelCaller {
    suspend fun call(messages: List<EvalMessage>): SweAssistantReply?
}

/** Ek SWE task ka natija (asal run_task ke dict ka roop). */
data class SweRunResult(
    val conversations: List<TrajectoryTurn>,
    val completed: Boolean,
    val apiCalls: Int,
    val error: String? = null,
    val metadata: Map<String, String> = emptyMap()
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("conversations", buildJsonArray {
            for (turn in conversations) add(turn.toJson())
        })
        put("completed", completed)
        put("api_calls", apiCalls)
        if (error != null) put("error", error)
        put("metadata", buildJsonObject {
            for ((key, value) in metadata) put(key, value)
        })
    }
}

class MiniSweRunner(
    /** Statistics/metadata ke liye model naam — Settings se; default NAHI. */
    private val modelLabel: String? = null,
    private val envType: String = "local",
    private val image: String = "python:3.11-slim",
    private val cwd: String? = null,
    private val maxIterations: Int = 15,
    private val commandTimeout: Int = 60,
    private val modelCaller: SweModelCaller,
    private val environmentFactory: SweEnvironmentFactory,
    private val nowIso: () -> String = { LocalDateTime.now().toString() }
) {

    companion object {
        /** Kaam-poora sanket (asal akshar-ba-akshar). */
        const val FINAL_OUTPUT_SIGNAL: String = "MINI_SWE_AGENT_FINAL_OUTPUT"

        /** Asal `SYSTEM_PROMPT` akshar-ba-akshar. */
        const val SYSTEM_PROMPT: String =
            "You are an AI agent that can execute bash commands to complete tasks.\n" +
                "\n" +
                "When you need to run commands, use the 'terminal' tool with your bash command.\n" +
                "\n" +
                "**Important:**\n" +
                "- When you have completed the task successfully, run: echo \"MINI_SWE_AGENT_FINAL_OUTPUT\" followed by a summary\n" +
                "- Be concise and efficient in your approach\n" +
                "- Install any needed tools with apt-get or pip\n" +
                "- Avoid interactive commands (no vim, nano, less, etc.)\n" +
                "\n" +
                "Complete the user's task step by step."

        /** Asal `HERMES_SYSTEM_PREFIX` akshar-ba-akshar. */
        const val HERMES_SYSTEM_PREFIX: String =
            "You are a function calling AI model. You are provided with function signatures within <tools> </tools> XML tags. " +
                "You may call one or more functions to assist with the user query. If available tools are not relevant in assisting " +
                "with user query, just respond in natural conversational language. Don't make assumptions about what values to plug " +
                "into functions. After calling & executing the functions, you will be provided with function results within " +
                "<tool_response> </tool_response> XML tags. Here are the available tools:\n"

        /** Asal `HERMES_SYSTEM_SUFFIX` akshar-ba-akshar. */
        const val HERMES_SYSTEM_SUFFIX: String =
            "For each function call return a JSON object, with the following pydantic model json schema for each:\n" +
                "{'title': 'FunctionCall', 'type': 'object', 'properties': {'name': {'title': 'Name', 'type': 'string'}, " +
                "'arguments': {'title': 'Arguments', 'type': 'object'}}, 'required': ['name', 'arguments']}\n" +
                "Each function call should be enclosed within <tool_call> </tool_call> XML tags.\n" +
                "Example:\n<tool_call>\n{'name': <function-name>,'arguments': <args-dict>}\n</tool_call>"

        /** Asal `TERMINAL_TOOL_DEFINITION` ka description, akshar-ba-akshar. */
        const val TERMINAL_TOOL_DESCRIPTION: String =
            "Execute bash commands in a sandboxed environment.\n" +
                "\n" +
                "**Environment:**\n" +
                "- Isolated execution environment (local, Docker, or Modal cloud)\n" +
                "- Filesystem persists between tool calls within the same task\n" +
                "- Internet access available\n" +
                "\n" +
                "**Command Execution:**\n" +
                "- Provide the command to execute via the 'command' parameter\n" +
                "- Optional 'timeout' parameter in seconds (default: 60)\n" +
                "\n" +
                "**Examples:**\n" +
                "- Run command: `{\"command\": \"ls -la\"}`\n" +
                "- With timeout: `{\"command\": \"long_task.sh\", \"timeout\": 300}`\n" +
                "\n" +
                "**Best Practices:**\n" +
                "- Use non-interactive commands (avoid vim, nano, interactive python)\n" +
                "- Pipe to cat if output might be large\n" +
                "- Install tools with apt-get or pip as needed\n" +
                "\n" +
                "**Completion:**\n" +
                "- When task is complete, output: echo \"MINI_SWE_AGENT_FINAL_OUTPUT\" followed by your result"

        /** Asal `_format_tools_for_system_message` — terminal tool ki ghoshna. */
        fun toolsJson(): String {
            val tools = buildJsonArray {
                add(buildJsonObject {
                    put("name", "terminal")
                    put("description", TERMINAL_TOOL_DESCRIPTION)
                    put("parameters", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("command", buildJsonObject {
                                put("type", "string")
                                put("description", "The bash command to execute")
                            })
                            put("timeout", buildJsonObject {
                                put("type", "integer")
                                put("description", "Command timeout in seconds (default: 60)")
                            })
                        })
                        put("required", buildJsonArray { add(JsonPrimitive("command")) })
                    })
                    put("required", kotlinx.serialization.json.JsonNull)
                })
            }
            return pyJsonDumps(tools)
        }

        /**
         * Asal `_load_prompts`: har gair-khaali line — JSON ho toh
         * uska `prompt` ya `task`, warna seedhi line hi prompt.
         */
        fun loadPrompts(file: File): List<String> {
            val prompts = mutableListOf<String>()
            for (rawLine in file.readLines(Charsets.UTF_8)) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val parsed = parseJsonOrNull(line)
                if (parsed is JsonObject) {
                    val prompt = (parsed["prompt"] as? JsonPrimitive)?.contentOrNull
                        ?: (parsed["task"] as? JsonPrimitive)?.contentOrNull
                        ?: ""
                    prompts.add(prompt)
                } else {
                    prompts.add(line)
                }
            }
            return prompts
        }
    }

    /** Asal `_gpt_content` — reasoning ho toh `<think>` aage lagta hai. */
    private fun gptContent(reasoning: String?, content: String): String =
        (if (!reasoning.isNullOrEmpty()) "<think>$reasoning</think>" else "") + content

    /** Asal `_execute_command` — galti par exit_code -1 wala natija. */
    private suspend fun executeCommand(env: SweEnvironment, command: String, timeoutSeconds: Int?): SweExecResult =
        try {
            env.execute(command, timeoutSeconds ?: commandTimeout)
        } catch (e: Exception) {
            SweExecResult(output = "", exitCode = -1, error = e.message ?: e.javaClass.simpleName)
        }

    /** Asal `run_task` — ek task, poora loop. */
    suspend fun runTask(task: String): SweRunResult {
        val env = environmentFactory.create(envType, image, cwd, commandTimeout)
            ?: return SweRunResult(
                conversations = emptyList(),
                completed = false,
                apiCalls = 0,
                error = "environment unavailable: '$envType' execution environment is not available on Android",
                metadata = mapOf("timestamp" to nowIso())
            )
        val messages = mutableListOf(EvalMessage(role = "user", content = task))
        var apiCalls = 0
        var completed = false
        try {
            while (apiCalls < maxIterations) {
                apiCalls++
                val reply = modelCaller.call(messages.toList()) ?: break
                if (reply.toolCalls.isEmpty()) {
                    messages.add(
                        EvalMessage(role = "assistant", content = reply.content ?: "", reasoning = reply.reasoning)
                    )
                    completed = true
                    break
                }
                messages.add(
                    EvalMessage(
                        role = "assistant",
                        content = reply.content,
                        reasoning = reply.reasoning,
                        toolCalls = reply.toolCalls
                    )
                )
                var signalSeen = false
                for (call in reply.toolCalls) {
                    val args = parseJsonOrNull(call.arguments) as? JsonObject
                    val command = (args?.get("command") as? JsonPrimitive)?.contentOrNull
                        ?: "echo 'No command provided'"
                    val timeout = (args?.get("timeout") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                    val result = executeCommand(env, command, timeout)
                    if (result.output.contains(FINAL_OUTPUT_SIGNAL)) signalSeen = true
                    val toolContent = pyJsonDumps(buildJsonObject {
                        put("content", result.toJson())
                    })
                    messages.add(
                        EvalMessage(
                            role = "tool",
                            content = toolContent,
                            toolCallId = call.id,
                            toolName = call.name
                        )
                    )
                }
                if (signalSeen) {
                    completed = true
                    break
                }
            }
        } finally {
            try {
                env.cleanup()
            } catch (e: Exception) {
                // Asal bhi cleanup ki galti par rukta nahi.
            }
        }
        val metadata = LinkedHashMap<String, String>()
        if (modelLabel != null) metadata["model"] = modelLabel
        metadata["env_type"] = envType
        metadata["timestamp"] = nowIso()
        return SweRunResult(
            conversations = convertToHermesFormat(messages, task),
            completed = completed,
            apiCalls = apiCalls,
            metadata = metadata
        )
    }

    /** Asal `run_batch` — har natija bante hi file me judta hai. */
    suspend fun runBatch(prompts: List<String>, outputFile: File): List<SweRunResult> {
        val results = mutableListOf<SweRunResult>()
        outputFile.parentFile?.mkdirs()
        outputFile.bufferedWriter(Charsets.UTF_8).use { out ->
            for (prompt in prompts) {
                val result = try {
                    runTask(prompt)
                } catch (e: Exception) {
                    SweRunResult(
                        conversations = emptyList(),
                        completed = false,
                        apiCalls = 0,
                        error = e.message ?: e.javaClass.simpleName,
                        metadata = mapOf("timestamp" to nowIso())
                    )
                }
                results.add(result)
                out.write(pyJsonDumps(result.toJson()))
                out.write("\n")
                out.flush()
            }
        }
        return results
    }

    /**
     * Asal `_convert_to_hermes_format` ka port. Dhyaan: yeh batch
     * runner wale badlav se alag hai (asal me bhi alag tha) —
     * `<think>` bina nayi line ke judta hai aur tool jawab
     * `tool_call_id` ke saath bandhte hain.
     */
    fun convertToHermesFormat(messages: List<EvalMessage>, userQuery: String): List<TrajectoryTurn> {
        val systemMessage = HERMES_SYSTEM_PREFIX + "<tools>\n" + toolsJson() + "\n</tools>\n" + HERMES_SYSTEM_SUFFIX
        val trajectory = mutableListOf(
            TrajectoryTurn("system", systemMessage),
            TrajectoryTurn("human", userQuery)
        )
        var i = 1
        while (i < messages.size) {
            val msg = messages[i]
            when (msg.role) {
                "user" -> trajectory.add(TrajectoryTurn("human", msg.content ?: ""))
                "assistant" -> {
                    if (msg.toolCalls.isEmpty()) {
                        trajectory.add(TrajectoryTurn("gpt", gptContent(msg.reasoning, msg.content ?: "")))
                    } else {
                        val sb = StringBuilder()
                        if (msg.content != null) {
                            sb.append(msg.content)
                            sb.append('\n')
                        }
                        for (call in msg.toolCalls) {
                            val arguments = parseJsonOrNull(call.arguments) ?: buildJsonObject { }
                            val callJson = buildJsonObject {
                                put("name", call.name)
                                put("arguments", arguments)
                            }
                            sb.append("<tool_call>\n")
                            sb.append(pyJsonDumps(callJson))
                            sb.append("\n</tool_call>\n")
                        }
                        trajectory.add(
                            TrajectoryTurn("gpt", gptContent(msg.reasoning, sb.toString()).trimEnd())
                        )
                        // Baad wale tool messages ek tool turn me (asal `_tool_response_turn`).
                        val responses = mutableListOf<String>()
                        var j = i + 1
                        while (j < messages.size && messages[j].role == "tool") {
                            val toolMsg = messages[j]
                            var contentElement: kotlinx.serialization.json.JsonElement =
                                JsonPrimitive(toolMsg.content ?: "")
                            val rawContent = toolMsg.content?.trim()
                            if (rawContent != null && (rawContent.startsWith("{") || rawContent.startsWith("["))) {
                                contentElement = parseJsonOrNull(rawContent)
                                    ?: JsonPrimitive(toolMsg.content ?: "")
                            }
                            val k = responses.size
                            val name = msg.toolCalls.getOrNull(k)?.name ?: "unknown"
                            val body = buildJsonObject {
                                put("tool_call_id", toolMsg.toolCallId ?: "")
                                put("name", name)
                                put("content", contentElement)
                            }
                            responses.add("<tool_response>\n${pyJsonDumps(body)}\n</tool_response>")
                            j++
                        }
                        if (responses.isNotEmpty()) {
                            trajectory.add(TrajectoryTurn("tool", responses.joinToString("\n")))
                            i = j - 1
                        }
                    }
                }
            }
            i++
        }
        return trajectory
    }
}
