package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.CancellationException

internal data class LocalizationProjectEntry(val path: String, val status: String, val reason: String = "",
    val report: LocalizationReport? = null, val sourceHash: String = "", val translationHash: String = "") {
    fun json() = JSONObject().put("path",path).put("status",status).put("reason",reason)
        .put("errors",report?.errors ?: 0).put("warnings",report?.let {it.totalIssues-it.errors} ?: 0)
        .apply {
            report?.let {put("sourceLines",it.sourceLines);put("translationLines",it.translationLines)
                put("checkedLines",it.checkedLines);put("skippedLines",it.skippedLines);put("aligned",it.aligned)}
            if(sourceHash.isNotEmpty()) put("sourceSha256",sourceHash)
            if(translationHash.isNotEmpty()) put("translationSha256",translationHash)
        }
}
internal data class LocalizationProjectReport(val entries: List<LocalizationProjectEntry>, val limited: Boolean,
    val ignored: Int, val bytesRead: Long, val profile: String) {
    val complete get() = !limited && entries.isNotEmpty() && entries.all {it.status in setOf("NO_FINDINGS","REVIEW_REQUIRED","ERRORS_FOUND")}
    val status get() = when {
        !complete -> "INCOMPLETE"
        entries.any {it.status=="ERRORS_FOUND"} -> "ERRORS_FOUND"
        entries.any {it.status=="REVIEW_REQUIRED"} -> "REVIEW_REQUIRED"
        else -> "NO_FINDINGS"
    }
    fun json(offset: Int=0, limit: Int=20): JSONObject {
        require(offset>=0 && limit in 1..50)
        return JSONObject().put("scope","project").put("status",status).put("complete",complete).put("limited",limited)
            .put("profile",profile).put("files",entries.count {it.path!="."}).put("checkedFiles",entries.count {it.report!=null}).put("ignoredFiles",ignored).put("bytesRead",bytesRead)
            .put("errors",entries.sumOf {it.report?.errors ?: 0}).put("warnings",entries.sumOf {it.report?.let {r->r.totalIssues-r.errors} ?: 0})
            .put("extensions",JSONArray(LocalizationProject.extensions.sorted()))
            .put("issues",JSONArray(entries.drop(offset).take(limit).map(LocalizationProjectEntry::json)))
            .apply {if(offset.toLong()+limit<entries.size) put("nextAfter",(offset+limit).toString())}
    }
    fun deliveryJson(): JSONObject = json(0,50).apply {
        remove("nextAfter");put("issues",JSONArray(entries.map(LocalizationProjectEntry::json)))
        put("schema","uu-localization-project-v1");put("scopeNote","Physical-line safety checks only; not translation quality or engine validation.")
    }
}

