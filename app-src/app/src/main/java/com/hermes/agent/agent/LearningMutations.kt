package com.hermes.agent.agent

import com.hermes.agent.memory.MemoryStore
import com.hermes.agent.memory.MemoryTarget
import com.hermes.agent.skills.SkillUsageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Journey nodes ki user-initiated edit/delete (PARITY_LIST §1).
 *
 * Asal roop: `agent/learning_mutations.py` — CLI `hermes
 * journey`, TUI `/journey` overlay aur desktop teeno yahi
 * istemal karte hain. Node ids LearningGraph se aate hain:
 * skill → skill ka naam; memory →
 * `memory:<source>:<index>:<fingerprint>` (source = `memory`
 * MEMORY.md ke liye / `profile` USER.md ke liye; index =
 * combined card list me jagah, MEMORY.md pehle; fingerprint =
 * entry ke text ka digest, taaki list khisak jaaye toh bhi
 * wahi card mile jo user ne dekha tha)। Purane graph ke bina-
 * fingerprint wale ids sirf jagah se bante hain।
 *
 * Kaam ke niyam (asal hu-ba-hu):
 * - Skill delete = **archive** (folder `.archive/` me;
 *   wapas laana curator ka kaam hai, §7)। Pinned skill
 *   archive nahi hoti।
 * - Memory edit/delete MemoryStore ke apne lock wale
 *   mutate raaste se jata hai — id pehle entry ke exact text
 *   me badla jata hai, phir store usi text ko apne lock ke
 *   andar `matchedEntry` se dhoondhta hai; entry beech me
 *   badal gayi ho toh likhai mana (stale)।
 * - Memory edit me khaali body mana hai — mitana hai toh
 *   delete।
 *
 * Farak (Android ke hisaab se):
 * - Skill edit yaha SKILL.md ko seedha likhta hai; asal
 *   `skill_manager_tool._edit_skill` ki frontmatter jaanch
 *   SkillManageTool (§6) ke paas pehle se hai — mutations
 *   journey-surface ke liye hain (user ne card khol kar
 *   sudhara), tool wali jaanch waha ki hai. Likhai ke baad
 *   `bumpPatch` asal ki tarah lagta hai।
 * - Asal delete/edit ke baad skills system-prompt cache
 *   saaf karta hai; Android me SkillManager ka index
 *   fingerprint (file ginati/mtime/size) se khud taaza ho
 *   jata hai — alag saafai nahi chahiye।
 * - Archive par asal ke hub/bundled/external/curator
 *   eligibility wale rok nahi hain (SkillUsageStore dekho)।
 */
data class LearningNodeDetail(
    val ok: Boolean,
    val message: String? = null,
    val kind: String? = null,
    val id: String? = null,
    val label: String? = null,
    val content: String? = null
)

data class LearningMutationResult(
    val ok: Boolean,
    val message: String
)

