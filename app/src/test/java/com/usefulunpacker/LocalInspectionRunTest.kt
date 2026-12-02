package com.usefulunpacker

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LocalInspectionRunTest {
    @Test fun cancellingBeforeDelayedUiCallbackDiscardsSuccessAndFailureResults() {
        for(outcome in listOf("success","failure","partial")) {
            val run=LocalInspectionRun();val queue=ArrayDeque<()->Unit>();val shown=mutableListOf<String>()
            queue.add {shown+=if(run.publish()) outcome else "cancelled"}
            assertTrue(run.cancel());queue.removeFirst()()
            assertEquals(listOf("cancelled"),shown);assertTrue(run.isCancelled());assertFalse(run.publish())
        }
    }
    @Test fun committedResultCannotBeRetroactivelyCancelledOrPublishedTwice() {
        val run=LocalInspectionRun();assertTrue(run.publish());assertFalse(run.cancel());assertFalse(run.publish());assertFalse(run.isCancelled())
    }
    @Test fun cancellationAndPublicationHaveOneWinnerAcrossThreads() {
        val pool=Executors.newFixedThreadPool(2)
        try {
            for(cancelFirst in listOf(true,false)) {
                val run=LocalInspectionRun();val firstDone=CountDownLatch(1)
                val first=pool.submit<Boolean> {try {if(cancelFirst) run.cancel() else run.publish()} finally {firstDone.countDown()}}
                val second=pool.submit<Boolean> {check(firstDone.await(5,TimeUnit.SECONDS));if(cancelFirst) run.publish() else run.cancel()}
                assertTrue(first.get(5,TimeUnit.SECONDS));assertFalse(second.get(5,TimeUnit.SECONDS));assertEquals(cancelFirst,run.isCancelled())
            }
        } finally {pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS))}
    }
}
