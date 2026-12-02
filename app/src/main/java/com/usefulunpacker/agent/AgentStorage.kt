package com.usefulunpacker

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException

/** Private snapshots and credentials must never become task-output receipts. */
internal fun <T> withPrivateTemporary(file: File, work: () -> T): T {
    var primary: Throwable? = null
    try {
        return work()
    } catch(e: Throwable) {
        primary=e
        throw e
    } finally {
        try {
            if(Files.deleteIfExists(file.toPath())) AppDiagnostics.begin("cleanup").success()
        } catch(e: Exception) {
            AppDiagnostics.begin("cleanup").fail(FailureCode.CLEANUP,"PRIVATE_TEMP_CLEANUP_FAILED (${e.javaClass.simpleName})")
            // Keep the actual write/cancellation exception; cleanup remains a separate diagnostic.
            // A cleanup-only cancellation still propagates instead of fabricating successful work.
            if(primary==null && e is CancellationException) throw e
        }
    }
}