class LearningMutations(
    private val graph: LearningGraph,
    private val memoryStore: MemoryStore,
    private val usageStore: SkillUsageStore
) {

    /** Node id kis kism ka hai — asal `parse_node_kind`। */
    fun parseNodeKind(nodeId: String): String =
        if (nodeId.startsWith("memory:")) "memory" else "skill"

    // ------------------------------------------------------------------
    // Inspect (edit prefill) — asal node_detail
    // ------------------------------------------------------------------

    /** Node ki maujooda content — edit se pehle dikhane ke liye। */
    suspend fun nodeDetail(nodeId: String): LearningNodeDetail {
        return try {
            if (parseNodeKind(nodeId) == "memory") memoryDetail(nodeId) else skillDetail(nodeId)
        } catch (e: IllegalArgumentException) {
            LearningNodeDetail(ok = false, message = e.message)
        } catch (e: IndexOutOfBoundsException) {
            LearningNodeDetail(ok = false, message = e.message)
        }
    }

    private fun memoryDetail(nodeId: String): LearningNodeDetail {
        val (_, chunks, local) = locateMemory(nodeId)
        val body = chunks[local].trim()
        return LearningNodeDetail(
            ok = true,
            kind = "memory",
            id = nodeId,
            label = body.lineSequence().firstOrNull().orEmpty().take(80),
            content = body
        )
    }

    private suspend fun skillDetail(nodeId: String): LearningNodeDetail {
        val skillMd = graph.findSkillFile(nodeId)
            ?: return LearningNodeDetail(ok = false, message = "skill '$nodeId' not found")
        if (!skillMd.exists()) {
            return LearningNodeDetail(ok = false, message = "SKILL.md missing for '$nodeId'")
        }
        val content = withContext(Dispatchers.IO) {
            skillMd.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        }
        return LearningNodeDetail(
            ok = true, kind = "skill", id = nodeId, label = nodeId, content = content
        )
    }

    // ------------------------------------------------------------------
    // Delete — asal delete_node
    // ------------------------------------------------------------------

    suspend fun deleteNode(nodeId: String): LearningMutationResult {
        return try {
            if (parseNodeKind(nodeId) == "memory") deleteMemory(nodeId) else deleteSkill(nodeId)
        } catch (e: IllegalArgumentException) {
            LearningMutationResult(ok = false, message = e.message ?: "bad node id")
        } catch (e: IndexOutOfBoundsException) {
            LearningMutationResult(ok = false, message = e.message ?: "index out of range")
        }
    }

    private suspend fun deleteSkill(name: String): LearningMutationResult {
        // Pin ka samman — asal mutations pinned skill ko
        // autonomous haathon se bhi nahi chhoota; user-initiated
        // yaha bhi wahi rok (asal _delete_skill hu-ba-hu)।
        if (usageStore.getRecord(name).pinned) {
            return LearningMutationResult(
                ok = false,
                message = "'$name' is pinned — unpin it first"
            )
        }
        val dir = graph.findSkillDir(name)
        val (ok, message) = usageStore.archiveSkill(name, dir)
        return if (ok) {
            LearningMutationResult(ok = true, message = "archived '$name'")
        } else {
            LearningMutationResult(ok = false, message = message)
        }
    }

    private suspend fun deleteMemory(nodeId: String): LearningMutationResult =
        mutateMemory(nodeId, null)

    // ------------------------------------------------------------------
    // Edit — asal edit_node
    // ------------------------------------------------------------------

    suspend fun editNode(nodeId: String, content: String): LearningMutationResult {
        return try {
            if (parseNodeKind(nodeId) == "memory") {
                editMemory(nodeId, content)
            } else {
                editSkill(nodeId, content)
            }
        } catch (e: IllegalArgumentException) {
            LearningMutationResult(ok = false, message = e.message ?: "bad node id")
        } catch (e: IndexOutOfBoundsException) {
            LearningMutationResult(ok = false, message = e.message ?: "index out of range")
        }
    }

    private suspend fun editSkill(name: String, content: String): LearningMutationResult {
        val skillMd = graph.findSkillFile(name)
            ?: return LearningMutationResult(ok = false, message = "skill '$name' not found")
        return try {
            withContext(Dispatchers.IO) { skillMd.writeText(content, Charsets.UTF_8) }
            usageStore.bumpPatch(name)
            LearningMutationResult(ok = true, message = "updated '$name'")
        } catch (e: Exception) {
            LearningMutationResult(ok = false, message = e.message ?: "edit failed")
        }
    }

    private suspend fun editMemory(nodeId: String, content: String): LearningMutationResult {
        parseMemoryId(nodeId) // id ki galti khaali-body wale sandesh se pehle jeetti hai (asal)
        val body = content.trim()
        if (body.isEmpty()) {
            return LearningMutationResult(
                ok = false,
                message = "empty memory — use delete to remove it"
            )
        }
        return mutateMemory(nodeId, body)
    }

    // ------------------------------------------------------------------
    // Memory id ki bandish — asal _parse_memory_id / _locate_memory
    // ------------------------------------------------------------------

    /**
     * `memory:<source>:<index>[:<fingerprint>]` →
     * (source, global index, fingerprint)। Galat id par
     * IllegalArgumentException — asal ValueError ka roop।
     */
    private fun parseMemoryId(nodeId: String): Triple<String, Int, String> {
        val parts = nodeId.split(":")
        val valid = (parts.size == 3 || parts.size == 4) &&
            parts[0] == "memory" &&
            (parts[1] == "memory" || parts[1] == "profile")
        val index = if (valid) parts[2].toIntOrNull() else null
        if (!valid || index == null) {
            throw IllegalArgumentException("bad memory node id: '$nodeId'")
        }
        return Triple(parts[1], index, if (parts.size == 4) parts[3] else "")
    }

    private fun targetFor(source: String): MemoryTarget =
        if (source == "profile") MemoryTarget.USER else MemoryTarget.MEMORY

    /**
     * Memory id → (target, saare chunks, local index)।
     * Fingerprint ho toh entry apne text se milti hai; na ho
     * toh combined card list ki jagah se (profile card ka
     * local index = global index − MEMORY.md cards ki ginati)।
     */
    private fun locateMemory(nodeId: String): Triple<MemoryTarget, List<String>, Int> {
        val (source, gidx, fingerprint) = parseMemoryId(nodeId)
        val target = targetFor(source)
        val file = File(graph.memoryDir, target.fileName)
        if (!file.exists()) {
            throw IllegalArgumentException("${target.fileName} not found")
        }
        val chunks = graph.memoryChunks(target)
        if (fingerprint.isNotEmpty()) {
            val local = chunks.indexOfFirst {
                LearningGraph.memoryFingerprint(it) == fingerprint
            }
            if (local < 0) {
                throw IllegalArgumentException("memory node id is stale — refresh the graph")
            }
            return Triple(target, chunks, local)
        }
        val cards = graph.memoryCards()
        if (gidx < 0 || gidx >= cards.size) {
            throw IndexOutOfBoundsException("memory index $gidx out of range")
        }
        if (cards[gidx].source != source) {
            throw IllegalArgumentException("memory node id is stale — refresh the graph")
        }
        val memoryCount = cards.count { it.source == "memory" }
        val local = if (source == "memory") gidx else gidx - memoryCount
        if (local < 0 || local >= chunks.size) {
            throw IllegalArgumentException("memory node id is stale — refresh the graph")
        }
        return Triple(target, chunks, local)
    }

    /**
     * Entry badlo (replacement != null) ya mitao (null) —
     * asal `_mutate_memory`। Id pehle entry ke exact text me
     * badla jata hai; asal likhai MemoryStore ke lock wale
     * raaste se usi text ko `matchedEntry` bana kar hoti hai,
     * taaki beech me badli entry par likhai chup-chaap na ho।
     */
    private suspend fun mutateMemory(
        nodeId: String,
        replacement: String?
    ): LearningMutationResult {
        val (source, _, _) = parseMemoryId(nodeId)
        val target = targetFor(source)
        val fileName = target.fileName
        val (_, chunks, local) = locateMemory(nodeId)
        val entryText = chunks[local].trim()
        val result = if (replacement == null) {
            memoryStore.remove(target, oldText = entryText, matchedEntry = entryText)
        } else {
            memoryStore.replace(
                target,
                oldText = entryText,
                newContent = replacement,
                matchedEntry = entryText
            )
        }
        if (!result.success) {
            val error = result.error ?: "$fileName write failed"
            return LearningMutationResult(
                ok = false,
                message = if ("no longer" in error) {
                    "memory node id is stale — refresh the graph"
                } else {
                    error
                }
            )
        }
        return LearningMutationResult(
            ok = true,
            message = if (replacement == null) {
                "deleted memory from $fileName"
            } else {
                "updated memory in $fileName"
            }
        )
    }
}
