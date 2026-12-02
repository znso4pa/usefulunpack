package com.usefulunpacker

import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentStorageTest {
    @get:Rule val temp=TemporaryFolder()
    private fun refusing(file: File, exception: Exception=IOException("injected cleanup")) = object:File(file.path) {
        override fun toPath():Path = throw exception
    }
    private fun diagnostics(block:(DiagnosticStore)->Unit) {
        val store=DiagnosticStore(temp.newFolder());val before=AppDiagnostics.store;AppDiagnostics.store=store
        try {block(store)} finally {AppDiagnostics.store=before;AppDiagnostics.takePending();store.close()}
    }
    @Test fun cleanupFailurePreservesPrimaryIoAndCancellationAndPublishesNoPrivateOutput() = diagnostics {store ->
        for(cancelled in listOf(false,true)) {
            val original:Exception=if(cancelled) CancellationException("primary cancel") else IOException("primary write failure")
            val file=temp.newFile().apply {writeText("private sentinel")};val sibling=temp.newFile().apply {writeText("recovery")}
            try {
                userIntent(if(cancelled) "private_cancel" else "private_failure") {
                    withPrivateTemporary(refusing(file)) {throw original}
                }
                fail("original exception")
            } catch(e:Exception) {assertSame(original,e)}
            assertTrue(file.exists());assertEquals("recovery",sibling.readText())
        }
        val rows=store.snapshot(includeOutputs=true)
        assertEquals(2,rows.size)
        assertEquals("FAILED",rows.single {it.feature=="private_failure"}.status)
        assertEquals("CANCELLED",rows.single {it.feature=="private_cancel"}.status)
        assertTrue(rows.all {it.cleanupFailed && it.text.contains("PRIVATE_TEMP_CLEANUP_FAILED") && it.outputs.isEmpty()})
        assertTrue(rows.none {it.text.contains("private sentinel")})
    }
    @Test fun cleanupFailureAfterSuccessfulWorkIsPartialFailure() = diagnostics {store ->
        val file=temp.newFile()
        val result=userIntent("private_success") {withPrivateTemporary(refusing(file)) {42}}
        assertEquals(42,result);assertTrue(file.exists())
        val row=store.snapshot(includeOutputs=true).single()
        assertEquals("PARTIAL_FAILURE",row.status);assertTrue(row.cleanupFailed);assertTrue(row.outputs.isEmpty())
    }
    @Test fun cleanupOnlyCancellationPropagatesWhileOriginalFailureKeepsPriority() = diagnostics {store ->
        val cancel=CancellationException("cleanup cancellation")
        try {userIntent("cleanup_cancel") {withPrivateTemporary(refusing(temp.newFile(),cancel)) {42}};fail("cancel")}
        catch(e:CancellationException) {assertSame(cancel,e)}
        val original=IOException("original write")
        try {userIntent("write_then_cleanup_cancel") {withPrivateTemporary(refusing(temp.newFile(),cancel)) {throw original}};fail("original")}
        catch(e:IOException) {assertSame(original,e)}
        assertEquals("CANCELLED",store.snapshot().single {it.feature=="cleanup_cancel"}.status)
        assertEquals("FAILED",store.snapshot().single {it.feature=="write_then_cleanup_cancel"}.status)
        assertTrue(store.snapshot().all {it.cleanupFailed})
    }
    @Test fun actualTemporaryIsRemovedWithoutDeletingNeighbourOrRegisteringPrivateArtifact() = diagnostics {store ->
        val file=temp.newFile();val sibling=temp.newFile().apply {writeText("preserve")}
        userIntent("private_write") {withPrivateTemporary(file) {file.writeText("private sentinel")}}
        assertFalse(file.exists());assertEquals("preserve",sibling.readText())
        assertEquals("SUCCESS",store.snapshot().single().status);assertTrue(store.snapshot(includeOutputs=true).single().outputs.isEmpty())
        userIntent("private_missing_temp") {withPrivateTemporary(file) {Unit}}
        assertTrue(store.snapshot().all {it.status=="SUCCESS"})
    }
}
