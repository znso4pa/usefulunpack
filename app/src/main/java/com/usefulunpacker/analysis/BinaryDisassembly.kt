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
 * Bounded PE header inspection and a small x86/x64 instruction decoder.
 * This is a read-only reconnaissance aid, not a complete disassembler or a
 * control-flow/security verdict. Unknown instruction bytes are emitted as
 * `.byte` and always advance the cursor.
 */
internal object BinaryDisassembly {
    const val MAX_DISASM_BYTES = 4096
    const val MAX_INSTRUCTIONS = 128
    private const val MAX_SECTIONS = 96
    private const val PE_HEADER = 4096

    private data class Section(
        val name: String,
        val virtualAddress: Long,
        val virtualSize: Long,
        val rawPointer: Long,
        val rawSize: Long,
        val characteristics: Long,
    ) {
        val virtualExtent: Long get() = maxOf(virtualSize, rawSize)
        val executable: Boolean get() = characteristics and 0x20000000L != 0L
        val readable: Boolean get() = characteristics and 0x40000000L != 0L
        val writable: Boolean get() = characteristics and 0x80000000L != 0L
    }

    private data class DataDirectory(
        val index: Int,
        val name: String,
        val rva: Long,
        val size: Long,
    )

    private data class PeInfo(
        val machine: Int,
        val format: String,
        val is64: Boolean,
        val imageBase: BigInteger,
        val entryRva: Long,
        val entryOffset: Long?,
        val imageSize: Long,
        val headersSize: Long,
        val checksum: Long,
        val timeDateStamp: Long,
        val isDll: Boolean,
        val sections: List<Section>,
        val dataDirectories: List<DataDirectory>,
    ) {
        val arch: String? = when (machine) {
            0x14c -> "x86"
            0x8664 -> "x64"
            else -> null
        }
    }

    private val dataDirectoryNames = arrayOf(
        "Export Table", "Import Table", "Resource Table", "Exception Table",
        "Certificate Table", "Base Relocation Table", "Debug", "Architecture",
        "Global Ptr", "TLS Table", "Load Config Table", "Bound Import",
        "Import Address Table", "Delay Import Descriptor", "CLR Runtime Header", "Reserved",
    )

    private fun readRange(file: File, offset: Long, length: Int): ByteArray? {
        if (offset < 0 || length < 0) return null
        val out = ByteArray(length)
        try {
            RandomAccessFile(file, "r").use { raf ->
                val size = raf.length()
                if (offset > size) return null
                raf.seek(offset)
                var done = 0
                while (done < length) {
                    val n = raf.read(out, done, length - done)
                    if (n < 0) break
                    done += n
                }
                if (done < length) return null
            }
        } catch (_: Exception) {
            return null
        }
        return out
    }

    private fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xFF
    private fun u16(b: ByteArray, at: Int): Int = u8(b, at) or (u8(b, at + 1) shl 8)
    private fun u32(b: ByteArray, at: Int): Long = (u8(b, at).toLong()) or (u8(b, at + 1).toLong() shl 8) or
        (u8(b, at + 2).toLong() shl 16) or (u8(b, at + 3).toLong() shl 24)

    private fun u64(b: ByteArray, at: Int): BigInteger {
        var v = BigInteger.ZERO
        for (i in 7 downTo 0) v = v.shiftLeft(8).or(BigInteger.valueOf(u8(b, at + i).toLong()))
        return v
    }

    private fun hex(v: Long): String = "0x" + java.lang.Long.toUnsignedString(v, 16)
    private fun hex(v: BigInteger): String = "0x" + v.toString(16)

    private fun parsePe(file: File): PeInfo? {
        val size = file.length()
        if (size < 64) return null
        val dos = readRange(file, 0, 64) ?: return null
        if (u8(dos, 0) != 'M'.code || u8(dos, 1) != 'Z'.code) return null
        val peOffset = u32(dos, 0x3C)
        if (peOffset < 0 || peOffset > size - 24L) return null
        val coff = readRange(file, peOffset, 24) ?: return null
        if (u8(coff, 0) != 'P'.code || u8(coff, 1) != 'E'.code || u8(coff, 2) != 0 || u8(coff, 3) != 0) return null
        val machine = u16(coff, 4)
        val sectionCount = u16(coff, 6)
        val optionalSize = u16(coff, 20)
        val characteristics = u16(coff, 22)
        if (sectionCount !in 0..MAX_SECTIONS || optionalSize !in 96..4096) return null
        val sectionTable = peOffset + 24L + optionalSize
        if (sectionTable > size || sectionTable + sectionCount.toLong() * 40L > size) return null
        val optional = readRange(file, peOffset + 24, optionalSize) ?: return null
        val magic = u16(optional, 0)
        val is64 = when (magic) {
            0x10b -> false
            0x20b -> true
            else -> return null
        }
        val minOptional = if (is64) 112 else 96
        if (optionalSize < minOptional) return null
        val entryRva = u32(optional, 16)
        val imageBase = if (is64) u64(optional, 24) else BigInteger.valueOf(u32(optional, 28))
        val headersSize = u32(optional, 60)
        val imageSize = u32(optional, 56)
        val checksum = u32(optional, 64)
        val timeDateStamp = u32(coff, 8)
        val dirCountAt = if (is64) 108 else 92
        val dirStart = if (is64) 112 else 96
        val dataDirectories = ArrayList<DataDirectory>()

        val sections = ArrayList<Section>(sectionCount)
        val rawSections = readRange(file, sectionTable, sectionCount * 40) ?: return null
        for (i in 0 until sectionCount) {
            val at = i * 40
            val nameBytes = rawSections.copyOfRange(at, at + 8)
            val name = String(nameBytes, StandardCharsets.ISO_8859_1).substringBefore('\u0000')
                .map { if (it.code in 0x20..0x7E) it else '?' }.joinToString("")
            sections += Section(
                name = name,
                virtualSize = u32(rawSections, at + 8),
                virtualAddress = u32(rawSections, at + 12),
                rawSize = u32(rawSections, at + 16),
                rawPointer = u32(rawSections, at + 20),
                characteristics = u32(rawSections, at + 36),
            )
        }
        val declaredDirs = if (optionalSize >= dirCountAt + 4) u32(optional, dirCountAt).coerceAtMost(16).toInt() else 0
        val availableDirs = ((optionalSize - dirStart).coerceAtLeast(0)) / 8
        for (i in 0 until min(declaredDirs, availableDirs)) {
            val at = dirStart + i * 8
            val rva = u32(optional, at)
            val dirSize = u32(optional, at + 4)
            if (rva == 0L && dirSize == 0L) continue
            dataDirectories += DataDirectory(i, dataDirectoryNames.getOrElse(i) { "Directory $i" }, rva, dirSize)
        }
        val entryOffset = rvaToOffset(entryRva, headersSize, sections, size)
        return PeInfo(
            machine = machine, format = if (is64) "PE32+" else "PE32", is64 = is64,
            imageBase = imageBase, entryRva = entryRva, entryOffset = entryOffset,
            imageSize = imageSize, headersSize = headersSize, checksum = checksum,
            timeDateStamp = timeDateStamp,
            isDll = characteristics and 0x2000 != 0, sections = sections,
            dataDirectories = dataDirectories,
        )
    }