/** Bounded, read-only tree pairing. Non-text assets are explicitly outside the declared scope. */
internal object LocalizationProject {
    val extensions=setOf("txt","ks","rpy","csv","tsv","json","po")
    private class Limit : RuntimeException()
    fun check(source: File, translation: File, sourceEncoding: String="auto", translationEncoding: String="auto",
        targetEncoding: String="translation", profile: String="encoding", cancelled: ()->Boolean={false},
        maxBytes: Long=64L*1024*1024, maxDurationMs: Long=15000, maxFiles: Int=200): LocalizationProjectReport {
        require(maxBytes>=0 && maxDurationMs>=0 && maxFiles in 1..200)
        if(profile !in setOf("encoding","named","printf")) throw LocalizationCheckException("UNSUPPORTED_PROFILE")
        for(root in listOf(source,translation)) if(root.absoluteFile!=root.canonicalFile || !root.isDirectory)
            throw LocalizationCheckException("INVALID_PROJECT_ROOT")
        if(source!=translation && (source.toPath().startsWith(translation.toPath()) || translation.toPath().startsWith(source.toPath())))
            throw LocalizationCheckException("OVERLAPPING_PROJECT_ROOTS")
        val start=System.nanoTime();var bytes=0L;var nodes=0;var ignored=0;var limited=false
        val entries=mutableListOf<LocalizationProjectEntry>()
        val dirs=mutableListOf<Pair<File,ComparedFileStamp>>()
        fun active() {
            if(cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
            if((System.nanoTime()-start)/1_000_000>=maxDurationMs) throw Limit()
        }
        fun attributes(file:File)=Files.readAttributes(file.toPath(),BasicFileAttributes::class.java,NOFOLLOW_LINKS)
        fun inventory(root:File): Map<String,ComparedFileStamp> {
            val result=sortedMapOf<String,ComparedFileStamp>()
            val pending=ArrayDeque<Pair<String,Int>>().apply {add("" to 0)}
            while(pending.isNotEmpty()) {
                active();val (path,depth)=pending.removeFirst()
                if(depth>16) throw Limit()
                val dir=DirectoryComparator.safeFile(root,path)
                if(dir.canonicalFile!=dir || !attributes(dir).isDirectory) throw IOException("PROJECT_CHANGED")
                dirs+=dir to ComparedFileStamp.of(attributes(dir))
                Files.newDirectoryStream(dir.toPath()).use {stream -> for(child in stream) {
                    active();if(++nodes>4000) throw Limit()
                    val relative=if(path.isEmpty()) child.fileName.toString() else "$path/${child.fileName}"
                    if(relative.length>512 || relative.any {it.isISOControl() || it=='\\'}) throw Limit()
                    val attr=attributes(child.toFile())
                    when {
                        attr.isSymbolicLink -> {if(entries.size>=400) throw Limit();entries+=LocalizationProjectEntry(relative,"NOT_COVERED","SYMLINK")}
                        attr.isDirectory -> pending.add(relative to depth+1)
                        attr.isRegularFile && child.fileName.toString().substringAfterLast('.',"").lowercase(java.util.Locale.ROOT) in extensions -> {
                            if(result.size>=maxFiles) throw Limit()
                            result[relative]=ComparedFileStamp.of(attr)
                        }
                        else -> ignored++
                    }
                }}
            }
            return result
        }
        fun stable(file:File, stamp:ComparedFileStamp)=file.canonicalFile==file && !Files.isSymbolicLink(file.toPath()) && ComparedFileStamp.of(attributes(file))==stamp
        fun hash(file:File):String {
            val digest=MessageDigest.getInstance("SHA-256")
            java.nio.channels.Channels.newInputStream(Files.newByteChannel(file.toPath(),setOf(java.nio.file.StandardOpenOption.READ,NOFOLLOW_LINKS))).use {input ->
                val buffer=ByteArray(8192)
                while(true) {active();val n=input.read(buffer);if(n<0) break;bytes+=n;if(bytes>maxBytes) throw Limit();digest.update(buffer,0,n)}
            }
            return digest.digest().joinToString("") {"%02x".format(it.toInt() and 255)}
        }
        try {
            val a=inventory(source);val b=inventory(translation)
            for(path in (a.keys+b.keys).sorted()) {
                active();val left=a[path];val right=b[path]
                if(left==null || right==null) {entries+=LocalizationProjectEntry(path,if(left==null) "EXTRA_TRANSLATION" else "MISSING_TRANSLATION");continue}
                try {
                    val x=DirectoryComparator.safeFile(source,path);val y=DirectoryComparator.safeFile(translation,path)
                    if(!stable(x,left) || !stable(y,right)) throw LocalizationCheckException("FILE_CHANGED")
                    if(left.size>2*1024*1024 || right.size>2*1024*1024) throw LocalizationCheckException("FILE_TOO_LARGE")
                    if(bytes+2*(left.size+right.size)>maxBytes) throw Limit()
                    // Account for the checker read and the independent hash read; neither is free work.
                    bytes+=left.size+right.size
                    val report=LocalizationChecker.check(x,y,sourceEncoding,translationEncoding,targetEncoding,profile,{active();false})
                    val ah=hash(x);val bh=hash(y)
                    if(!stable(x,left) || !stable(y,right)) throw LocalizationCheckException("FILE_CHANGED")
                    val state=when {
                        !report.aligned || report.skippedLines>0 || report.limited -> "INCOMPLETE"
                        report.errors>0 -> "ERRORS_FOUND"
                        report.totalIssues>0 -> "REVIEW_REQUIRED"
                        else -> "NO_FINDINGS"
                    }
                    entries+=LocalizationProjectEntry(path,state,report=report.copy(issues=emptyList(),skippedExamples=emptyList()),sourceHash=ah,translationHash=bh)
                } catch(e:LocalizationCheckException) {entries+=LocalizationProjectEntry(path,"NOT_COVERED",e.reason)}
                catch(_:IOException) {entries+=LocalizationProjectEntry(path,"UNREADABLE","IO")}
                catch(_:SecurityException) {entries+=LocalizationProjectEntry(path,"UNREADABLE","ACCESS_DENIED")}
            }
            for((dir,stamp) in dirs) {active();if(!stable(dir,stamp)) throw LocalizationCheckException("DIRECTORY_CHANGED")}
        } catch(_:Limit) {limited=true}
        catch(e:LocalizationCheckException) {entries+=LocalizationProjectEntry(".","NOT_COVERED",e.reason)}
        catch(_:IOException) {entries+=LocalizationProjectEntry(".","UNREADABLE","IO")}
        catch(_:SecurityException) {entries+=LocalizationProjectEntry(".","UNREADABLE","ACCESS_DENIED")}
        return LocalizationProjectReport(entries,limited,ignored,bytes,profile)
    }
}
