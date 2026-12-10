package com.hermes.agent.surfaces

/**
 * REPL session engine — PARITY_LIST §11 (CLI REPL) ka dil.
 *
 * Asal `cli.py` ki REPL ek interactive loop hai: prompt par
 * likha text ya toh slash command banta hai, ya agent turn.
 * Agent ke chalte samay likha text `display.busy_input_mode`
 * (`hermes_cli/cli_init_mixin.py`, `cli_config_load.py`) se
 * route hota hai:
 * - "interrupt" (default): chal raha turn rukta hai aur likha
 *   text agla turn ban jata hai.
 * - "queue": text kataar me lagta hai, turn ke baad chalta hai.
 * - "steer": text chalte turn ke beech me ghusaya jata hai
 *   (agent ka steer raasta); ghus na paya toh woh bacha hua
 *   text agla turn ban jata hai (leftover steer).
 *
 * Yaha wohi engine Android roop me hai — rendering se alag,
 * sirf seams par: turn chalane wala ([ReplTurnRunner]), slash
 * dispatch ([ReplSlashPort]) aur session banane wala
 * ([ReplSessionPort]) wiring par HermesAgent / SlashDispatch /
 * SessionManager se judega. ChatActivity ki chat screen is
 * engine ka pehla graahak ban sakti hai; abhi uski apni seedhi
 * send wali raah hai (busy par dohra send rokta hai — busy
 * routing waha nahi hai, woh yahi se milegi).
 */
enum class BusyInputMode { INTERRUPT, QUEUE, STEER }

fun parseBusyInputMode(raw: String?): BusyInputMode {
    return when (raw?.trim()?.lowercase()) {
        "queue" -> BusyInputMode.QUEUE
        "steer" -> BusyInputMode.STEER
        else -> BusyInputMode.INTERRUPT
    }
}

/** Ek turn ka aakhri natija (HermesAgent.TurnResult ka chhota roop). */
data class ReplTurnOutcome(
    val status: String,
    val finalText: String? = null,
    val error: String? = null,
    val interrupted: Boolean = false
)

/** Turn ki beech-wali khabrein engine se listener tak. */
interface ReplTurnSink {
    fun onTextDelta(text: String)
    fun onToolCalls(names: List<String>)
    fun onFinished(outcome: ReplTurnOutcome)
}

/** Agent ko chalane wala seam (wiring: HermesAgent). */
interface ReplTurnRunner {
    fun startTurn(sessionId: String, text: String, sink: ReplTurnSink)
    fun cancel(sessionId: String): Boolean
    fun steer(sessionId: String, text: String): Boolean
}

sealed interface ReplSlashOutcome {
    /** Slash command hi nahi tha. */
    object NotACommand : ReplSlashOutcome

    /** Sambhal liya; [output] ho toh surface par dikhao. */
    data class Handled(val output: String? = null) : ReplSlashOutcome

    /** Command tha par chal nahi paya. */
    data class Failed(val message: String) : ReplSlashOutcome
}

/** Slash dispatch ka seam (wiring: SlashDispatch + SlashAgentOps). */
interface ReplSlashPort {
    fun dispatch(text: String, sessionId: String): ReplSlashOutcome
}

/** Session banane/dene wala seam (wiring: SessionManager). */
interface ReplSessionPort {
    fun ensureSession(): String
    fun newSession(): String
}

/** Surface (chat screen) ko engine ki khabrein. */
interface ReplListener {
    fun onUserTurn(text: String) {}
    fun onTextDelta(text: String) {}
    fun onToolCalls(names: List<String>) {}
    fun onTurnFinished(outcome: ReplTurnOutcome) {}
    fun onSlashOutput(text: String) {}
    fun onNotice(text: String) {}
}

sealed interface ReplSubmitOutcome {
    object Ignored : ReplSubmitOutcome
    object Started : ReplSubmitOutcome
    data class Queued(val position: Int) : ReplSubmitOutcome
    object Steered : ReplSubmitOutcome
    object Interrupting : ReplSubmitOutcome
    data class SlashHandled(val output: String?) : ReplSubmitOutcome
}

