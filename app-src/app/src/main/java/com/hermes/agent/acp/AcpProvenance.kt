package com.hermes.agent.acp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * ACP session provenance — asal `provenance.py` ka port.
 *
 * ACP/editor `session_id` sthir public handle rehta hai; compression
 * internal Hermes head ko rotate kar de toh provenance pichhla/current
 * internal id aur lineage root dikhata hai — status text parse kiye bina.
 * Koi naya persisted state nahi: sab `sessions` table se hi nikalta hai
 * (`parent_session_id` / `end_reason`).
 *
 * `_meta.hermes.sessionProvenance` Hermes ka additive extension hai —
 * doosre clients ise ignore karte hain.
 */
object AcpProvenance {

    /** Defensive walk bound — isse gehri compression chain pathological hai. */
    const val MAX_WALK = 100

    /** Session row ka chhota roop — SessionDao se aata hai. */
    data class SessionRow(
        val sessionId: String,
        val parentSessionId: String?,
        val endReason: String?,
    )

    /** DB row lane ka seam — SessionDao.getSession se bharta hai. */
    fun interface SessionRowReader {
        fun getRow(sessionId: String): SessionRow?
    }

    private fun isCompressionEnd(row: SessionRow?): Boolean =
        row != null && row.endReason == "compression"

    /**
     * Provenance banao. `previousHermesSessionId` turn se pehle ka id hai
     * (rotation pakadne ke liye); session padha na ja sake toh null.
     */
    fun buildSessionProvenance(
        reader: SessionRowReader,
        acpSessionId: String,
        currentHermesSessionId: String,
        previousHermesSessionId: String? = null,
    ): JsonObject? {
        val row = reader.getRow(currentHermesSessionId) ?: return null
        val parentId = row.parentSessionId

        var rootId = currentHermesSessionId
        var compressionDepth = 0
        var cursorParent = parentId
        val seen = HashSet<String>()
        seen += currentHermesSessionId
        var walked = 0
        while (walked < MAX_WALK) {
            if (cursorParent.isNullOrEmpty() || cursorParent in seen) break
            seen += cursorParent
            val parentRow = reader.getRow(cursorParent) ?: break
            rootId = cursorParent
            if (isCompressionEnd(parentRow)) compressionDepth++
            cursorParent = parentRow.parentSessionId
            walked++
        }

        // Continuation = jiska immediate parent compression se khatm hua.
        val isContinuation = !parentId.isNullOrEmpty() && isCompressionEnd(reader.getRow(parentId))

        val provenance = buildJsonObject {
            put("acpSessionId", JsonPrimitive(acpSessionId))
            put("currentHermesSessionId", JsonPrimitive(currentHermesSessionId))
            put("rootHermesSessionId", JsonPrimitive(rootId))
            if (parentId != null) put("parentHermesSessionId", JsonPrimitive(parentId))
            else put("parentHermesSessionId", kotlinx.serialization.json.JsonNull)
            put("sessionKind", JsonPrimitive(if (isContinuation) "continuation" else "root"))
            put("compressionDepth", JsonPrimitive(compressionDepth))
            if (!previousHermesSessionId.isNullOrEmpty()) {
                put("previousHermesSessionId", JsonPrimitive(previousHermesSessionId))
                if (previousHermesSessionId != currentHermesSessionId) {
                    // Internal id ko mid-turn sirf compression split ghumata hai.
                    put("reason", JsonPrimitive("compression"))
                    put("creatorKind", JsonPrimitive("compression"))
                }
            }
        }
        return provenance
    }

    /** Taiyaar `_meta` payload: `{"hermes": {"sessionProvenance": ...}}`. */
    fun sessionProvenanceMeta(
        reader: SessionRowReader,
        acpSessionId: String,
        currentHermesSessionId: String,
        previousHermesSessionId: String? = null,
    ): JsonObject? {
        val provenance = buildSessionProvenance(reader, acpSessionId, currentHermesSessionId, previousHermesSessionId)
            ?: return null
        return hermesMeta(buildJsonObject { put("sessionProvenance", provenance) })
    }
}
