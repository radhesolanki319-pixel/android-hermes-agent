package com.hermes.agent.memory

import java.io.InputStream

/**
 * Purani yaado ka migration — FINAL_PLAN Kadam 4.
 *
 * Khula sawal #2 ke jawab se: purana Hermes yaadein `MEMORY.md` /
 * `USER.md` files me rakhta hai (entries `\n§\n` se judi). Isiliye
 * migration ka matlab sirf wahi files padh kar is app ke store me
 * milana hai — koi DB dump, koi format badlav nahi.
 *
 * Kaise aayengi files: Android par ek app dusri app (Jenna/Termux)
 * ki private files seedha nahi padh sakti. Rasta: user purani
 * MEMORY.md/USER.md ko share/export karke is app ko de (Storage
 * Access Framework picker — UI Kadam 7 settings me), aur yeh code
 * unhe import karega. Isiliye import InputStream se hota hai —
 * file kaha se aayi, isse code ko farak nahi.
 *
 * Pakke niyam (user ke provider/key wale niyam ki tarah — yaad bhi
 * uski apni hai):
 * - Kabhi reset nahi: maujooda entries kabhi delete/overwrite nahi.
 * - Dedupe: jo entry pehle se hai, woh dobara nahi judti.
 * - Budget: limit se upar ho toh baaki entries chhod di jati hain
 *   (skipped ginati report me) — purani yaadein kabhi kaati nahi
 *   jati, aur oversized load par Python ki tarah warning ke saath
 *   rakhi rehti hain.
 * - Bahari memory providers (holographic aadi) ka data yaha NAHI
 *   aata — woh phone se bahar ke store hain (FINAL_PLAN §7 drop).
 *   Sirf built-in MEMORY.md/USER.md.
 */
data class MigrationReport(
    val target: MemoryTarget,
    val imported: Int,
    val skippedDuplicate: Int,
    val skippedOverBudget: Int,
    val totalInFile: Int,
    val message: String
)

class MemoryMigration(private val store: MemoryStore) {

    /**
     * Ek purani MEMORY.md ya USER.md file import karo.
     * Stream ko yaha band nahi kiya jata — caller ki zimmedari hai.
     */
    suspend fun importFile(target: MemoryTarget, stream: InputStream): MigrationReport {
        val raw = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            .removePrefix("\uFEFF")
        val fileEntries = raw.split(MemoryStore.ENTRY_DELIMITER)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val existing = store.entries(target).toSet()
        var imported = 0
        var skippedDuplicate = 0
        var skippedOverBudget = 0
        for (entry in fileEntries) {
            if (entry in existing) {
                skippedDuplicate++
                continue
            }
            // Threat scan — zehreeli entry migration se bhi na ghuse.
            if (MemoryStore.scanThreat(entry) != null) {
                skippedOverBudget++ // ginati alag nahi — report me note hai
                continue
            }
            val result = store.add(target, entry)
            if (result.success) {
                imported++
            } else {
                // Aksar over-budget — baaki entries bhi nahi aayengi.
                skippedOverBudget++
            }
        }
        return MigrationReport(
            target = target,
            imported = imported,
            skippedDuplicate = skippedDuplicate,
            skippedOverBudget = skippedOverBudget,
            totalInFile = fileEntries.size,
            message = "Imported $imported/${fileEntries.size} entries into ${target.fileName} " +
                "($skippedDuplicate already present, $skippedOverBudget skipped — over budget or blocked). " +
                "Existing memories were never touched."
        )
    }
}
