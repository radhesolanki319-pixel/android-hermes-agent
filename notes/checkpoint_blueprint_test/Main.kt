import com.hermes.agent.cron.BlueprintFillError
import com.hermes.agent.cron.CronBlueprintTool
import com.hermes.agent.cron.CronStore
import com.hermes.agent.cron.CronSuggestions
import com.hermes.agent.cron.fillBlueprint
import com.hermes.agent.cron.getBlueprint
import com.hermes.agent.cron.blueprintCatalogEntry
import com.hermes.agent.cron.blueprintDeeplink
import com.hermes.agent.cron.blueprintSlashCommand
import com.hermes.agent.cron.humanizeSchedule
import com.hermes.agent.cron.listBlueprints
import com.hermes.agent.cron.seedCatalogSuggestions
import com.hermes.agent.tools.CheckpointManager
import java.io.File

var failures = 0

fun check(name: String, cond: Boolean) {
    if (cond) println("CHECK-OK $name") else { println("CHECK-FAIL $name"); failures++ }
}

fun expectFillError(name: String, block: () -> Unit) {
    try {
        block()
        println("CHECK-FAIL $name (no error)")
        failures++
    } catch (e: BlueprintFillError) {
        println("CHECK-OK $name (BlueprintFillError: ${e.message})")
    }
}

