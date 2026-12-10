package com.hermes.agent.plugins.kanban

/**
 * Kanban board workflow — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_workflow.py` (142 lines) — board
 * columns aur manual moves ki ekmatra paribhasha. `tasks.status`
 * me board-defined column key rehti hai; `archived` koi column
 * nahi — sirf filter toggle hai.
 *
 * Kernel semantics (column ka dispatcher ke liye matlab, kernel
 * wale transitions) asal me bhi yaha model NAHI hain — sirf wohi
 * jo aaj use hota hai: column list (order, label, CLI icon, drag
 * target) aur manual move matrix.
 */
object KanbanWorkflow {

    /** `archived` — har workflow se bahar; filter toggle, column nahi. */
    const val ARCHIVED: String = "archived"

    /** Ek board column. `key` stable hai (tasks.status me rehti hai). */
    data class Column(
        val key: String,
        val label: String,
        val icon: String = "?",
        /** Board UI me drag/menu target ke roop me dikhe ya nahi. */
        val dragTarget: Boolean = true
    )

    /** Columns (board order) + manual move allow-list. */
    data class Workflow(
        val columns: List<Column>,
        /** Manual moves: src -> {dst}. Archiving (dst) list me nahi — hamesha allowed. */
        val manual: Map<String, Set<String>>
    ) {
        fun keys(): List<String> = columns.map { it.key }

        fun column(key: String): Column? = columns.firstOrNull { it.key == key }

        private fun require(key: String): Column =
            column(key) ?: throw IllegalArgumentException("unknown kanban workflow column '$key'")

        /**
         * Asal `Workflow.can_move`: insaan `src -> dst` maang sakta hai
         * ya nahi. Archiving hamesha allowed; `archived` valid source
         * hai (restore); `src == dst` move nahi hai.
         */
        fun canMove(src: String, dst: String): Boolean {
            if (src != ARCHIVED) require(src)
            if (src == dst) return false
            if (dst == ARCHIVED) return true
            require(dst)
            return dst in (manual[src] ?: emptySet())
        }

        /**
         * Asal `Workflow.to_dict`: dashboard ke `GET /workflow` wala
         * JSON aakaar. `manual` keys = column keys + `archived`.
         */
        fun toDict(): Map<String, Any?> = mapOf(
            "columns" to columns.map {
                mapOf(
                    "key" to it.key,
                    "label" to it.label,
                    "icon" to it.icon,
                    "drag_target" to it.dragTarget
                )
            },
            "manual" to manual.mapValues { (_, dsts) -> dsts.sorted() },
            "archived" to ARCHIVED
        )

        /** Asal `Workflow.validate`: inconsistent workflow par ValueError. */
        fun validate() {
            val keys = keys()
            if (keys.toSet().size != keys.size) {
                // Python tuple repr: ('a', 'a')
                val repr = keys.joinToString(", ", "(", ")") { "'$it'" }
                throw IllegalArgumentException("duplicate column keys: $repr")
            }
            if (ARCHIVED in keys) {
                throw IllegalArgumentException("'$ARCHIVED' is reserved and cannot be a column")
            }
            val known = keys.toSet()
            for ((src, dsts) in manual) {
                if (src !in known && src != ARCHIVED || !dsts.all { it in known }) {
                    throw IllegalArgumentException(
                        "manual moves from '$src' reference unknown columns"
                    )
                }
            }
        }
    }

    /**
     * Aaj ka board — asal `DEFAULT_WORKFLOW`. Column order =
     * dashboard order. `drag_target=false` desktop ke LOCKED_COLUMNS
     * jaisa hai (review ko reviewer chahiye, scheduled ko wake time,
     * running sirf kernel ka). Manual table dashboard API par napi
     * hui PATCH matrix hai; jaani hui quirk: review -> todo asal me
     * `ready` me utarta hai (reopen_review_task target ko ignore
     * karta hai) — yaha badla nahi gaya.
     */
    val DEFAULT_WORKFLOW: Workflow = Workflow(
        columns = listOf(
            Column("triage", "Triage", "◇"),
            Column("todo", "Todo", "◻"),
            Column("scheduled", "Scheduled", "⏱", dragTarget = false),
            Column("ready", "Ready", "▶"),
            Column("running", "Running", "●", dragTarget = false),
            Column("blocked", "Blocked", "⊘"),
            Column("review", "Review", "◎", dragTarget = false),
            Column("done", "Done", "✓")
        ),
        manual = mapOf(
            "triage" to setOf("todo", "ready"),
            "todo" to setOf("triage", "scheduled", "ready"),
            "scheduled" to setOf("triage", "todo", "ready"),
            "ready" to setOf("triage", "todo", "scheduled", "blocked", "review", "done"),
            "running" to setOf("triage", "todo", "scheduled", "ready", "blocked", "review", "done"),
            "blocked" to setOf("triage", "todo", "scheduled", "ready", "done"),
            "review" to setOf("triage", "todo", "ready", "done"),
            "done" to setOf("triage", "todo", "ready"),
            ARCHIVED to setOf("triage", "todo", "ready")
        )
    ).also { it.validate() }

    /** `tasks.status` ki har mumkin value (default workflow). */
    val DEFAULT_STATUSES: Set<String> = DEFAULT_WORKFLOW.keys().toSet() + ARCHIVED

    /** CLI icons — asal `kanban_output._STATUS_ICONS` (columns + archived "—"). */
    val STATUS_ICONS: Map<String, String> =
        DEFAULT_WORKFLOW.columns.associate { it.key to it.icon } + (ARCHIVED to "—")
}
