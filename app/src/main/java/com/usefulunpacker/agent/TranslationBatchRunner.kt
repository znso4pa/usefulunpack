package com.usefulunpacker

import java.util.concurrent.CancellationException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** One model batch job at a time; unrelated native archive slots remain available. */
internal class TranslationBatchRunner(private val draft: TranslationDraft, private val command: TranslationBatchCommand,
    private val signature: String, private val request: AgentRequest, private val logId: String,
    private val persist: (TranslationSnapshot) -> Unit, private val progress: (TranslationBatchCheckpoint) -> Unit = {}) {
    private val paused = AtomicBoolean()
    @Volatile var phase: String = "QUEUED"; private set
    @Volatile private var worker: Thread? = null
    private var checkpoint: TranslationBatchCheckpoint? = null
    private var unknownUsage = false
    private var attemptStarted = false
    val toolOffset: Int get() = (checkpoint?.attempts ?: 0) * 32
    fun cancel() { request.cancel() }
    @Synchronized fun pause() {
        if (phase == "FINISHED") return
        paused.set(true); if (phase == "QUEUED") worker?.interrupt(); phase = "PAUSING"
    }
    private fun save(value: TranslationBatchCheckpoint) {
        checkpoint = value
        draft.setBatch(value)
        persist(draft.snapshot()) // Before every request, and atomically with every committed draft delta.
        progress(value)
    }
    fun beforeRequest(bytes: Int, outputLimit: Int) {
        request.checkActive()
        val c = checkNotNull(checkpoint)
        if (unknownUsage) throw TranslationBatchStop(TranslationBatchReason.USAGE_UNKNOWN)
        // Conservative scheduling estimate, not a promise about provider-side billing/tokenization.
        val reserve = bytes.toLong() + outputLimit + 1024
        if (c.spent + reserve > c.plan.budget) throw TranslationBatchStop(TranslationBatchReason.BUDGET)
        save(c.copy(reserved = reserve, requests = c.requests + 1, attempts = c.attempts + if (attemptStarted) 0 else 1))
        attemptStarted = true
    }
    fun usage(value: AgentModelUsage) {
        val c = checkNotNull(checkpoint)
        val input = value.input?.takeIf { it in 0..1_000_000_000L }
        val output = value.output?.takeIf { it in 0..1_000_000_000L }
        val missing = input == null || output == null
        unknownUsage = unknownUsage || missing
        val known = (input ?: 0) + (output ?: 0)
        save(c.copy(input = c.input + (input ?: 0), output = c.output + (output ?: 0), reserved = 0,
            estimated = c.estimated + if (missing) (c.reserved - known).coerceAtLeast(0) else 0))
    }
    private fun pauseAt(reason: TranslationBatchReason) {
        val c = checkNotNull(checkpoint)
        save(c.copy(status = TranslationBatchStatus.PAUSED, reason = reason,estimated=c.estimated+c.reserved,reserved=0))
    }
    fun run(complete: (TranslationTurn) -> Unit): TranslationBatchCheckpoint {
        var acquired = false
        worker = Thread.currentThread()
        try {
            if(command.plan.end>draft.document.size) throw TranslationProblem("INVALID_BATCH_PLAN")
            val old = draft.batch()
            if (command.resume) {
                if (old == null || old.signature != signature || old.plan.copy(maxBatches=command.plan.maxBatches,budget=command.plan.budget) != command.plan ||
                    command.plan.budget < old.plan.budget || command.plan.maxBatches < old.plan.maxBatches) throw TranslationProblem("BATCH_CONFIG_CHANGED")
                if(old.reason==TranslationBatchReason.USAGE_UNKNOWN) throw TranslationProblem("BATCH_USAGE_REQUIRED")
                if ((old.status in setOf(TranslationBatchStatus.QUEUED, TranslationBatchStatus.RUNNING, TranslationBatchStatus.PAUSING) || old.reason==TranslationBatchReason.INTERRUPTED) &&
                    !command.acknowledgeInterrupted) throw TranslationProblem("BATCH_INTERRUPTED")
                val recovered = if (old.status in setOf(TranslationBatchStatus.QUEUED,TranslationBatchStatus.RUNNING,TranslationBatchStatus.PAUSING)) old.recovered() else old
                if (old.reason == TranslationBatchReason.REVIEW && (old.lastStart until old.lastStart+old.lastCount).any { draft.reviewRow(it).isNotEmpty() }) {
                    throw TranslationProblem("ROW_REVIEW_REQUIRED")
                }
                save(recovered.copy(plan=command.plan, status=TranslationBatchStatus.QUEUED, reason=TranslationBatchReason.NONE, logId=logId))
            } else {
                save(TranslationBatchCheckpoint(command.plan, signature=signature, logId=logId, status=TranslationBatchStatus.QUEUED))
            }
            request.checkActive()
            if (paused.get()) throw TranslationBatchStop(TranslationBatchReason.USER)
            slots.acquire(); acquired = true
            synchronized(this) { phase = "RUNNING" }
            while (true) {
                request.checkActive()
                if (paused.get()) throw TranslationBatchStop(TranslationBatchReason.USER)
                var c = checkNotNull(checkpoint)
                var start = c.cursor
                while (start < c.plan.end && draft.state(start) != TranslationRowState.UNPROCESSED) start++
                if (start != c.cursor) { save(c.copy(cursor=start,skipped=c.skipped+start-c.cursor)); c=checkNotNull(checkpoint) }
                if (start == c.plan.end) { save(c.copy(status=TranslationBatchStatus.COMPLETE,
                    reason=if(c.spent>c.plan.budget) TranslationBatchReason.BUDGET else TranslationBatchReason.NONE)); break }
                if (c.attempts >= c.plan.maxBatches) throw TranslationBatchStop(TranslationBatchReason.BATCH_LIMIT)
                var count = 1
                while (count < c.plan.size && start+count < c.plan.end && draft.state(start+count)==TranslationRowState.UNPROCESSED) count++
                // Reduce a candidate batch to the established source-byte limit; one oversized line stops.
                while (count > 1 && draft.batchBytes(start,count) > 12*1024) count--
                save(c.copy(lastStart=start,lastCount=count,status=TranslationBatchStatus.RUNNING))
                if ((start until start+count).any { draft.reviewRow(it).isNotEmpty() }) throw TranslationBatchStop(TranslationBatchReason.REVIEW)
                attemptStarted = false
                val selectedCount = count
                val turn = draft.beginUnprocessed(start,count) {
                    val current = checkNotNull(checkpoint)
                    save(current.copy(cursor=start+selectedCount,rows=current.rows+selectedCount,batches=current.batches+1))
                }
                complete(turn)
                if (!turn.applied) throw TranslationBatchStop(TranslationBatchReason.NO_PROPOSAL)
                if ((start until start+count).any { draft.reviewRow(it).isNotEmpty() }) throw TranslationBatchStop(TranslationBatchReason.REVIEW)
                if (unknownUsage) throw TranslationBatchStop(TranslationBatchReason.USAGE_UNKNOWN)
            }
        } catch (e: TranslationBatchStop) {
            Thread.interrupted()
            if(request.cancellationRequested) finishCancelled() else pauseAt(e.reason)
        } catch (e: InterruptedException) {
            Thread.interrupted()
            if (request.cancellationRequested) finishCancelled() else pauseAt(if(paused.get()) TranslationBatchReason.USER else TranslationBatchReason.INTERRUPTED)
        } catch (e: CancellationException) {
            finishCancelled()
        } catch (e: Exception) {
            checkpoint?.let { c ->
                Thread.interrupted()
                save(c.copy(status=if(request.cancellationRequested) TranslationBatchStatus.CANCELLED else TranslationBatchStatus.PAUSED,
                    reason=if(request.cancellationRequested) TranslationBatchReason.USER else TranslationBatchReason.ERROR,
                    estimated=c.estimated+c.reserved,reserved=0))
            }
            throw e
        } finally {
            worker = null
            if (acquired) slots.release()
            phase = "FINISHED"
        }
        return checkNotNull(checkpoint)
    }
    private fun finishCancelled() {
        Thread.interrupted() // Final checkpoint I/O must remain possible after request cancellation.
        val c = checkNotNull(checkpoint)
        save(c.copy(status=TranslationBatchStatus.CANCELLED,reason=TranslationBatchReason.USER,estimated=c.estimated+c.reserved,reserved=0))
    }
    companion object { private val slots = Semaphore(1, true) }
}
