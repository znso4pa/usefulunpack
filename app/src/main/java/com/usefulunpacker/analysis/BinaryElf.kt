package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import kotlin.math.log2
import kotlin.math.min

/**
 * Bounded, read-only ELF header/section/program-header/dynamic metadata reader.
 * It never follows links, runs code or claims a binary is safe. Section names
 * and string tables are capped so malformed files cannot exhaust memory.
 */
internal object BinaryElf {
    private const val MAX_SECTIONS = 96
    private const val MAX_PROGRAM_HEADERS = 64
    private const val MAX_NEEDED = 48
    private const val MAX_SYMBOLS = 64
    private const val MAX_NOTES = 32
    private const val MAX_VERSIONS = 64
    private const val MAX_NOTE_BYTES = 64 * 1024
    private const val MAX_STRING_TABLE = 256 * 1024

    private data class SectionInfo(
        val index: Int,
        val name: String,
        val type: Long,
        val flags: Long,
        val address: Long,
        val offset: Long,
        val size: Long,
        val link: Int,
        val entrySize: Long,
        val nameOffset: Int,
    ) {
        val executable: Boolean get() = flags and 0x4L != 0L
        val writable: Boolean get() = flags and 0x1L != 0L
        val allocated: Boolean get() = flags and 0x2L != 0L
    }

    private data class ProgramInfo(
        val type: Long,
        val flags: Long,
        val offset: Long,
        val vaddr: Long,
        val filesz: Long,
        val memsz: Long,
        val align: Long,
    ) {
        val executable: Boolean get() = flags and 0x1L != 0L
        val writable: Boolean get() = flags and 0x2L != 0L
        val readable: Boolean get() = flags and 0x4L != 0L
    }