    private fun rvaToOffset(rva: Long, headersSize: Long, sections: List<Section>, fileSize: Long): Long? {
        if (rva < headersSize && rva < fileSize) return rva
        for (s in sections) {
            if (rva >= s.virtualAddress && rva < s.virtualAddress + s.virtualExtent) {
                val delta = rva - s.virtualAddress
                if (delta < s.rawSize && s.rawPointer + delta < fileSize) return s.rawPointer + delta
            }
        }
        return null
    }

    private fun offsetToRva(offset: Long, info: PeInfo): Long? {
        if (offset < info.headersSize) return offset
        for (s in info.sections) {
            if (offset >= s.rawPointer && offset < s.rawPointer + s.rawSize) {
                return s.virtualAddress + (offset - s.rawPointer)
            }
        }
        return null
    }

    private data class PeFile(val file: File, val info: PeInfo) {
        val fileSize: Long get() = file.length()
        fun offsetOf(rva: Long): Long? = rvaToOffset(rva, info.headersSize, info.sections, fileSize)
    }

    private fun readCString(file: File, offset: Long, max: Int = 256): String? {
        if (offset < 0) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (offset > raf.length()) return null
                raf.seek(offset)
                val bytes = ByteArray(max)
                var done = 0
                while (done < max) {
                    val b = raf.read()
                    if (b < 0 || b == 0) break
                    bytes[done++] = b.toByte()
                }
                val text = String(bytes, 0, done, StandardCharsets.UTF_8)
                    .map { if (it.code in 0x20..0x7E || it.code >= 0x80) it else '?' }.joinToString("")
                text.takeIf { it.isNotEmpty() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readUtf16ResourceString(file: File, offset: Long, maxChars: Int = 64): String? {
        val head = readRange(file, offset, 2) ?: return null
        val count = min(u16(head, 0), maxChars * 2) // UTF-16 code units in the length field
        val bytes = readRange(file, offset + 2, count * 2) ?: return null
        return String(bytes, StandardCharsets.UTF_16LE)
    }

    private fun sectionEntropy(file: File, section: Section, sampleLimit: Int = 64 * 1024): Double? {
        if (section.rawSize <= 0 || section.rawPointer < 0) return null
        val sample = readRange(file, section.rawPointer, min(section.rawSize, sampleLimit.toLong()).toInt()) ?: return null
        if (sample.isEmpty()) return null
        val counts = IntArray(256)
        for (b in sample) counts[b.toInt() and 0xFF]++
        val total = sample.size.toDouble()
        var entropy = 0.0
        for (c in counts) if (c > 0) {
            val p = c / total
            entropy -= p * log2(p)
        }
        return (kotlin.math.round(entropy * 10000.0) / 10000.0)
    }

    private fun parseImports(pe: PeFile): JSONArray {
        val out = JSONArray()
        val dir = pe.info.dataDirectories.firstOrNull { it.index == 1 } ?: return out
        val dirOffset = pe.offsetOf(dir.rva) ?: return out
        var total = 0
        for (i in 0 until 48) {
            val desc = readRange(pe.file, dirOffset + i * 20L, 20) ?: break
            val originalFirstThunk = u32(desc, 0)
            val nameRva = u32(desc, 12)
            val firstThunk = u32(desc, 16)
            if (originalFirstThunk == 0L && nameRva == 0L && firstThunk == 0L) break
            val dll = pe.offsetOf(nameRva)?.let { readCString(pe.file, it, 160) } ?: continue
            val functions = JSONArray()
            val thunkRva = if (originalFirstThunk != 0L) originalFirstThunk else firstThunk
            val thunkOffset = pe.offsetOf(thunkRva)
            if (thunkOffset != null) {
                val step = if (pe.info.is64) 8 else 4
                for (j in 0 until 512) {
                    if (total >= 512) break
                    val raw = readRange(pe.file, thunkOffset + j.toLong() * step, step) ?: break
                    val isZero = raw.all { it.toInt() == 0 }
                    if (isZero) break
                    if (step == 8) {
                        if (raw[7].toInt() and 0x80 != 0) {
                            val ordinal = u8(raw, 0) or (u8(raw, 1) shl 8)
                            functions.put(JSONObject().put("ordinal", ordinal))
                        } else {
                            val rva = u32(raw, 0)
                            val hintOffset = pe.offsetOf(rva)
                            val hint = hintOffset?.let { readRange(pe.file, it, 2)?.let { h -> u16(h, 0) } }
                            val name = hintOffset?.let { readCString(pe.file, it + 2, 256) }
                            if (name != null) functions.put(JSONObject().put("hint", hint ?: 0).put("name", name))
                            else functions.put(JSONObject().put("rva", hex(rva)))
                        }
                    } else {
                        val thunk = u32(raw, 0)
                        if (thunk and 0x80000000L != 0L) {
                            functions.put(JSONObject().put("ordinal", (thunk and 0xFFFF).toInt()))
                        } else {
                            val hintOffset = pe.offsetOf(thunk)
                            val hint = hintOffset?.let { readRange(pe.file, it, 2)?.let { h -> u16(h, 0) } }
                            val name = hintOffset?.let { readCString(pe.file, it + 2, 256) }
                            if (name != null) functions.put(JSONObject().put("hint", hint ?: 0).put("name", name))
                            else functions.put(JSONObject().put("rva", hex(thunk)))
                        }
                    }
                    total++
                }
            }
            out.put(JSONObject().put("dll", dll).put("functions", functions))
        }
        return out
    }

    private fun parseExports(pe: PeFile): JSONObject? {
        val dir = pe.info.dataDirectories.firstOrNull { it.index == 0 } ?: return null
        val offset = pe.offsetOf(dir.rva) ?: return null
        val header = readRange(pe.file, offset, 40) ?: return null
        val dllNameRva = u32(header, 12)
        val base = u32(header, 16)
        val numberOfFunctions = u32(header, 20)
        val numberOfNames = u32(header, 24)
        val functionsRva = u32(header, 28)
        val namesRva = u32(header, 32)
        val ordinalsRva = u32(header, 36)
        val dllName = pe.offsetOf(dllNameRva)?.let { readCString(pe.file, it, 160) } ?: ""
        val functions = JSONArray()
        val functionsOffset = pe.offsetOf(functionsRva)
        val namesOffset = pe.offsetOf(namesRva)
        val ordinalsOffset = pe.offsetOf(ordinalsRva)
        val limit = min(numberOfNames, 256L).toInt()
        if (functionsOffset != null && namesOffset != null && ordinalsOffset != null) {
            for (i in 0 until limit) {
                val namePtr = readRange(pe.file, namesOffset + i * 4L, 4) ?: break
                val ordinalPtr = readRange(pe.file, ordinalsOffset + i * 2L, 2) ?: break
                val nameRva = u32(namePtr, 0)
                val index = u16(ordinalPtr, 0).toInt()
                val funcPtr = readRange(pe.file, functionsOffset + index.toLong() * 4L, 4) ?: continue
                val functionRva = u32(funcPtr, 0)
                val functionOffset = pe.offsetOf(functionRva) ?: JSONObject.NULL
                val name = pe.offsetOf(nameRva)?.let { readCString(pe.file, it, 256) } ?: ""
                functions.put(JSONObject()
                    .put("name", name)
                    .put("ordinal", base + index)
                    .put("rva", hex(functionRva))
                    .put("offset", functionOffset))
            }
        }
        return JSONObject()
            .put("dllName", dllName)
            .put("base", base)
            .put("numberOfFunctions", numberOfFunctions)
            .put("numberOfNames", numberOfNames)
            .put("truncated", numberOfNames > limit)
            .put("functions", functions)
    }

    private fun parseResources(pe: PeFile): JSONObject? {
        val dir = pe.info.dataDirectories.firstOrNull { it.index == 2 } ?: return null
        val offset = pe.offsetOf(dir.rva) ?: return null
        val root = readRange(pe.file, offset, 16) ?: return null
        val named = u16(root, 12)
        val ids = u16(root, 14)
        val total = named + ids
        val types = JSONArray()
        val limit = min(total, 32)
        for (i in 0 until limit) {
            val entry = readRange(pe.file, offset + 16L + i * 8L, 8) ?: break
            val nameOrId = u32(entry, 0)
            if (nameOrId and 0x80000000L != 0L) {
                val nameOffset = pe.offsetOf(dir.rva + (nameOrId and 0x7FFFFFFFL))
                val name = nameOffset?.let { readUtf16ResourceString(pe.file, it) }
                if (name != null) types.put(JSONObject().put("name", name))
            } else {
                types.put(JSONObject().put("id", nameOrId))
            }
        }
        return JSONObject()
            .put("entryCount", total)
            .put("truncated", total > limit)
            .put("types", types)
    }

    private fun peJson(info: PeInfo, file: File? = null): JSONObject {
        val pe = file?.let { PeFile(it, info) }
        val sections = JSONArray()
        for (s in info.sections) {
            val sectionJson = JSONObject()
                .put("name", s.name)
                .put("virtualAddress", hex(s.virtualAddress))
                .put("virtualSize", s.virtualSize)
                .put("rawPointer", s.rawPointer)
                .put("rawSize", s.rawSize)
                .put("executable", s.executable)
                .put("readable", s.readable)
                .put("writable", s.writable)
            file?.let { sectionEntropy(it, s)?.let { entropy -> sectionJson.put("entropy", entropy) } }
            sections.put(sectionJson)
        }
        val directories = JSONArray()
        for (d in info.dataDirectories) {
            directories.put(JSONObject()
                .put("index", d.index)
                .put("name", d.name)
                .put("rva", hex(d.rva))
                .put("size", d.size))
        }
        val out = JSONObject()
            .put("format", info.format)
            .put("arch", info.arch ?: "unknown")
            .put("machine", "0x%04X".format(info.machine))
            .put("dll", info.isDll)
            .put("imageBase", hex(info.imageBase))
            .put("entryRva", hex(info.entryRva))
            .put("entryOffset", info.entryOffset ?: JSONObject.NULL)
            .put("entrySection", info.sections.firstOrNull {
                info.entryRva >= it.virtualAddress && info.entryRva < it.virtualAddress + it.virtualExtent
            }?.name ?: JSONObject.NULL)
            .put("imageSize", info.imageSize)
            .put("headersSize", info.headersSize)
            .put("checksum", hex(info.checksum))
            .put("timeDateStamp", info.timeDateStamp)
            .put("sections", sections)
            .put("dataDirectories", directories)
        if (pe != null) {
            val fileSize = file.length()
            val rawEnd = info.sections.filter { it.rawSize > 0 }.maxOfOrNull { it.rawPointer + it.rawSize } ?: info.headersSize
            val overlayStart = maxOf(info.headersSize, rawEnd)
            val overlay = if (overlayStart < fileSize) JSONObject().put("offset", overlayStart).put("size", fileSize - overlayStart) else null
            out.put("overlay", overlay ?: JSONObject.NULL)
            out.put("imports", parseImports(pe))
            out.put("exports", parseExports(pe) ?: JSONObject.NULL)
            out.put("resources", parseResources(pe) ?: JSONObject.NULL)
        }
        return out
    }

    fun inspect(file: File): JSONObject? = parsePe(file)?.let { peJson(it, file) }

    private enum class PrefixKind { NONE, REP, REPNE, LOCK }

    private data class PrefixState(
        val opSize: Int,
        val addrSize: Int,
        val rex: Int,
        val hasRex: Boolean,
        val rep: String,
        val segment: String?,
        val length: Int,
    )

    private data class ModRm(
        val regField: Int,
        val rm: String,
        val rmIsRegister: Boolean,
        val length: Int,
    )

    private data class Decoded(val length: Int, val text: String, val target: BigInteger? = null)

    private val regs8NoRex = arrayOf("al", "cl", "dl", "bl", "ah", "ch", "dh", "bh")
    private val regs8 = arrayOf("al", "cl", "dl", "bl", "spl", "bpl", "sil", "dil",
        "r8b", "r9b", "r10b", "r11b", "r12b", "r13b", "r14b", "r15b")
    private val regs16 = arrayOf("ax", "cx", "dx", "bx", "sp", "bp", "si", "di",
        "r8w", "r9w", "r10w", "r11w", "r12w", "r13w", "r14w", "r15w")
    private val regs32 = arrayOf("eax", "ecx", "edx", "ebx", "esp", "ebp", "esi", "edi",
        "r8d", "r9d", "r10d", "r11d", "r12d", "r13d", "r14d", "r15d")
    private val regs64 = arrayOf("rax", "rcx", "rdx", "rbx", "rsp", "rbp", "rsi", "rdi",
        "r8", "r9", "r10", "r11", "r12", "r13", "r14", "r15")
    private val alu = arrayOf("add", "or", "adc", "sbb", "and", "sub", "xor", "cmp")
    private val shifts = arrayOf("rol", "ror", "rcl", "rcr", "shl", "shr", "sal", "sar")
    private val jcc = arrayOf("jo", "jno", "jb", "jae", "je", "jne", "jbe", "ja",
        "js", "jns", "jp", "jnp", "jl", "jge", "jle", "jg")
    private val cmovcc = Array(16) { "cmov" + jcc[it].removePrefix("j") }
    private val setcc = Array(16) { "set" + jcc[it].removePrefix("j") }

    private fun regName(code: Int, size: Int, rexBit: Int, hasRex: Boolean): String {
        val index = code or rexBit
        return when (size) {
            1 -> if (!hasRex && index in 4..7) regs8NoRex[index] else regs8[index]
            2 -> regs16[index]
            4 -> regs32[index]
            8 -> regs64[index]
            else -> regs32[index]
        }
    }

    private fun ptrName(size: Int): String = when (size) {
        1 -> "byte ptr "
        2 -> "word ptr "
        8 -> "qword ptr "
        else -> "dword ptr "
    }

    private fun readImm(b: ByteArray, at: Int, size: Int): Long? {
        if (at < 0 || at + size > b.size || size > 8) return null
        var v = 0L
        for (i in 0 until size) v = v or ((b[at + i].toLong() and 0xFF) shl (8 * i))
        return v
    }

    private fun decodeOne(
        b: ByteArray, start: Int, arch64: Boolean, address: BigInteger,
    ): Decoded? {
        var p = start
        var opSize = 4
        var addrSize = if (arch64) 8 else 4
        var hasRex = false
        var rex = 0
        var rep = ""
        var segment: String? = null
        var prefixes = 0
        val limit = min(b.size, start + 15)
        while (p < limit) {
            val x = u8(b, p)
            when {
                x == 0x66 -> { opSize = if (opSize == 2) 4 else 2; p++ }
                x == 0x67 -> { addrSize = if (addrSize == 8) 4 else if (addrSize == 4) 2 else 4; p++ }
                x == 0xF2 -> { rep = "repne "; p++ }
                x == 0xF3 -> { rep = "repe "; p++ }
                x == 0xF0 -> { rep = "lock "; p++ }
                x == 0x26 || x == 0x2E || x == 0x36 || x == 0x3E -> {
                    segment = when (x) { 0x26 -> "es:"; 0x2E -> "cs:"; 0x36 -> "ss:"; else -> "ds:" }; p++
                }
                x == 0x64 || x == 0x65 -> { segment = if (x == 0x64) "fs:" else "gs:"; p++ }
                arch64 && x in 0x40..0x4F -> { rex = x; hasRex = true; if (x and 8 != 0) opSize = 8; p++ }
                else -> break
            }
            prefixes++
            if (prefixes > 4) return null
        }
        if (p >= b.size) return null
        val opAt = p
        val prefixLen = opAt - start
        val op = u8(b, p++)

        fun reg(code: Int, size: Int, field: Int = 0): String {
            val rexBit = when (field) {
                1 -> if (rex and 4 != 0) 8 else 0 // REX.R
                2 -> if (rex and 2 != 0) 8 else 0 // REX.X
                else -> if (rex and 1 != 0) 8 else 0 // REX.B
            }
            return regName(code, size, rexBit, hasRex)
        }

        fun modrm(size: Int, at: Int, allowMemory: Boolean = true): ModRm? {
            if (at >= b.size) return null
            val modrm = u8(b, at)
            val mod = modrm ushr 6
            val regField = (modrm ushr 3) and 7
            val rmCode = modrm and 7
            var i = at + 1
            val regText = reg(regField, size, 1)
            if (mod == 3) {
                return ModRm(regField, reg(rmCode, size), true, i - at)
            }
            if (!allowMemory) return null
            val baseBit = if (hasRex && rex and 1 != 0) 1 else 0
            val addrRegSize = if (addrSize == 8) 8 else 4
            var text: String
            if (rmCode == 4) {
                if (i >= b.size) return null
                val sib = u8(b, i++); val scale = 1 shl (sib ushr 6)
                val indexCode = (sib ushr 3) and 7
                val baseCode = sib and 7
                val index = if (indexCode == 4 && !(hasRex && rex and 2 != 0)) "" else reg(indexCode, addrRegSize, 2)
                val base = if (baseCode == 5 && mod == 0) null else reg(baseCode, addrRegSize)
                var disp = 0L
                if (baseCode == 5 && mod == 0) { val d = readImm(b, i, 4) ?: return null; i += 4; disp = d.toInt().toLong() }
                else if (mod == 1) { val d = readImm(b, i, 1) ?: return null; i += 1; disp = d.toByte().toLong() }
                else if (mod == 2) { val d = readImm(b, i, 4) ?: return null; i += 4; disp = d.toInt().toLong() }
                val parts = ArrayList<String>()
                if (base != null) parts += base
                if (index.isNotEmpty()) parts += "$index*$scale"
                text = parts.joinToString(" + ")
                if (parts.isEmpty()) text = disp.toString()
                else if (disp > 0) text += " + 0x${disp.toString(16)}"
                else if (disp < 0) text += " - 0x${(-disp).toString(16)}"
                text = (segment ?: "") + "[$text]"
            } else {
                var disp = 0L
                if (mod == 0 && rmCode == 5) {
                    val d = readImm(b, i, 4) ?: return null; i += 4
                    val dispLong = d.toInt().toLong()
                    text = if (arch64) "${segment ?: ""}[rip${if (dispLong != 0L) (if (dispLong > 0) " + 0x${dispLong.toString(16)}" else " - 0x${(-dispLong).toString(16)}") else ""}]"
                    else "${segment ?: ""}[0x${java.lang.Long.toUnsignedString(dispLong, 16)}]"
                } else {
                    val base = reg(rmCode, addrRegSize, 0)
                    if (mod == 1) { val d = readImm(b, i, 1) ?: return null; i += 1; disp = d.toByte().toLong() }
                    else if (mod == 2) { val d = readImm(b, i, 4) ?: return null; i += 4; disp = d.toInt().toLong() }
                    text = (segment ?: "") + "[$base${if (disp > 0) " + 0x${disp.toString(16)}" else if (disp < 0) " - 0x${(-disp).toString(16)}" else ""}]"
                }
            }
            return ModRm(regField, ptrName(size) + text, false, i - at)
        }

        fun relTargetValue(len: Int, rel: Long): BigInteger =
            address.add(BigInteger.valueOf((prefixLen + len + rel)))

        fun relTarget(len: Int, rel: Long): String = hex(relTargetValue(len, rel))

        fun finish(len: Int, text: String, target: BigInteger? = null): Decoded? {
            val total = prefixLen + len
            if (start + total > b.size || total > 15) return null
            return Decoded(total, text, target)
        }

        // Simple fixed encodings first.
        when (op) {
            0x90 -> return finish(1, if (rep == "repe ") "pause" else "${rep}nop")
            0xC3 -> return finish(1, "${rep}ret")
            0xC2 -> {
                val imm = readImm(b, p, 2) ?: return null
                return finish(1 + 2, "ret 0x${imm.toString(16)}")
            }
            0xCB -> return finish(1, "retf")
            0xCC -> return finish(1, "int3")
            0xCD -> { val imm = readImm(b, p, 1) ?: return null; return finish(2, "int 0x${imm.toString(16)}") }
            0xF4 -> return finish(1, "hlt")
            0xC9 -> return finish(1, "leave")
            0x9C -> return finish(1, when { opSize == 2 -> "pushfw"; arch64 -> "pushfq"; else -> "pushfd" })
            0x9D -> return finish(1, when { opSize == 2 -> "popfw"; arch64 -> "popfq"; else -> "popfd" })
            0x9E -> return finish(1, "sahf")
            0x9F -> return finish(1, "lahf")
            0xF8 -> return finish(1, "clc")
            0xF9 -> return finish(1, "stc")
            0xFC -> return finish(1, "cld")
            0xFD -> return finish(1, "std")
            0xFA -> return finish(1, "cli")
            0xFB -> return finish(1, "sti")
            0x98 -> return finish(1, when { arch64 && opSize == 8 -> "cdqe"; opSize == 2 -> "cbw"; else -> "cwde" })
            0x99 -> return finish(1, when { arch64 && opSize == 8 -> "cqo"; opSize == 2 -> "cwd"; else -> "cdq" })
            in 0x50..0x57 -> {
                val sz = when { opSize == 2 -> 2; arch64 || opSize == 8 -> 8; else -> 4 }
                return finish(1, "push ${reg(op - 0x50, sz)}")
            }
            in 0x58..0x5F -> {
                val sz = when { opSize == 2 -> 2; arch64 || opSize == 8 -> 8; else -> 4 }
                return finish(1, "pop ${reg(op - 0x58, sz)}")
            }
            in 0x40..0x4F -> if (!arch64) {
                val sz = if (opSize == 2) 2 else 4
                return finish(1, "${if (op < 0x48) "inc" else "dec"} ${reg(op and 7, sz)}")
            }
            0x68 -> {
                val sz = if (opSize == 2) 2 else 4
                val imm = readImm(b, p, sz) ?: return null
                return finish(1 + sz, "push 0x${java.lang.Long.toUnsignedString(imm, 16)}")
            }
            0x6A -> {
                val imm = readImm(b, p, 1) ?: return null
                val signed = imm.toByte()
                val shown = if (signed < 0) "-0x${(-signed.toLong()).toString(16)}" else "0x${signed.toString(16)}"
                return finish(2, "push $shown")
            }
            in 0x70..0x7F -> {
                val rel = readImm(b, p, 1) ?: return null
                val len = 2
                val target = relTargetValue(len, rel.toByte().toLong())
                return finish(len, "${jcc[op - 0x70]} ${hex(target)}", target)
            }
            0xE8 -> {
                val rel = readImm(b, p, 4) ?: return null
                val len = 5
                val target = relTargetValue(len, rel.toInt().toLong())
                return finish(len, "${rep}call ${hex(target)}", target)
            }
            0xE9 -> {
                val rel = readImm(b, p, 4) ?: return null
                val len = 5
                val target = relTargetValue(len, rel.toInt().toLong())
                return finish(len, "${rep}jmp ${hex(target)}", target)
            }
            0xEB -> {
                val rel = readImm(b, p, 1) ?: return null
                val len = 2
                val target = relTargetValue(len, rel.toByte().toLong())
                return finish(len, "jmp ${hex(target)}", target)
            }
            0xE0, 0xE1, 0xE2, 0xE3 -> {
                val rel = readImm(b, p, 1) ?: return null
                val name = when (op) { 0xE0 -> "loopne"; 0xE1 -> "loope"; 0xE2 -> "loop"; else -> if (arch64) "jrcxz" else "jecxz" }
                val len = 2
                val target = relTargetValue(len, rel.toByte().toLong())
                return finish(len, "$name ${hex(target)}", target)
            }
            in 0x91..0x97 -> {
                val r = reg(op - 0x90, opSize)
                return finish(1, "xchg ${reg(0, opSize)}, $r")
            }
            in 0xB0..0xB7 -> {
                val imm = readImm(b, p, 1) ?: return null
                return finish(2, "mov ${reg(op - 0xB0, 1)}, 0x${imm.toString(16)}")
            }
            in 0xB8..0xBF -> {
                val sz = if (opSize == 8 && arch64) 8 else if (opSize == 2) 2 else 4
                val imm = readImm(b, p, sz) ?: return null
                return finish(1 + sz, "mov ${reg(op - 0xB8, sz)}, 0x${java.lang.Long.toUnsignedString(imm, 16)}")
            }
            0xA8, 0xA9 -> {
                val sz = if (op == 0xA8) 1 else if (opSize == 2) 2 else if (opSize == 8) 8 else 4
                val imm = readImm(b, p, sz) ?: return null
                return finish(1 + sz, "test ${reg(0, sz)}, 0x${java.lang.Long.toUnsignedString(imm, 16)}")
            }
            0xA4, 0xA5, 0xAA, 0xAB, 0xAC, 0xAD, 0xAE, 0xAF -> {
                val name = when (op) { 0xA4 -> "movsb"; 0xA5 -> "movs"; 0xAA -> "stosb"; 0xAB -> "stos"; 0xAC -> "lodsb"; 0xAD -> "lods"; 0xAE -> "scasb"; else -> "scas" }
                val suffix = if (op == 0xA4 || op == 0xAA || op == 0xAC || op == 0xAE) "" else when (opSize) { 2 -> "w"; 8 -> "q"; else -> "d" }
                return finish(1, rep + name + suffix)
            }
        }

        // Two-byte opcodes.
        if (op == 0x0F) {
            if (p >= b.size) return null
            val op2 = u8(b, p++)
            when (op2) {
                0x05 -> return finish(2, "syscall")
                0x0B -> return finish(2, "ud2")
                0x31 -> return finish(2, "rdtsc")
                0xA2 -> return finish(2, "cpuid")
                in 0x80..0x8F -> {
                    val rel = readImm(b, p, 4) ?: return null
                    val len = 6
                    val target = relTargetValue(len, rel.toInt().toLong())
                    return finish(len, "${jcc[op2 - 0x80]} ${hex(target)}", target)
                }
                0x1F -> {
                    val m = modrm(opSize, p) ?: return null
                    return finish(m.length + 2, "nop ${m.rm}")
                }
                0xB6, 0xB7, 0xBE, 0xBF -> {
                    val srcSize = if (op2 == 0xB6 || op2 == 0xBE) 1 else 2
                    val m = modrm(srcSize, p) ?: return null
                    val name = if (op2 == 0xB6 || op2 == 0xB7) "movzx" else "movsx"
                    val dst = reg(m.regField, opSize, 1)
                    return finish(2 + m.length, "$name $dst, ${m.rm}")
                }
                0xAF -> {
                    val m = modrm(opSize, p) ?: return null
                    return finish(2 + m.length, "imul ${reg(m.regField, opSize, 1)}, ${m.rm}")
                }
                in 0x40..0x4F -> {
                    val m = modrm(opSize, p) ?: return null
                    return finish(2 + m.length, "${cmovcc[op2 - 0x40]} ${reg(m.regField, opSize, 1)}, ${m.rm}")
                }
                in 0x90..0x9F -> {
                    val m = modrm(1, p) ?: return null
                    return finish(2 + m.length, "${setcc[op2 - 0x90]} ${m.rm}")
                }
                in 0xC8..0xCF -> {
                    val sz = if (opSize == 8) 8 else 4
                    return finish(2, "bswap ${reg(op2 - 0xC8, sz)}")
                }
                else -> return null
            }
        }

        // Group and ModRM forms.
        when (op) {
            0x88, 0x89, 0x8A, 0x8B -> {
                val size = if (op == 0x88 || op == 0x8A) 1 else opSize
                val m = modrm(size, p) ?: return null
                val regOp = reg(m.regField, size, 1)
                val text = if (op == 0x88 || op == 0x89) "${rep}mov ${m.rm}, $regOp" else "${rep}mov $regOp, ${m.rm}"
                return finish(1 + m.length, text)
            }
            0x8D -> {
                val m = modrm(opSize, p) ?: return null
                if (m.rmIsRegister) return null
                return finish(1 + m.length, "lea ${reg(m.regField, opSize, 1)}, ${m.rm.removePrefix(ptrName(opSize))}")
            }
            0x84, 0x85 -> {
                val size = if (op == 0x84) 1 else opSize
                val m = modrm(size, p) ?: return null
                return finish(1 + m.length, "test ${m.rm}, ${reg(m.regField, size, 1)}")
            }
            0x86, 0x87 -> {
                val size = if (op == 0x86) 1 else opSize
                val m = modrm(size, p) ?: return null
                return finish(1 + m.length, "xchg ${m.rm}, ${reg(m.regField, size, 1)}")
            }
            0xC6, 0xC7 -> {
                val size = if (op == 0xC6) 1 else opSize
                val m = modrm(size, p) ?: return null
                if (m.regField != 0) return null
                val immSize = if (size == 2) 2 else if (size == 1) 1 else 4
                val imm = readImm(b, p + m.length, immSize) ?: return null
                return finish(1 + m.length + immSize, "mov ${m.rm}, 0x${java.lang.Long.toUnsignedString(imm, 16)}")
            }
            0x80, 0x82, 0x81, 0x83 -> {
                val size = if (op == 0x80 || op == 0x82) 1 else if (arch64 && hasRex && rex and 8 != 0) 8 else opSize
                val m = modrm(size, p) ?: return null
                val immSize = if (op == 0x81) (if (size == 2) 2 else if (size == 8) 4 else 4) else 1
                val imm = readImm(b, p + m.length, immSize) ?: return null
                val name = alu[m.regField]
                val signedByte = imm.toByte()
                val immText = if (op == 0x83) {
                    if (signedByte < 0) "-0x${(-signedByte.toLong()).toString(16)}" else "0x${signedByte.toString(16)}"
                } else "0x${java.lang.Long.toUnsignedString(imm, 16)}"
                return finish(1 + m.length + immSize, "$name ${m.rm}, $immText")
            }
            0x69, 0x6B -> {
                val m = modrm(opSize, p) ?: return null
                val immSize = if (op == 0x6B) 1 else if (opSize == 2) 2 else 4
                val imm = readImm(b, p + m.length, immSize) ?: return null
                return finish(1 + m.length + immSize, "imul ${reg(m.regField, opSize, 1)}, ${m.rm}, 0x${java.lang.Long.toUnsignedString(imm, 16)}")
            }
            0xF6, 0xF7 -> {
                val size = if (op == 0xF6) 1 else opSize
                val m = modrm(size, p) ?: return null
                val name = when (m.regField) { 0, 1 -> "test"; 2 -> "not"; 3 -> "neg"; 4 -> "mul"; 5 -> "imul"; 6 -> "div"; else -> "idiv" }
                if (m.regField == 0 || m.regField == 1) {
                    val immSize = if (size == 2) 2 else if (size == 1) 1 else 4
                    val imm = readImm(b, p + m.length, immSize) ?: return null
                    return finish(1 + m.length + immSize, "test ${m.rm}, 0x${java.lang.Long.toUnsignedString(imm, 16)}")
                }
                return finish(1 + m.length, "$name ${m.rm}")
            }
            0xFE, 0xFF -> {
                val size = if (op == 0xFE) 1 else if (arch64 && opSize != 2) 8 else if (opSize == 2) 2 else 4
                val m = modrm(if (op == 0xFE) 1 else size, p) ?: return null
                return when (m.regField) {
                    0 -> finish(1 + m.length, "inc ${m.rm}")
                    1 -> finish(1 + m.length, "dec ${m.rm}")
                    2 -> finish(1 + m.length, "call ${m.rm}")
                    4 -> finish(1 + m.length, "jmp ${m.rm}")
                    6 -> finish(1 + m.length, "push ${m.rm}")
                    else -> null
                }
            }
            0xD0, 0xD1, 0xD2, 0xD3, 0xC0, 0xC1 -> {
                val byCl = op == 0xD2 || op == 0xD3
                val one = op == 0xD0 || op == 0xD1
                val size = if (op == 0xD0 || op == 0xD2 || op == 0xC0) 1 else if (arch64 && hasRex && rex and 8 != 0) 8 else opSize
                val m = modrm(size, p) ?: return null
                val name = shifts[m.regField]
                return if (op == 0xC0 || op == 0xC1) {
                    val imm = readImm(b, p + m.length, 1) ?: return null
                    finish(1 + m.length + 1, "$name ${m.rm}, 0x${imm.toString(16)}")
                } else finish(1 + m.length, "$name ${m.rm}, ${if (byCl) "cl" else "1"}")
            }
            0x8F -> {
                val sz = when { opSize == 2 -> 2; arch64 || opSize == 8 -> 8; else -> 4 }
                val m = modrm(sz, p) ?: return null
                if (m.regField != 0) return null
                return finish(1 + m.length, "pop ${m.rm}")
            }
            0x63 -> {
                if (!arch64) return null
                val m = modrm(4, p) ?: return null
                return finish(1 + m.length, "movsxd ${reg(m.regField, 8, 1)}, ${m.rm}")
            }
        }

        // ALU 0x00..0x3D (low 3 bits select the operation form).
        if (op <= 0x3D && (op and 7) <= 5) {
            val name = alu[(op ushr 3) and 7]
            return when (op and 7) {
                0, 1 -> {
                    val size = if (op and 1 == 0) 1 else opSize
                    val m = modrm(size, p) ?: return null
                    finish(1 + m.length, "$name ${m.rm}, ${reg(m.regField, size, 1)}")
                }
                2, 3 -> {
                    val size = if (op and 1 == 0) 1 else opSize
                    val m = modrm(size, p) ?: return null
                    finish(1 + m.length, "$name ${reg(m.regField, size, 1)}, ${m.rm}")
                }
                4, 5 -> {
                    val size = if (op == 0x04 || op == 0x0C || op == 0x14 || op == 0x1C || op == 0x24 || op == 0x2C || op == 0x34 || op == 0x3C) 1 else if (opSize == 2) 2 else 4
                    val imm = readImm(b, p, size) ?: return null
                    finish(1 + size, "$name ${reg(0, size)}, 0x${java.lang.Long.toUnsignedString(imm, 16)}")
                }
                else -> null
            }
        }
        return null
    }


    private fun decode(
        bytes: ByteArray,
        arch64: Boolean,
        fileOffset: Long,
        startAddress: BigInteger,
        maxInstructions: Int,
        pe: PeInfo?,
        fileSize: Long,
    ): JSONArray {
        val out = JSONArray()
        var pos = 0
        var count = 0
        while (pos < bytes.size && count < maxInstructions) {
            val address = startAddress.add(BigInteger.valueOf(pos.toLong()))
            val d = try { decodeOne(bytes, pos, arch64, address) } catch (_: Exception) { null }
            val len = d?.length?.takeIf { it in 1..15 && pos + it <= bytes.size } ?: 1
            val text = d?.text ?: ".byte 0x%02X".format(u8(bytes, pos))
            val raw = bytes.copyOfRange(pos, pos + len).joinToString("") { "%02X".format(it.toInt() and 0xFF) }
            val row = JSONObject()
                .put("offset", fileOffset + pos)
                .put("address", hex(address))
                .put("length", len)
                .put("bytes", raw)
                .put("text", text)
            d?.target?.let { target ->
                row.put("targetAddress", hex(target))
                val mapped: Long? = if (pe != null) {
                    if (target >= pe.imageBase) {
                        val rva = target.subtract(pe.imageBase)
                        if (rva.bitLength() <= 62) rvaToOffset(rva.toLong(), pe.headersSize, pe.sections, fileSize) else null
                    } else null
                } else if (target.signum() >= 0 && target.bitLength() <= 62) {
                    target.toLong().takeIf { it <= fileSize }
                } else null
                row.put("targetOffset", mapped ?: JSONObject.NULL)
            }
            out.put(row)
            pos += len
            count++
        }
        return out
    }

    fun formatText(report: JSONObject): String {
        val sb = StringBuilder()
        report.optJSONObject("pe")?.let { pe ->
            sb.append("PE ").append(pe.optString("format")).append(" ").append(pe.optString("arch"))
            sb.append("  imageBase=").append(pe.optString("imageBase"))
            sb.append("  entry=").append(pe.optString("entryRva"))
            val entryOffset = pe.opt("entryOffset")
            if (entryOffset != null && entryOffset != JSONObject.NULL) sb.append(" (file ").append(entryOffset).append(")")
            sb.append('\n')
        }
        sb.append("arch=").append(report.optString("arch", "?"))
        sb.append("  address=").append(report.optString("address", "?"))
        sb.append("  length=").append(report.optInt("length"))
        if (report.optBoolean("truncated")) sb.append("  truncated=true")
        sb.append('\n')
        sb.append("ADDRESS".padEnd(20)).append("BYTES".padEnd(32)).append("INSTRUCTION\n")
        val ins = report.optJSONArray("instructions") ?: JSONArray()
        for (i in 0 until ins.length()) {
            val row = ins.getJSONObject(i)
            val line = StringBuilder()
                .append(row.optString("address").padEnd(20))
                .append(row.optString("bytes").padEnd(32))
                .append(row.optString("text"))
            if (row.has("targetAddress") && !row.isNull("targetAddress")) {
                line.append("  ; -> ").append(row.optString("targetAddress"))
                if (row.has("targetOffset") && !row.isNull("targetOffset")) {
                    line.append(" (file ").append(hex(row.optLong("targetOffset"))).append(')')
                }
            }
            sb.append(line).append('\n')
        }
        val errors = report.optJSONArray("errors") ?: JSONArray()
        for (i in 0 until errors.length()) {
            val error = errors.getJSONObject(i)
            sb.append("error [").append(error.optString("code")).append("] ")
                .append(error.optString("detail")).append('\n')
        }
        return sb.toString().trimEnd('\n')
    }

    internal fun normalizeArch(raw: String?): String? {
        val value = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "auto" } ?: return null
        return when (value) {
            "x86", "i386", "ia32" -> "x86"
            "x64", "x86_64", "amd64" -> "x64"
            else -> throw IllegalArgumentException("Unsupported disassembly architecture: $raw")
        }
    }

    fun disassemble(
        file: File,
        offset: Long? = null,
        length: Int? = null,
        archRaw: String? = null,
        maxInstructions: Int = 64,
    ): JSONObject {
        require(maxInstructions in 1..MAX_INSTRUCTIONS) { "maxInstructions must be 1..$MAX_INSTRUCTIONS" }
        val size = file.length()
        val pe = parsePe(file)
        val requested = normalizeArch(archRaw)
        val arch = requested ?: pe?.arch
        val out = JSONObject().put("fileSize", size).put("lastModifiedMs", file.lastModified())
        pe?.let { out.put("pe", peJson(it, file)) }
        if (arch == null) {
            val errors = JSONArray()
            errors.put(JSONObject().put("code", if (pe != null) "UNSUPPORTED_MACHINE" else "ARCH_UNKNOWN")
                .put("detail", "Provide x86 or x64 explicitly, or use an x86/x64 PE file"))
            return out.put("instructions", JSONArray()).put("errors", errors)
        }
        if (pe != null && pe.arch != null && arch != pe.arch) {
            return out.put("arch", arch).put("instructions", JSONArray())
                .put("errors", JSONArray().put(JSONObject().put("code", "ARCH_MISMATCH")
                    .put("detail", "PE machine is ${pe.arch}, requested $arch")))
        }
        val entryOffset = pe?.entryOffset
        if (pe != null && offset == null && entryOffset == null) {
            return out.put("arch", arch).put("instructions", JSONArray())
                .put("errors", JSONArray().put(JSONObject().put("code", "ENTRY_UNMAPPED")
                    .put("detail", "The PE entry point does not map to file bytes")))
        }
        val start = offset ?: entryOffset ?: 0L
        if (start < 0 || start >= size) {
            return out.put("arch", arch).put("instructions", JSONArray())
                .put("errors", JSONArray().put(JSONObject().put("code", "OFFSET_RANGE")
                    .put("detail", "Offset is outside the file")))
        }
        val wanted = length ?: 256
        if (wanted < 1) return out.put("arch", arch).put("instructions", JSONArray())
            .put("errors", JSONArray().put(JSONObject().put("code", "INVALID_LENGTH")))
        val take = min(min(wanted.toLong(), MAX_DISASM_BYTES.toLong()), size - start).toInt()
        val bytes = readRange(file, start, take)
        if (bytes == null) {
            return out.put("arch", arch).put("instructions", JSONArray())
                .put("errors", JSONArray().put(JSONObject().put("code", "READ_FAILED")))
        }
        val address = if (pe != null) {
            val rva = offsetToRva(start, pe)
            if (rva != null) pe.imageBase.add(BigInteger.valueOf(rva)) else BigInteger.valueOf(start)
        } else BigInteger.valueOf(start)
        val instructions = decode(bytes, arch == "x64", start, address, maxInstructions, pe, size)
        val consumed = (0 until instructions.length()).sumOf { instructions.getJSONObject(it).getInt("length") }
        val truncated = consumed < bytes.size
        return out
            .put("arch", arch)
            .put("offset", start)
            .put("address", hex(address))
            .put("length", bytes.size)
            .put("instructions", instructions)
            .put("truncated", truncated)
            .put("errors", JSONArray())
            .put("note", "Small x86/x64 subset decoder; unknown bytes are .byte. No control-flow or security inference.")
    }
}
