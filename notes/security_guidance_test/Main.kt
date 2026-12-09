package com.hermes.agent.plugins

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * Security-guidance oracle — Kotlin (SecurityGuidance.kt) vs asal Python.
 * cases.json padh kar har case chalata hai aur `CASE|name|json` print
 * karta hai (compare.py oracle.py ke output se milata hai). `kt_` lines
 * Kotlin-only hain — check() se verified (decorateJsonResult, env flags).
 */
fun check(name: String, cond: Boolean) {
    println("kt_$name ${if (cond) "PASS" else "FAIL"}")
    if (!cond) throw AssertionError("kt check failed: $name")
}

fun findingsJson(findings: List<SecurityFinding>): JsonObject = buildJsonObject {
    put(
        "findings",
        JsonArray(findings.map { f ->
            buildJsonObject {
                put("rule", f.ruleName)
                put("reminder", f.reminder)
            }
        })
    )
}

fun strOrNull(s: String?): JsonPrimitive = s?.let { JsonPrimitive(it) } ?: JsonNull

fun main() {
    val cases = Json.parseToJsonElement(File("cases.json").readText()).jsonArray
    for (caseEl in cases) {
        val case = caseEl.jsonObject
        val name = case["name"]!!.jsonPrimitive.content
        val kind = case["kind"]!!.jsonPrimitive.content
        val disabled = case["disabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
        val block = case["block"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
        val sg = SecurityGuidance(SecurityGuidanceConfig(disabled = disabled, block = block))
        val out: JsonObject = when (kind) {
            "scan" -> {
                val content = case["content"]!!.jsonPrimitive.content
                val expanded = if (content == "__BIG_300K__") "x".repeat(300000) else content
                findingsJson(sg.scanContent(case["path"]!!.jsonPrimitive.content, expanded))
            }
            "scan_args" -> findingsJson(sg.scanArgs(case["tool"]!!.jsonPrimitive.content, case["args"]!!.jsonObject))
            "format" -> {
                val findings = case["rules"]!!.jsonArray.map { ruleEl ->
                    val ruleName = ruleEl.jsonPrimitive.content
                    val rule = SECURITY_GUIDANCE_PATTERNS.first { it.ruleName == ruleName }
                    SecurityFinding(ruleName, rule.reminder)
                }
                buildJsonObject { put("text", sg.formatWarningBlock(findings)) }
            }
            "pre" -> buildJsonObject {
                put("message", strOrNull(sg.preToolCall(case["tool"]!!.jsonPrimitive.content, case["args"]!!.jsonObject)))
            }
            "transform" -> buildJsonObject {
                put(
                    "result",
                    strOrNull(
                        sg.transformToolResult(
                            case["tool"]!!.jsonPrimitive.content,
                            case["args"]!!.jsonObject,
                            case["result"]!!.jsonPrimitive.content
                        )
                    )
                )
            }
            else -> throw IllegalArgumentException("unknown kind: $kind")
        }
        println("CASE|$name|${Json.encodeToString(JsonObject.serializer(), out)}")
    }

    // ---- Kotlin-only checks ----
    check("rule_count_25", SECURITY_GUIDANCE_PATTERNS.size == 25)
    check(
        "target_tools",
        SecurityGuidance.TARGET_TOOLS.keys == setOf("write_file", "patch", "skill_manage")
    )
    val warnSg = SecurityGuidance(SecurityGuidanceConfig(disabled = false, block = false))
    val pickleArgs = buildJsonObject {
        put("path", "d.py")
        put("content", "pickle.loads(b)")
    }
    val cleanArgs = buildJsonObject {
        put("path", "a.py")
        put("content", "print(1)")
    }
    // decorateJsonResult: success JSON me field judta hai, JSON valid rehta hai.
    val decorated = warnSg.decorateJsonResult(
        "write_file", pickleArgs,
        """{"success": true, "path": "d.py", "verified": true, "bytes": 5}"""
    )
    val parsed = Json.parseToJsonElement(decorated).jsonObject
    check(
        "decorate_ok",
        parsed["success"]?.jsonPrimitive?.content == "true" &&
            parsed["bytes"]?.jsonPrimitive?.content == "5" &&
            "security_guidance" in parsed &&
            parsed["security_guidance"]!!.jsonPrimitive.content.contains("pickle_deserialization")
    )
    check(
        "decorate_error_unchanged",
        warnSg.decorateJsonResult(
            "write_file", pickleArgs, """{"success": false, "error": "nope"}"""
        ) == """{"success": false, "error": "nope"}"""
    )
    check(
        "decorate_nonjson_unchanged",
        warnSg.decorateJsonResult("write_file", pickleArgs, "plain text") == "plain text"
    )
    check(
        "decorate_block_unchanged",
        SecurityGuidance(SecurityGuidanceConfig(block = true))
            .decorateJsonResult("write_file", pickleArgs, """{"success": true}""") == """{"success": true}"""
    )
    check(
        "decorate_nofinding_unchanged",
        warnSg.decorateJsonResult("write_file", cleanArgs, """{"success": true}""") == """{"success": true}"""
    )
    check(
        "decorate_success_false_unchanged",
        warnSg.decorateJsonResult(
            "write_file", pickleArgs, """{"success": false, "bytes": 3}"""
        ) == """{"success": false, "bytes": 3}"""
    )
    // env flags: fromEnv truthy set.
    val envCfg = SecurityGuidanceConfig.fromEnv { name ->
        mapOf("SECURITY_GUIDANCE_DISABLE" to "YES", "SECURITY_GUIDANCE_BLOCK" to "on")[name]
    }
    check("env_flags", envCfg.disabled && envCfg.block)
    val envCfg2 = SecurityGuidanceConfig.fromEnv { null }
    check("env_flags_absent", !envCfg2.disabled && !envCfg2.block)
}
