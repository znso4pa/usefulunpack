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
        15L -> "FINI_ARRAY"; 16L -> "PREINIT_ARRAY"; 0x6ffffff6L -> "GNU_HASH"; 0x6ffffffeL -> "VERNEED"
        else -> "0x" + java.lang.Long.toUnsignedString(type, 16)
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
                    symbols.put(JSONObject()
                        .put("name", name.take(160))
                        .put("value", hex(value))
                        .put("size", size)
                        .put("type", symbolTypeName(info and 0xF))
                        .put("bind", symbolBindName(info ushr 4))
                        .put("defined", shndx != 0)
                        .put("index", shndx))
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
        return out
    }
}
