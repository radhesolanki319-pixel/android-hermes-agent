package com.hermes.agent.tools.environments

/**
 * Per-thread interrupt signaling — asal roop: `tools/interrupt.py`.
 *
 * Thread-scoped hai taaki ek session ko interrupt karna doosre session ke tools
 * ko na maare (gateway ek process me kai agents chalata hai).
 * Android par thread-id `Thread.currentThread().id` hai (Python `threading.ident` jaisa).
 */
object InterruptState {
    private val lock = Any()
    private val interruptedThreads = mutableSetOf<Long>()
    private val interruptReasons = mutableMapOf<Long, String>()
    private val yieldThreads = mutableSetOf<Long>()

    /** Deadline worker kis tool-worker thread ke liye kaam kar raha hai (context-local jaisa). */
    val actingForTid: ThreadLocal<Long?> = ThreadLocal.withInitial { null }

    fun setInterrupt(active: Boolean, threadId: Long? = null, reason: String? = null) {
        val tid = threadId ?: Thread.currentThread().id
        synchronized(lock) {
            if (active) interruptedThreads.add(tid) else interruptedThreads.remove(tid)
            if (active && reason != null) interruptReasons[tid] = reason else interruptReasons.remove(tid)
            if (!active) yieldThreads.remove(tid)
        }
    }

    fun isInterrupted(): Boolean =
        isThreadInterrupted(Thread.currentThread().id) || isThreadInterrupted(actingForTid.get())

    fun isThreadInterrupted(threadId: Long?): Boolean {
        if (threadId == null) return false
        synchronized(lock) { return threadId in interruptedThreads }
    }

    /** Lambi foreground command ko background ko saunpne ke liye yield maango (kill nahi). */
    fun requestYield(threadId: Long) {
        synchronized(lock) { yieldThreads.add(threadId) }
    }

    fun isThreadYieldRequested(threadId: Long?): Boolean {
        if (threadId == null) return false
        synchronized(lock) { return threadId in yieldThreads }
    }

    /** Pending yield ko atomically lo; true jab ek pending tha. */
    fun consumeYield(threadId: Long?): Boolean {
        if (threadId == null) return false
        synchronized(lock) {
            if (threadId in yieldThreads) {
                yieldThreads.remove(threadId)
                return true
            }
            return false
        }
    }

    fun runIfNotInterrupted(callback: () -> Unit): Boolean {
        val tid = Thread.currentThread().id
        synchronized(lock) {
            if (tid in interruptedThreads) return false
            callback()
            return true
        }
    }

    fun getInterruptReason(): String? {
        synchronized(lock) { return interruptReasons[Thread.currentThread().id] }
    }

    fun clearCurrentThreadInterrupt() {
        setInterrupt(false)
    }
}
