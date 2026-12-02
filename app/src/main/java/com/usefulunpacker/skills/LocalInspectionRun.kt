package com.usefulunpacker

import java.util.concurrent.atomic.AtomicReference

/** A computed result stays cancellable until its UI callback commits the terminal state. */
internal class LocalInspectionRun {
    private enum class State { RUNNING, CANCELLED, DELIVERED }
    private val state=AtomicReference(State.RUNNING)
    fun cancel(): Boolean = state.compareAndSet(State.RUNNING,State.CANCELLED)
    fun isCancelled(): Boolean = state.get()==State.CANCELLED
    fun publish(): Boolean = state.compareAndSet(State.RUNNING,State.DELIVERED)
}
