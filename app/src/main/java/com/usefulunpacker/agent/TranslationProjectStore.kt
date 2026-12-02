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

/** App-private, no-backup storage. A project is an exact canonical parent directory, not a prefix. */
internal class TranslationProjectStore(private val directory: File) {
    private fun file(project: File): File {
        requireProjectPath(project)
        if(!project.isDirectory) throw TranslationProblem("PROJECT_MISSING")
        val key=MessageDigest.getInstance("SHA-256").digest(project.path.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return File(directory,"$key.rules.gz")
    }
    fun load(project: File): TranslationProjectRules = synchronized(lock) { read(file(project)) }
    private fun read(file: File): TranslationProjectRules {
        if(!file.exists()) return TranslationProjectRules(0,TranslationRules())
        requireProjectPath(file)
        if(!file.isFile || file.length()>65536) throw TranslationProblem("PROJECT_RULES_LIMIT")
        val bytes=GZIPInputStream(file.inputStream()).use { input -> input.readBytesBounded(65536) }
        val data=JSONObject(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString())
        if(data.getInt("v")!=1 || data.getLong("r")<1) throw TranslationProblem("INVALID_PROJECT_RULES")
        return TranslationProjectRules(data.getLong("r"),TranslationRules.read(data.getJSONObject("k")))
    }
    fun save(project: File, expected: Long, rules: TranslationRules): TranslationProjectRules = synchronized(lock) {
        val target=file(project)
        if(read(target).revision!=expected || expected==Long.MAX_VALUE) throw TranslationProblem("PROJECT_RULES_CHANGED")
        if(!directory.isDirectory && !directory.mkdirs()) throw TranslationProblem("PROJECT_STORAGE_FAILED")
        requireProjectPath(directory)
        val saved=TranslationProjectRules(expected+1,rules)
        val bytes=JSONObject().put("v",1).put("r",saved.revision).put("k",rules.json()).toString().toByteArray(Charsets.UTF_8)
        val temp=Files.createTempFile(directory.toPath(),"rules-",".tmp")
        try {
            GZIPOutputStream(Files.newOutputStream(temp)).use { it.write(bytes) }
            Files.move(temp,target.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
        saved
    }
    companion object { private val lock=Any() }
}

internal fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
    val out=java.io.ByteArrayOutputStream(); val buf=ByteArray(4096)
    while(true) { val n=read(buf); if(n<0) break; if(out.size()+n>limit) throw TranslationProblem("PROJECT_STORAGE_LIMIT");out.write(buf,0,n) }
    return out.toByteArray()
}

internal fun requireProjectPath(file: File) {
    if(file.absoluteFile != file.canonicalFile || Files.isSymbolicLink(file.toPath())) throw TranslationProblem("SYMLINK")
}
