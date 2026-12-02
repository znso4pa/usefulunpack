package com.usefulunpacker

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal data class TranslationProjectRules(val revision: Long, val rules: TranslationRules)
internal data class TranslationProjectMemory(val revision: Long, val memory: TranslationMemory)

/** App-private, no-backup storage. A project is an exact canonical parent directory, not a prefix. */
internal class TranslationProjectStore(private val directory: File) {
    private fun file(project: File, kind: String = "rules"): File {
        requireProjectPath(project)
        if(!project.isDirectory) throw TranslationProblem("PROJECT_MISSING")
        val key=MessageDigest.getInstance("SHA-256").digest(project.path.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return File(directory,"$key.$kind.gz")
    }
    private fun read(file: File, limit: Int): JSONObject? {
        if(!file.exists()) return null
        requireProjectPath(file)
        if(!file.isFile || file.length()>limit) throw TranslationProblem("PROJECT_STORAGE_LIMIT")
        val bytes=GZIPInputStream(file.inputStream()).use { input -> input.readBytesBounded(limit) }
        val data=JSONObject(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString())
        if(data.getInt("v")!=1 || data.getLong("r")<1) throw TranslationProblem("INVALID_PROJECT_STORAGE")
        return data
    }
    private fun write(target: File, data: JSONObject, limit: Int) {
        val bytes=data.toString().toByteArray(Charsets.UTF_8)
        if(bytes.size>limit) throw TranslationProblem("PROJECT_STORAGE_LIMIT")
        if(!directory.isDirectory && !directory.mkdirs()) throw TranslationProblem("PROJECT_STORAGE_FAILED")
        requireProjectPath(directory)
        val temp=Files.createTempFile(directory.toPath(),"project-",".tmp")
        try {
            GZIPOutputStream(Files.newOutputStream(temp)).use { it.write(bytes) }
            Files.move(temp,target.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
    }
    fun load(project: File): TranslationProjectRules = synchronized(lock) {
        read(file(project),65536)?.let { TranslationProjectRules(it.getLong("r"),TranslationRules.read(it.getJSONObject("k"))) }
            ?: TranslationProjectRules(0,TranslationRules())
    }
    fun save(project: File, expected: Long, rules: TranslationRules): TranslationProjectRules = synchronized(lock) {
        if(load(project).revision!=expected || expected==Long.MAX_VALUE) throw TranslationProblem("PROJECT_RULES_CHANGED")
        val saved=TranslationProjectRules(expected+1,rules)
        write(file(project),JSONObject().put("v",1).put("r",saved.revision).put("k",rules.json()),65536)
        saved
    }
    fun memory(project: File): TranslationProjectMemory = synchronized(lock) {
        read(file(project,"memory"),MEMORY_LIMIT)?.let {
            TranslationProjectMemory(it.getLong("r"),TranslationMemory.read(it.getJSONArray("m")))
        } ?: TranslationProjectMemory(0,TranslationMemory())
    }
    fun saveMemory(project: File, expected: Long, memory: TranslationMemory): TranslationProjectMemory = synchronized(lock) {
        if(memory(project).revision!=expected || expected==Long.MAX_VALUE) throw TranslationProblem("TRANSLATION_MEMORY_CHANGED")
        val saved=TranslationProjectMemory(expected+1,memory)
        write(file(project,"memory"),JSONObject().put("v",1).put("r",saved.revision).put("m",memory.json()),MEMORY_LIMIT)
        saved
    }
    fun clearMemory(project: File, expected: Long): TranslationProjectMemory = saveMemory(project,expected,TranslationMemory())
    companion object { private val lock=Any(); private const val MEMORY_LIMIT=2*1024*1024+1024 }
}

internal fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
    val out=java.io.ByteArrayOutputStream(); val buf=ByteArray(4096)
    while(true) { val n=read(buf); if(n<0) break; if(out.size()+n>limit) throw TranslationProblem("PROJECT_STORAGE_LIMIT");out.write(buf,0,n) }
    return out.toByteArray()
}
internal fun requireProjectPath(file: File) {
    if(file.absoluteFile != file.canonicalFile || Files.isSymbolicLink(file.toPath())) throw TranslationProblem("SYMLINK")
}
internal object TranslationProjectIo {
    val executor: java.util.concurrent.Executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r,"uu-project-io").apply { isDaemon=true }
    }
}