    private fun readRange(file: File, offset: Long, length: Int): ByteArray? {
        if (offset < 0 || length < 0) return null
        val out = ByteArray(length)
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (offset > raf.length()) return null
                raf.seek(offset)
                var done = 0
                while (done < length) {
                    val n = raf.read(out, done, length - done)
                    if (n < 0) break
                    done += n
                }
                if (done < length) null else out
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xFF
    private fun u16(b: ByteArray, at: Int, big: Boolean): Int =
        if (big) (u8(b, at) shl 8) or u8(b, at + 1) else u8(b, at) or (u8(b, at + 1) shl 8)
    private fun u32(b: ByteArray, at: Int, big: Boolean): Long {
        var v = 0L
        if (big) for (i in 0 until 4) v = (v shl 8) or u8(b, at + i).toLong()
        else for (i in 3 downTo 0) v = (v shl 8) or u8(b, at + i).toLong()
        return v
    }
    private fun u64(b: ByteArray, at: Int, big: Boolean): BigInteger {
        var v = BigInteger.ZERO
        if (big) for (i in 0 until 8) v = v.shiftLeft(8).or(BigInteger.valueOf(u8(b, at + i).toLong()))
        else for (i in 7 downTo 0) v = v.shiftLeft(8).or(BigInteger.valueOf(u8(b, at + i).toLong()))
        return v
    }
    private fun u64Long(b: ByteArray, at: Int, big: Boolean): Long? {
        val v = u64(b, at, big)
        return if (v.bitLength() <= 63) v.toLong() else null
    }

    private fun hex(v: Long): String = "0x" + java.lang.Long.toUnsignedString(v, 16)
    private fun hex(v: BigInteger): String = "0x" + v.toString(16)

    private fun cString(bytes: ByteArray, offset: Int, max: Int = 256): String? {
        if (offset < 0 || offset >= bytes.size) return null
        val end = (offset until min(bytes.size, offset + max)).firstOrNull { bytes[it].toInt() == 0 } ?: min(bytes.size, offset + max)
        if (end <= offset) return null
        return String(bytes, offset, end - offset, StandardCharsets.UTF_8)
            .map { if (it.code in 0x20..0x7E || it.code >= 0x80) it else '?' }.joinToString("")
    }

    private fun stringFromFile(file: File, offset: Long, max: Int = 256): String? {
        if (offset < 0) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (offset >= raf.length()) return null
                raf.seek(offset)
                val bytes = ByteArray(max)
                var done = 0
                while (done < max) {
                    val b = raf.read()
                    if (b < 0 || b == 0) break
                    bytes[done++] = b.toByte()
                }
                if (done == 0) null else String(bytes, 0, done, StandardCharsets.UTF_8)
                    .map { if (it.code in 0x20..0x7E || it.code >= 0x80) it else '?' }.joinToString("")
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sectionEntropy(file: File, offset: Long, size: Long, sampleLimit: Int = 64 * 1024): Double? {
        if (offset < 0 || size <= 0) return null
        val sample = readRange(file, offset, min(size, sampleLimit.toLong()).toInt()) ?: return null
        if (sample.isEmpty()) return null
        val counts = IntArray(256)
        for (b in sample) counts[b.toInt() and 0xFF]++
        val total = sample.size.toDouble()
        var entropy = 0.0
        for (c in counts) if (c > 0) {
            val p = c / total
            entropy -= p * log2(p)
        }
        return kotlin.math.round(entropy * 10000.0) / 10000.0
    }

    private fun sectionTypeName(type: Long): String = when (type) {
        0L -> "NULL"; 1L -> "PROGBITS"; 2L -> "SYMTAB"; 3L -> "STRTAB"; 4L -> "RELA"; 5L -> "HASH"
        6L -> "DYNAMIC"; 7L -> "NOTE"; 8L -> "NOBITS"; 9L -> "REL"; 11L -> "DYNSYM"; 14L -> "INIT_ARRAY"
        15L -> "FINI_ARRAY"; 16L -> "PREINIT_ARRAY"; 0x6ffffff6L -> "GNU_HASH"; 0x6ffffffdL -> "VERDEF"
        0x6ffffffeL -> "VERNEED"; 0x6fffffffL -> "VERSYM"
        else -> "0x" + java.lang.Long.toUnsignedString(type, 16)
    }

    private fun noteTypeName(type: Long): String = when (type) {
        1L -> "GNU_ABI_TAG"; 2L -> "GNU_HWCAP"; 3L -> "GNU_BUILD_ID"; 4L -> "GNU_GOLD_VERSION"
        5L -> "GNU_PROPERTY_TYPE_0"; else -> "0x" + java.lang.Long.toUnsignedString(type, 16)
    }

    private fun hexBytes(bytes: ByteArray, start: Int, length: Int, limit: Int = 32): String {
        val sb = StringBuilder()
        val count = min(length, limit)
        for (i in 0 until count) {
            if (i > 0) sb.append(' ')
            sb.append("%02x".format(bytes[start + i].toInt() and 0xFF))
        }
        if (length > limit) sb.append(" …")
        return sb.toString()
    }

    private fun parseNotes(file: File, offset: Long, size: Long, fileSize: Long): JSONArray {
        val out = JSONArray()
        if (offset < 0 || size <= 0) return out
        val length = min(size, MAX_NOTE_BYTES.toLong()).toInt()
        val data = readRange(file, offset, length) ?: return out
        var at = 0
        while (at + 12 <= data.size && out.length() < MAX_NOTES) {
            val namesz = u32(data, at, false).toInt()
            val descsz = u32(data, at + 4, false).toInt()
            val type = u32(data, at + 8, false)
            if (namesz < 0 || descsz < 0 || namesz > 1024 || descsz > 4096) break
            val nameStart = at + 12
            val namePadded = ((namesz.toLong() + 3L) / 4L * 4L).toInt()
            val descStart = nameStart + namePadded
            val descPadded = ((descsz.toLong() + 3L) / 4L * 4L).toInt()
            val next = descStart + descPadded
            if (nameStart < 0 || descStart < nameStart || next <= at || next > data.size) break
            val nameEnd = (0 until namesz).firstOrNull { data[nameStart + it].toInt() == 0 } ?: namesz
            val name = String(data, nameStart, nameEnd, StandardCharsets.UTF_8)
                .map { if (it.code in 0x20..0x7E) it else '?' }.joinToString("")
            val desc = if (descsz in 1..data.size - descStart) hexBytes(data, descStart, descsz) else ""
            out.put(JSONObject()
                .put("name", name.take(64))
                .put("type", type)
                .put("typeName", noteTypeName(type))
                .put("desc", desc)
                .put("size", descsz))
            at = next
        }
        return out
    }

    private fun readStringTable(file: File, section: SectionInfo, fileSize: Long): ByteArray? {
        if (section.offset !in 0..fileSize || section.size <= 0) return null
        val length = min(section.size, MAX_STRING_TABLE.toLong()).toInt()
        if (length <= 0) return null
        return readRange(file, section.offset, length)
    }

    private fun programTypeName(type: Long): String = when (type) {
        0L -> "NULL"; 1L -> "LOAD"; 2L -> "DYNAMIC"; 3L -> "INTERP"; 4L -> "NOTE"; 5L -> "SHLIB"
        6L -> "PHDR"; 7L -> "TLS"; 0x6474e550L -> "GNU_EH_FRAME"; 0x6474e551L -> "GNU_STACK"
        0x6474e552L -> "GNU_RELRO"; else -> "0x" + java.lang.Long.toUnsignedString(type, 16)
    }

    private fun machineName(machine: Int): String = when (machine) {
        3 -> "x86"; 8 -> "MIPS"; 20 -> "PowerPC"; 40 -> "ARM"; 62 -> "x86-64"
        183 -> "AArch64"; 243 -> "RISC-V"; 258 -> "LoongArch"; else -> "0x%04X".format(machine)
    }

    private fun elfTypeName(type: Int): String = when (type) {
        1 -> "REL"; 2 -> "EXEC"; 3 -> "DYN"; 4 -> "CORE"; else -> "0x%04X".format(type)
    }

    private fun symbolTypeName(type: Int): String = when (type) {
        0 -> "NOTYPE"; 1 -> "OBJECT"; 2 -> "FUNC"; 3 -> "SECTION"; 4 -> "FILE"; 6 -> "TLS"; else -> type.toString()
    }

    private fun symbolBindName(bind: Int): String = when (bind) {
        0 -> "LOCAL"; 1 -> "GLOBAL"; 2 -> "WEAK"; else -> bind.toString()
    }

    fun inspect(file: File): JSONObject? {
        val fileSize = file.length()
        if (fileSize < 52) return null
        val ident = readRange(file, 0, min(64L, fileSize).toInt()) ?: return null
        if (ident.size < 52 || u8(ident, 0) != 0x7F || u8(ident, 1) != 'E'.code || u8(ident, 2) != 'L'.code || u8(ident, 3) != 'F'.code) return null
        val is64 = when (u8(ident, 4)) { 1 -> false; 2 -> true; else -> return null }
        val big = when (u8(ident, 5)) { 1 -> false; 2 -> true; else -> return null }
        val headerSize = if (is64) 64 else 52
        if (ident.size < headerSize) return null
        val type = u16(ident, 16, big)
        val machine = u16(ident, 18, big)
        val entry = if (is64) u64(ident, 24, big) else BigInteger.valueOf(u32(ident, 24, big))
        val phoff = if (is64) u64Long(ident, 32, big) ?: return null else u32(ident, 28, big)
        val shoff = if (is64) u64Long(ident, 40, big) ?: return null else u32(ident, 32, big)
        val phentsize = u16(ident, if (is64) 54 else 42, big)
        val phnum = u16(ident, if (is64) 56 else 44, big)
        val shentsize = u16(ident, if (is64) 58 else 46, big)
        val shnum = u16(ident, if (is64) 60 else 48, big)
        val shstrndx = u16(ident, if (is64) 62 else 50, big)

        val expectedSh = if (is64) 64 else 40
        val expectedPh = if (is64) 56 else 32
        val sectionCount = if (shnum > 0 && shentsize >= expectedSh) min(shnum, MAX_SECTIONS) else 0
        val sections = ArrayList<SectionInfo>(sectionCount)
        val sectionTable = if (sectionCount > 0 && shoff > 0 && shoff <= fileSize) {
            readRange(file, shoff, sectionCount * shentsize)
        } else null
        if (sectionTable != null) {
            for (i in 0 until sectionCount) {
                val at = i * shentsize
                val nameOffset = u32(sectionTable, at, big).toInt()
                val typeValue = u32(sectionTable, at + 4, big)
                val flags = if (is64) u64Long(sectionTable, at + 8, big) ?: 0L else u32(sectionTable, at + 8, big)
                val address = if (is64) u64Long(sectionTable, at + 16, big) ?: 0L else u32(sectionTable, at + 12, big)
                val offset = if (is64) u64Long(sectionTable, at + 24, big) ?: 0L else u32(sectionTable, at + 16, big)
                val size = if (is64) u64Long(sectionTable, at + 32, big) ?: 0L else u32(sectionTable, at + 20, big)
                val link = u32(sectionTable, at + if (is64) 40 else 24, big).toInt()
                val entrySize = if (is64) u64Long(sectionTable, at + 56, big) ?: 0L else u32(sectionTable, at + 36, big)
                sections += SectionInfo(i, "", typeValue, flags, address, offset, size, link, entrySize, nameOffset)
            }
        }
        val shstrSection = sections.getOrNull(shstrndx)
        val shstrBytes = shstrSection?.let { sec ->
            if (sec.offset in 0..fileSize && sec.size > 0) readRange(file, sec.offset, min(sec.size, MAX_STRING_TABLE.toLong()).toInt()) else null
        }
        val namedSections = sections.map { sec ->
            val name = shstrBytes?.let { cString(it, sec.nameOffset, 256) } ?: if (sec.index == 0) "" else "#${sec.index}"
            sec.copy(name = name)
        }

        val programCount = if (phnum > 0 && phentsize >= expectedPh) min(phnum, MAX_PROGRAM_HEADERS) else 0
        val programHeaders = ArrayList<ProgramInfo>(programCount)
        val programTable = if (programCount > 0 && phoff > 0 && phoff <= fileSize) {
            readRange(file, phoff, programCount * phentsize)
        } else null
        if (programTable != null) {
            for (i in 0 until programCount) {
                val at = i * phentsize
                if (is64) {
                    programHeaders += ProgramInfo(
                        u32(programTable, at, big),
                        u32(programTable, at + 4, big),
                        u64Long(programTable, at + 8, big) ?: 0L,
                        u64Long(programTable, at + 16, big) ?: 0L,
                        u64Long(programTable, at + 32, big) ?: 0L,
                        u64Long(programTable, at + 40, big) ?: 0L,
                        u64Long(programTable, at + 48, big) ?: 0L,
                    )
                } else {
                    programHeaders += ProgramInfo(
                        u32(programTable, at, big),
                        u32(programTable, at + 24, big),
                        u32(programTable, at + 4, big),
                        u32(programTable, at + 8, big),
                        u32(programTable, at + 16, big),
                        u32(programTable, at + 20, big),
                        u32(programTable, at + 28, big),
                    )
                }
            }
        }

        fun vaddrToOffset(vaddr: Long): Long? {
            for (p in programHeaders) {
                if (p.type == 1L && vaddr >= p.vaddr && vaddr < p.vaddr + p.filesz) {
                    return p.offset + (vaddr - p.vaddr)
                }
            }
            for (s in namedSections) {
                if (s.type != 8L && s.allocated && vaddr >= s.address && vaddr < s.address + s.size) {
                    return s.offset + (vaddr - s.address)
                }
            }
            return null
        }

        val versionNames = HashMap<Int, String>()
        val versionDefinitions = JSONArray()
        val versionRequirements = JSONArray()
        var versionedSymbols = 0

        fun readSectionBytes(sec: SectionInfo, limit: Int): ByteArray? {
            if (sec.offset !in 0..fileSize || sec.size <= 0) return null
            val length = min(sec.size, limit.toLong()).toInt()
            if (length <= 0) return null
            return readRange(file, sec.offset, length)
        }

        fun linkedStrings(sec: SectionInfo): ByteArray? {
            val linked = namedSections.getOrNull(sec.link) ?: return null
            return readStringTable(file, linked, fileSize)
        }

        namedSections.firstOrNull { it.type == 0x6ffffffdL }?.let { verdef ->
            val data = readSectionBytes(verdef, MAX_STRING_TABLE)
            val strings = linkedStrings(verdef)
            if (data != null && strings != null) {
                var at = 0
                var count = 0
                while (at + 20 <= data.size && count < MAX_VERSIONS) {
                    val ndx = u16(data, at + 4, big)
                    val auxCount = u16(data, at + 6, big)
                    val aux = u32(data, at + 12, big).toInt()
                    val next = u32(data, at + 16, big).toInt()
                    if (auxCount > 0 && aux >= 0 && aux <= data.size - at - 8) {
                        val name = cString(strings, u32(data, at + aux, big).toInt(), 256)
                        if (!name.isNullOrEmpty()) {
                            versionNames[ndx] = name
                            if (versionDefinitions.length() < MAX_VERSIONS &&
                                (0 until versionDefinitions.length()).none { versionDefinitions.optString(it) == name }) {
                                versionDefinitions.put(name)
                            }
                        }
                    }
                    count++
                    if (next <= 0) break
                    val nextAt = at + next
                    if (nextAt <= at) break
                    at = nextAt
                }
            }
        }
        namedSections.firstOrNull { it.type == 0x6ffffffeL }?.let { verneed ->
            val data = readSectionBytes(verneed, MAX_STRING_TABLE)
            val strings = linkedStrings(verneed)
            if (data != null && strings != null) {
                var at = 0
                var count = 0
                while (at + 16 <= data.size && count < MAX_VERSIONS) {
                    val auxCount = u16(data, at + 2, big)
                    val fileOff = u32(data, at + 4, big).toInt()
                    val aux = u32(data, at + 8, big).toInt()
                    val next = u32(data, at + 12, big).toInt()
                    val fileName = cString(strings, fileOff, 256).orEmpty()
                    val versions = JSONArray()
                    var auxAt = if (aux >= 0 && at + aux + 16 <= data.size) at + aux else -1
                    var auxSeen = 0
                    while (auxAt >= 0 && auxSeen < auxCount && auxSeen < MAX_VERSIONS && auxAt + 16 <= data.size) {
                        val other = u16(data, auxAt + 6, big) and 0x7FFF
                        val versionName = cString(strings, u32(data, auxAt + 8, big).toInt(), 256)
                        val auxNext = u32(data, auxAt + 12, big).toInt()
                        if (!versionName.isNullOrEmpty()) {
                            versionNames[other] = versionName
                            if (versions.length() < MAX_VERSIONS &&
                                (0 until versions.length()).none { versions.optString(it) == versionName }) {
                                versions.put(versionName)
                            }
                        }
                        auxSeen++
                        if (auxNext <= 0) break
                        val nextAux = auxAt + auxNext
                        if (nextAux <= auxAt) break
                        auxAt = nextAux
                    }
                    if (fileName.isNotEmpty() || versions.length() > 0) {
                        versionRequirements.put(JSONObject().put("file", fileName).put("versions", versions))
                    }
                    count++
                    if (next <= 0) break
                    val nextAt = at + next
                    if (nextAt <= at) break
                    at = nextAt
                }
            }
        }
        val versymSection = namedSections.firstOrNull { it.type == 0x6fffffffL }
        val versymBytes = versymSection?.let { readSectionBytes(it, MAX_SYMBOLS * 2 + 64) }

        val notes = JSONArray()
        fun appendNotes(parsed: JSONArray) {
            for (i in 0 until parsed.length()) {
                if (notes.length() >= MAX_NOTES) return
                notes.put(parsed.get(i))
            }
        }
        for (s in namedSections) {
            if (s.type == 7L && s.size > 0 && notes.length() < MAX_NOTES) {
                appendNotes(parseNotes(file, s.offset, s.size, fileSize))
            }
        }
        if (notes.length() == 0) {
            for (p in programHeaders) {
                if (p.type == 4L && p.filesz > 0 && notes.length() < MAX_NOTES) {
                    appendNotes(parseNotes(file, p.offset, p.filesz, fileSize))
                }
            }
        }
        var buildId: String? = null
        for (i in 0 until notes.length()) {
            val note = notes.getJSONObject(i)
            if (note.optString("name") == "GNU" && note.optLong("type") == 3L) {
                val desc = note.optString("desc")
                if (desc.isNotEmpty() && !desc.contains('…')) {
                    val raw = desc.replace(" ", "")
                    if (raw.isNotEmpty() && raw.length % 2 == 0) buildId = raw
                }
            }
        }

        val entryLong = if (entry.bitLength() <= 63) entry.toLong() else null
        val entryOffset = entryLong?.let { if (it == 0L) null else vaddrToOffset(it) }

        val interpreter = programHeaders.firstOrNull { it.type == 3L }?.let { p ->
            if (p.offset in 0..fileSize && p.filesz > 0) stringFromFile(file, p.offset, min(p.filesz, 256L).toInt()) else null
        }
        val dynamic = namedSections.firstOrNull { it.type == 6L }
        val strtab = dynamic?.let { namedSections.getOrNull(it.link) }
        val needed = JSONArray()
        var soname: String? = null
        var rpath: String? = null
        var runpath: String? = null
        if (dynamic != null && strtab != null && dynamic.offset in 0..fileSize && dynamic.size > 0) {
            val entrySize = if (is64) 16 else 8
            val count = min(dynamic.size / entrySize, 256L).toInt()
            val raw = readRange(file, dynamic.offset, count * entrySize)
            if (raw != null) {
                for (i in 0 until count) {
                    val at = i * entrySize
                    val tag = if (is64) u64Long(raw, at, big) ?: 0L else u32(raw, at, big)
                    if (tag == 0L) break
                    val value = if (is64) u64Long(raw, at + 8, big) ?: 0L else u32(raw, at + 4, big)
                    if (tag in setOf(1L, 14L, 15L, 29L) && value >= 0 && value < strtab.size) {
                        val strOffset = strtab.offset + value
                        val valueText = if (strtab.offset + strtab.size <= fileSize && strtab.size <= MAX_STRING_TABLE) {
                            readRange(file, strtab.offset, strtab.size.toInt())?.let { table ->
                                cString(table, value.toInt(), 512)
                            } ?: stringFromFile(file, strOffset, 512)
                        } else stringFromFile(file, strOffset, 512)
                        if (!valueText.isNullOrEmpty()) when (tag) {
                            1L -> if (needed.length() < MAX_NEEDED) needed.put(valueText.take(160))
                            14L -> soname = valueText.take(256)
                            15L -> rpath = valueText.take(1024)
                            29L -> runpath = valueText.take(1024)
                        }
                    }
                }
            }
        }

        val dynsymSection = namedSections.firstOrNull { it.type == 11L }
        val dynsymStr = dynsymSection?.let { namedSections.getOrNull(it.link) }
        val symbols = JSONArray()
        if (dynsymSection != null && dynsymStr != null && dynsymSection.offset in 0..fileSize && dynsymSection.size > 0) {
            val entrySize = if (is64) 24 else 16
            val effective = if (dynsymSection.entrySize.toInt() >= entrySize) dynsymSection.entrySize.toInt() else entrySize
            val count = min(dynsymSection.size / effective, MAX_SYMBOLS.toLong()).toInt()
            val raw = readRange(file, dynsymSection.offset, count * effective)
            val strBytes = if (dynsymStr.offset in 0..fileSize && dynsymStr.size > 0) {
                readRange(file, dynsymStr.offset, min(dynsymStr.size, MAX_STRING_TABLE.toLong()).toInt())
            } else null
            if (raw != null && strBytes != null) {
                for (i in 0 until count) {
                    val at = i * effective
                    val nameOffset = u32(raw, at, big).toInt()
                    val name = if (nameOffset > 0) cString(strBytes, nameOffset, 256) else null
                    if (name.isNullOrEmpty()) continue
                    val info = u8(raw, at + if (is64) 4 else 12)
                    val (value, size, shndx) = if (is64) {
                        Triple(u64(raw, at + 8, big), u64(raw, at + 16, big), u16(raw, at + 6, big))
                    } else {
                        Triple(BigInteger.valueOf(u32(raw, at + 4, big)), BigInteger.valueOf(u32(raw, at + 8, big)), u16(raw, at + 14, big))
                    }
                    val symbol = JSONObject()
                        .put("name", name.take(160))
                        .put("value", hex(value))
                        .put("size", size)
                        .put("type", symbolTypeName(info and 0xF))
                        .put("bind", symbolBindName(info ushr 4))
                        .put("defined", shndx != 0)
                        .put("index", shndx)
                    if (versymBytes != null && i * 2 + 1 < versymBytes.size) {
                        val rawVersion = u16(versymBytes, i * 2, big)
                        val versionIndex = rawVersion and 0x7FFF
                        if (versionIndex > 0) {
                            symbol.put("versionIndex", versionIndex)
                            if (versionIndex > 1) versionedSymbols++
                            versionNames[versionIndex]?.let { symbol.put("version", it) }
                            if (rawVersion and 0x8000 != 0) symbol.put("versionHidden", true)
                        }
                    }
                    symbols.put(symbol)
                }
            }
        }

        val sectionsJson = JSONArray()
        for (s in namedSections) {
            val item = JSONObject()
                .put("index", s.index)
                .put("name", s.name)
                .put("type", sectionTypeName(s.type))
                .put("address", hex(s.address))
                .put("offset", s.offset)
                .put("size", s.size)
                .put("executable", s.executable)
                .put("writable", s.writable)
                .put("allocated", s.allocated)
            if (s.type != 8L) sectionEntropy(file, s.offset, s.size)?.let { item.put("entropy", it) }
            sectionsJson.put(item)
        }
        val programsJson = JSONArray()
        for (p in programHeaders) {
            programsJson.put(JSONObject()
                .put("type", programTypeName(p.type))
                .put("offset", p.offset)
                .put("vaddr", hex(p.vaddr))
                .put("filesz", p.filesz)
                .put("memsz", p.memsz)
                .put("align", p.align)
                .put("executable", p.executable)
                .put("writable", p.writable)
                .put("readable", p.readable))
        }
        val out = JSONObject()
            .put("format", if (is64) "ELF64" else "ELF32")
            .put("endian", if (big) "big" else "little")
            .put("arch", machineName(machine))
            .put("machine", "0x%04X".format(machine))
            .put("type", elfTypeName(type))
            .put("entry", hex(entry))
            .put("entryOffset", entryOffset ?: JSONObject.NULL)
            .put("interpreter", interpreter ?: JSONObject.NULL)
            .put("needed", needed)
            .put("soname", soname ?: JSONObject.NULL)
            .put("rpath", rpath ?: JSONObject.NULL)
            .put("runpath", runpath ?: JSONObject.NULL)
            .put("sectionCount", shnum)
            .put("sectionsTruncated", shnum > MAX_SECTIONS)
            .put("sections", sectionsJson)
            .put("programCount", phnum)
            .put("programHeadersTruncated", phnum > MAX_PROGRAM_HEADERS)
            .put("programHeaders", programsJson)
            .put("symbolsTruncated", dynsymSection != null && dynsymSection.size > MAX_SYMBOLS * (if (is64) 24 else 16))
            .put("symbols", symbols)
            .put("buildId", buildId ?: JSONObject.NULL)
            .put("notes", notes)
            .put("versionDefinitions", versionDefinitions)
            .put("versionRequirements", versionRequirements)
            .put("versionedSymbols", versionedSymbols)
        return out
    }
}
