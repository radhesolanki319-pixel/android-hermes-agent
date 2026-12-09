package com.hermes.agent.tools.environments

/**
 * Opt-in interrupt/poll tracing — asal roop: `tools/environments/base_wait.py`
 * (`HERMES_DEBUG_INTERRUPT=1`).
 *
 * Har method no-op hai jab tak `enabled` na ho. Logger injectable hai
 * (asal module logger ki jagah).
 */
class WaitTrace(
    procPid: Long?,
    private val timeoutSeconds: Int,
    private val enabled: Boolean,
    private val log: (String) -> Unit = {},
    private val getActivityCallback: () -> ((String) -> Unit)? = { null },
) {
    var iterations: Int = 0
    private val startNanos: Long = System.nanoTime()
    private var lastHeartbeatNanos: Long = startNanos
    private val pid: Long? = procPid
    private val tid: Long = Thread.currentThread().id
    private var cbWasNone: Boolean = getActivityCallback() == null

    private fun elapsedSeconds(): Double = (System.nanoTime() - startNanos) / 1e9

    private fun emit(event: String, detail: String) {
        log("[interrupt-debug] _wait_for_process $event tid=$tid pid=$pid $detail")
    }

    fun enter() {
        if (!enabled) return
        emit(
            "ENTER",
            "timeout=${timeoutSeconds}s activity_cb=${if (cbWasNone) "MISSING" else "set"} " +
                "initial_interrupt=${InterruptState.isInterrupted()}",
        )
    }

    fun interrupted() {
        if (!enabled) return
        emit("INTERRUPT DETECTED", "iter=$iterations elapsed=${"%.1f".format(elapsedSeconds())}s — killing process group")
    }

    fun timedOut() {
        if (!enabled) return
        emit("TIMEOUT", "iter=$iterations timeout=${timeoutSeconds}s")
    }

    fun heartbeat() {
        if (!enabled) return
        val now = System.nanoTime()
        if ((now - lastHeartbeatNanos) / 1e9 < 30.0) return
        val cbNowNone = getActivityCallback() == null
        emit(
            "HEARTBEAT",
            "iter=$iterations elapsed=${"%.0f".format(elapsedSeconds())}s interrupt=${InterruptState.isInterrupted()} " +
                "activity_cb=${if (cbNowNone) "MISSING" else "set"}" +
                if (cbNowNone && !cbWasNone) " (LOST during run)" else "",
        )
        lastHeartbeatNanos = now
        cbWasNone = cbNowNone
    }

    fun exceptionExit() {
        if (!enabled) return
        emit("EXCEPTION_EXIT", "iter=$iterations elapsed=${"%.1f".format(elapsedSeconds())}s — killing subprocess group before re-raise")
    }

    fun naturalExit(returncode: Int?) {
        if (!enabled) return
        emit("EXIT (natural)", "iter=$iterations elapsed=${"%.1f".format(elapsedSeconds())}s returncode=$returncode")
    }
}