suspend fun main() {
    // ---------- CheckpointManager ----------
    val tmp = File(System.getProperty("java.io.tmpdir"), "ckpt-test-${System.nanoTime()}")
    val workdir = File(tmp, "work").apply { mkdirs() }
    File(workdir, "a.txt").writeText("v1", Charsets.UTF_8)
    File(workdir, "sub").mkdirs()
    File(workdir, "sub/b.txt").writeText("world", Charsets.UTF_8)
    val mgr = CheckpointManager(File(tmp, "checkpoints"))
    check("ckpt-ensure-1", mgr.ensureCheckpoint(workdir.absolutePath, "test"))
    val list1 = mgr.listCheckpoints(workdir.absolutePath)
    check("ckpt-list-1", list1.size == 1 && list1[0].filesChanged == 2)
    check("ckpt-dedup-same-turn", !mgr.ensureCheckpoint(workdir.absolutePath, "test"))
    mgr.newTurn()
    File(workdir, "a.txt").writeText("v2", Charsets.UTF_8)
    mgr.recordAgentWrite(File(workdir, "a.txt").absolutePath)
    check("ckpt-ensure-2", mgr.ensureCheckpoint(workdir.absolutePath, "test2"))
    val c1 = mgr.listCheckpoints(workdir.absolutePath).last()
    val c2 = mgr.listCheckpoints(workdir.absolutePath).first()
    check("ckpt-list-2", mgr.listCheckpoints(workdir.absolutePath).size == 2)
    // User edit after Hermes write -> safe restore must skip a.txt
    File(workdir, "a.txt").writeText("v3-user", Charsets.UTF_8)
    val plan = mgr.safeRestorePlan(workdir.absolutePath, c1.id)
    check("ckpt-safe-plan-skips-user-edit", plan.success && "a.txt" in plan.skipped && "a.txt" !in plan.restore)
    val diff = mgr.diff(workdir.absolutePath, c1.id)
    check("ckpt-diff-modified", diff.success && diff.stat.contains("modified: a.txt"))
    val safeBack = mgr.restore(workdir.absolutePath, c1.id, safe = true)
    check("ckpt-safe-restore-skips", safeBack.success && "a.txt" in safeBack.skippedUserEdits)
    check("ckpt-safe-restore-keeps", File(workdir, "a.txt").readText() == "v3-user")
    val restored = mgr.restore(workdir.absolutePath, c2.id, safe = false)
    check("ckpt-restore-c2", restored.success && "a.txt" in restored.restored)
    check("ckpt-restore-content", File(workdir, "a.txt").readText() == "v2")
    val sessionDiff = mgr.sessionDiff(workdir.absolutePath)
    check("ckpt-session-diff-baseline", sessionDiff.success && sessionDiff.baseline == c1.id)
    check("ckpt-delete", mgr.deleteCheckpoint(workdir.absolutePath, c2.id))
    check("ckpt-list-after-delete", mgr.listCheckpoints(workdir.absolutePath).size == 1)
    check("ckpt-status", mgr.status().totalCheckpoints >= 1)
    check("ckpt-bad-id", !mgr.deleteCheckpoint(workdir.absolutePath, "xyz"))

    // ---------- CronBlueprints ----------
    check("bp-count-16", listBlueprints().size == 16)
    val morning = getBlueprint("morning-brief")!!
    val filledMorning = fillBlueprint(morning, emptyMap())
    check("bp-morning-schedule", filledMorning.schedule == "0 8 * * *")
    check("bp-morning-prompt", filledMorning.prompt.contains("morning briefing"))
    check("bp-weekly", fillBlueprint(getBlueprint("weekly-review")!!, emptyMap()).schedule == "0 18 * * 0")
    check("bp-workday", fillBlueprint(getBlueprint("workday-start")!!, emptyMap()).schedule == "0 9 * * 1-5")
    check("bp-mail", fillBlueprint(getBlueprint("important-mail")!!, emptyMap()).schedule == "*/30 * * * *")
    check("bp-price", fillBlueprint(getBlueprint("price-watch")!!, emptyMap()).schedule == "0 */6 * * *")
    check("bp-hydration", fillBlueprint(getBlueprint("hydration-move")!!, emptyMap()).schedule == "0 9-17/1 * * 1-5")
    check("bp-meal", fillBlueprint(getBlueprint("meal-plan")!!, emptyMap()).schedule == "0 17 * * 0")
    expectFillError("bp-competitor-monday-quirk") {
        fillBlueprint(getBlueprint("competitor-watch")!!, emptyMap())
    }
    expectFillError("bp-unknown-slot") {
        fillBlueprint(morning, mapOf("tiem" to "07:15"))
    }
    expectFillError("bp-bad-time") {
        fillBlueprint(morning, mapOf("time" to "25:00"))
    }
    check("bp-humanize", humanizeSchedule(morning) == "daily at 08:00")
    check("bp-slash", blueprintSlashCommand(morning).startsWith("/blueprint morning-brief time=08:00"))
    check("bp-deeplink", blueprintDeeplink(morning).startsWith("hermes://blueprint/morning-brief?"))
    check("bp-entry", blueprintCatalogEntry(morning)["scheduleHuman"].toString().contains("daily at 08:00"))

    // ---------- Suggestions ----------
    val suggFile = File(tmp, "cron/suggestions.json")
    val sugg = CronSuggestions(suggFile)
    val spec = fillBlueprint(morning, emptyMap())
    val rec = sugg.addSuggestion("Morning briefing", "desc", "catalog", spec, "catalog:test-1")
    check("sugg-add", rec != null)
    check("sugg-dedup-latch", sugg.addSuggestion("x", "y", "catalog", spec, "catalog:test-1") == null)
    check("sugg-pending-1", sugg.listPending().size == 1)
    check("sugg-dismiss", sugg.dismissSuggestion(rec!!.id))
    check("sugg-pending-0", sugg.listPending().isEmpty())
    val seeded = seedCatalogSuggestions(sugg)
    check("sugg-seed-4", seeded == 4 && sugg.listPending().size == 4)
    check("sugg-clear-resolved-1", sugg.clearResolved() == 1)
    check("sugg-pending-still-4", sugg.listPending().size == 4)

    // ---------- CronBlueprintTool (stub CronStore) ----------
    val tool = CronBlueprintTool(CronStore(), sugg)
    val listOut = tool.execute("{\"action\":\"list\"}")
    check("tool-list", listOut.contains("morning-brief") && listOut.contains("price-watch"))
    val createOut = tool.execute("{\"action\":\"create\",\"key\":\"morning-brief\",\"values\":{}}")
    check("tool-create", createOut.contains("stubjob12345"))
    val fillOut = tool.execute("{\"action\":\"fill\",\"key\":\"weekly-review\",\"values\":{}}")
    check("tool-fill", fillOut.contains("0 18 * * 0"))
    val badOut = tool.execute("{\"action\":\"create\",\"key\":\"nope\",\"values\":{}}")
    check("tool-bad-key", badOut.contains("nahi mila"))

    tmp.deleteRecursively()
    if (failures == 0) println("ALL-CHECKS-PASSED") else println("FAILURES=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