/**
 * Ek REPL baithak: ek session, ek samay par ek turn, busy
 * routing, kataar aur history.
 *
 * Dhaga-niyam: saare calls ek hi dhage se aane chahiye
 * (surface ka main/coroutine dhaga); runner ke callbacks bhi
 * usi par aayein — wiring iska dhyaan rakhe.
 */
class ReplEngine(
    private val runner: ReplTurnRunner,
    private val slashPort: ReplSlashPort,
    private val sessionPort: ReplSessionPort,
    private val history: ReplHistoryStore,
    busyInputMode: BusyInputMode = BusyInputMode.INTERRUPT,
    private val listener: ReplListener = object : ReplListener {}
) {
    var busyInputMode: BusyInputMode = busyInputMode

    private var sessionId: String? = null
    private var busy = false
    private val queue = ArrayDeque<String>()

    /** Interrupt ke baad jo text agla turn banega. */
    private var pendingAfterInterrupt: String? = null

    fun currentSessionId(): String = sessionId ?: sessionPort.ensureSession().also { sessionId = it }

    fun isBusy(): Boolean = busy

    fun queuedCount(): Int = queue.size + if (pendingAfterInterrupt != null) 1 else 0

    /** Nayi baithak: naya session, kataar saaf. */
    fun newSession(): String {
        val id = sessionPort.newSession()
        sessionId = id
        queue.clear()
        pendingAfterInterrupt = null
        return id
    }

    fun submit(rawText: String): ReplSubmitOutcome {
        val text = rawText
        if (text.isBlank()) return ReplSubmitOutcome.Ignored
        history.append(text)

        if (isSlashText(text)) {
            return when (val outcome = slashPort.dispatch(text.trim(), currentSessionId())) {
                is ReplSlashOutcome.Handled -> {
                    outcome.output?.let { listener.onSlashOutput(it) }
                    ReplSubmitOutcome.SlashHandled(outcome.output)
                }
                is ReplSlashOutcome.Failed -> {
                    listener.onNotice(outcome.message)
                    ReplSubmitOutcome.SlashHandled(outcome.message)
                }
                ReplSlashOutcome.NotACommand -> startOrRoute(text)
            }
        }
        return startOrRoute(text)
    }

    private fun startOrRoute(text: String): ReplSubmitOutcome {
        if (!busy) {
            startTurn(text)
            return ReplSubmitOutcome.Started
        }
        return when (busyInputMode) {
            BusyInputMode.STEER -> {
                if (runner.steer(currentSessionId(), text)) {
                    ReplSubmitOutcome.Steered
                } else {
                    queue.addLast(text)
                    ReplSubmitOutcome.Queued(queue.size)
                }
            }
            BusyInputMode.QUEUE -> {
                queue.addLast(text)
                ReplSubmitOutcome.Queued(queue.size)
            }
            BusyInputMode.INTERRUPT -> {
                pendingAfterInterrupt = text
                runner.cancel(currentSessionId())
                ReplSubmitOutcome.Interrupting
            }
        }
    }

    /** Chal raha turn roko (Ctrl+C / interrupt command ka raasta). */
    fun interrupt(): Boolean {
        if (!busy) return false
        return runner.cancel(currentSessionId())
    }

    private fun startTurn(text: String) {
        busy = true
        listener.onUserTurn(text)
        runner.startTurn(currentSessionId(), text, object : ReplTurnSink {
            override fun onTextDelta(text: String) = listener.onTextDelta(text)
            override fun onToolCalls(names: List<String>) = listener.onToolCalls(names)
            override fun onFinished(outcome: ReplTurnOutcome) {
                busy = false
                listener.onTurnFinished(outcome)
                drainNext()
            }
        })
    }

    private fun drainNext() {
        val next = pendingAfterInterrupt ?: if (queue.isEmpty()) null else queue.removeFirst()
        pendingAfterInterrupt = null
        if (next != null) startTurn(next)
    }

    companion object {
        /** Text slash command hai kya (aage ke space ke baad `/`). */
        fun isSlashText(text: String): Boolean = text.trimStart().startsWith("/")
    }
}
