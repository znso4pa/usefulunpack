package com.usefulunpacker

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BinaryDisassemblyTest {
    private fun temp(bytes: ByteArray): java.io.File =
        java.nio.file.Files.createTempFile("uu-pe-", ".bin").toFile().also { it.writeBytes(bytes) }

    /** Minimal one-section PE image; callers provide the entry code bytes. */
    private fun pe(machine: Int, is64: Boolean, dll: Boolean, code: ByteArray): ByteArray {
        val peOffset = 0x40
        val optionalSize = if (is64) 240 else 224
        val sectionOffset = peOffset + 24 + optionalSize
        val codeOffset = 0x200
        val out = ByteArray(0x200 + maxOf(code.size, 0x200))
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = 'M'.code.toByte(); out[1] = 'Z'.code.toByte()
        bb.putInt(0x3C, peOffset)
        out[peOffset] = 'P'.code.toByte(); out[peOffset + 1] = 'E'.code.toByte()
        bb.putShort(peOffset + 4, machine.toShort())
        bb.putShort(peOffset + 6, 1)
        bb.putShort(peOffset + 20, optionalSize.toShort())
        bb.putShort(peOffset + 22, (0x0002 or (if (dll) 0x2000 else 0)).toShort())
        val opt = peOffset + 24
        bb.putShort(opt, (if (is64) 0x20b else 0x10b).toShort())
        bb.putInt(opt + 16, 0x1000)
        if (is64) bb.putLong(opt + 24, 0x140000000L) else bb.putInt(opt + 28, 0x400000)
        bb.putInt(opt + 56, 0x2000)
        bb.putInt(opt + 60, 0x200)
        val sh = sectionOffset
        val name = ".text".toByteArray(Charsets.US_ASCII)
        System.arraycopy(name, 0, out, sh, name.size)
        bb.putInt(sh + 8, 0x200)
        bb.putInt(sh + 12, 0x1000)
        bb.putInt(sh + 16, 0x200)
        bb.putInt(sh + 20, codeOffset)
        bb.putInt(sh + 36, 0x60000020.toInt())
        System.arraycopy(code, 0, out, codeOffset, code.size)
        return out
    }

    @Test fun pe64EntryPointDisassemblesCommonInstructions() {
        val code = byteArrayOf(
            0x55,                              // push rbp
            0x48, 0x89.toByte(), 0xE5.toByte(), // mov rbp, rsp
            0x48, 0x83.toByte(), 0xEC.toByte(), 0x20, // sub rsp, 0x20
            0xE8.toByte(), 0x01, 0x00, 0x00, 0x00, // call +1
            0x48, 0x89.toByte(), 0xEC.toByte(), // mov rsp, rbp
            0x5D,                              // pop rbp
            0xC3.toByte(),                     // ret
        )
        val file = temp(pe(0x8664, true, false, code))
        try {
            val report = BinaryDisassembly.disassemble(file, length = code.size, maxInstructions = 32)
            val pe = report.getJSONObject("pe")
            assertEquals("PE32+", pe.getString("format"))
            assertEquals("x64", pe.getString("arch"))
            assertFalse(pe.getBoolean("dll"))
            assertEquals("0x140000000", pe.getString("imageBase"))
            assertEquals(0x200L, pe.getLong("entryOffset"))
            assertEquals(".text", pe.getJSONArray("sections").getJSONObject(0).getString("name"))
            assertTrue(pe.getJSONArray("sections").getJSONObject(0).getBoolean("executable"))
            val ins = report.getJSONArray("instructions")
            assertEquals(7, ins.length())
            assertEquals("push rbp", ins.getJSONObject(0).getString("text"))
            assertEquals(0x140001000L, java.lang.Long.parseUnsignedLong(ins.getJSONObject(0).getString("address").removePrefix("0x"), 16))
            assertEquals("mov rbp, rsp", ins.getJSONObject(1).getString("text"))
            assertEquals(3, ins.getJSONObject(1).getInt("length"))
            assertEquals("sub rsp, 0x20", ins.getJSONObject(2).getString("text"))
            assertEquals("call 0x14000100e", ins.getJSONObject(3).getString("text"))
            assertEquals("mov rsp, rbp", ins.getJSONObject(4).getString("text"))
            assertEquals("pop rbp", ins.getJSONObject(5).getString("text"))
            assertEquals("ret", ins.getJSONObject(6).getString("text"))
            assertFalse(report.getBoolean("truncated"))
            assertEquals("PE32+", BinaryAnalysis.inspect(file).getJSONObject("pe").getString("format"))
        } finally { file.delete() }
    }

    @Test fun x86DecodesIncDecAnd16BitStackVariants() {
        val code = byteArrayOf(
            0x40,                              // inc eax
            0x48,                              // dec eax
            0x66, 0x48,                        // dec ax
            0x66, 0x55,                        // push bp
            0x66, 0x5D,                        // pop bp
            0xC3.toByte(),                     // ret
        )
        val file = temp(code)
        try {
            val report = BinaryDisassembly.disassemble(file, archRaw = "x86")
            val ins = report.getJSONArray("instructions")
            assertEquals("inc eax", ins.getJSONObject(0).getString("text"))
            assertEquals("dec eax", ins.getJSONObject(1).getString("text"))
            assertEquals("dec ax", ins.getJSONObject(2).getString("text"))
            assertEquals("push bp", ins.getJSONObject(3).getString("text"))
            assertEquals("pop bp", ins.getJSONObject(4).getString("text"))
            assertEquals("ret", ins.getJSONObject(5).getString("text"))
        } finally { file.delete() }
    }

    @Test fun x64DecodesExtendedRegistersSibIndexAndPause() {
        val code = byteArrayOf(
            0x42, 0x8B.toByte(), 0x04, 0x0A,   // mov eax, dword ptr [rdx + r9*1]
            0x4C, 0x89.toByte(), 0xC0.toByte(), // mov rax, r8
            0x49, 0x89.toByte(), 0xC0.toByte(), // mov r8, rax
            0x66, 0x55,                        // push bp (16-bit override in long mode)
            0x66, 0x5D,                        // pop bp
            0xF3.toByte(), 0x90.toByte(),      // pause
            0xC3.toByte(),                     // ret
        )
        val file = temp(code)
        try {
            val report = BinaryDisassembly.disassemble(file, archRaw = "x64")
            val ins = report.getJSONArray("instructions")
            assertEquals("mov eax, dword ptr [rdx + r9*1]", ins.getJSONObject(0).getString("text"))
            assertEquals("mov rax, r8", ins.getJSONObject(1).getString("text"))
            assertEquals("mov r8, rax", ins.getJSONObject(2).getString("text"))
            assertEquals("push bp", ins.getJSONObject(3).getString("text"))
            assertEquals("pop bp", ins.getJSONObject(4).getString("text"))
            assertEquals("pause", ins.getJSONObject(5).getString("text"))
            assertEquals("ret", ins.getJSONObject(6).getString("text"))
        } finally { file.delete() }
    }

    @Test fun pe32DllIsRecognizedAndArchMismatchIsRejected() {
        val code = byteArrayOf(
            0x55,
            0x8B.toByte(), 0xEC.toByte(),
            0x83.toByte(), 0xEC.toByte(), 0x08,
            0xC9.toByte(),
            0xC3.toByte(),
        )
        val file = temp(pe(0x14c, false, true, code))
        try {
            val report = BinaryDisassembly.disassemble(file)
            assertEquals("PE32", report.getJSONObject("pe").getString("format"))
            assertEquals("x86", report.getString("arch"))
            assertTrue(report.getJSONObject("pe").getBoolean("dll"))
            val ins = report.getJSONArray("instructions")
            assertEquals("push ebp", ins.getJSONObject(0).getString("text"))
            assertEquals("mov ebp, esp", ins.getJSONObject(1).getString("text"))
            assertEquals("sub esp, 0x8", ins.getJSONObject(2).getString("text"))
            assertEquals("leave", ins.getJSONObject(3).getString("text"))
            assertEquals("ret", ins.getJSONObject(4).getString("text"))
            assertEquals("0x400000", report.getJSONObject("pe").getString("imageBase"))

            val mismatch = BinaryDisassembly.disassemble(file, archRaw = "x64")
            assertEquals("ARCH_MISMATCH", mismatch.getJSONArray("errors").getJSONObject(0).getString("code"))
            assertEquals(0, mismatch.getJSONArray("instructions").length())
        } finally { file.delete() }
    }

    @Test fun rawBytesShowUnknownBytesAsDataAndAdvance() {
        val file = temp(byteArrayOf(0x48, 0x89.toByte(), 0xE5.toByte(), 0x06, 0xC3.toByte()))
        try {
            val report = BinaryDisassembly.disassemble(file, offset = 0, length = 5, archRaw = "x64")
            val ins = report.getJSONArray("instructions")
            assertEquals("mov rbp, rsp", ins.getJSONObject(0).getString("text"))
            assertTrue(ins.getJSONObject(1).getString("text").startsWith(".byte"))
            assertEquals("ret", ins.getJSONObject(ins.length() - 1).getString("text"))
            val consumed = (0 until ins.length()).sumOf { ins.getJSONObject(it).getInt("length") }
            assertEquals(5, consumed)
        } finally { file.delete() }
    }

    @Test fun optionalRealPeSamplesMatchEntryAndDllMetadata() {
        val exe = System.getenv("UU_PE_EXE")?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
        if (exe == null || !exe.isFile) {
            println("SKIP real PE sample (UU_PE_EXE not set)")
            return
        }
        val exeReport = BinaryDisassembly.disassemble(exe, length = 16, maxInstructions = 8)
        val pe = exeReport.getJSONObject("pe")
        assertEquals("PE32+", pe.getString("format"))
        assertEquals("x64", pe.getString("arch"))
        assertFalse(pe.getBoolean("dll"))
        assertTrue(pe.getLong("entryOffset") > 0L)
        val ins = exeReport.getJSONArray("instructions")
        assertTrue(ins.length() >= 2)
        assertTrue(ins.getJSONObject(0).getString("text").startsWith("mov"))
        assertEquals("ret", ins.getJSONObject(1).getString("text"))

        val dll = System.getenv("UU_PE_DLL")?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
        if (dll != null && dll.isFile) {
            val dllInfo = BinaryDisassembly.inspect(dll)
            assertNotNull(dllInfo)
            assertTrue(dllInfo!!.getBoolean("dll"))
            assertEquals("x64", dllInfo.getString("arch"))
            assertTrue(dllInfo.getJSONArray("sections").length() >= 1)
        }
    }

    @Test fun peImportsDataDirectoriesAndOverlayAreBounded() {
        val peOffset = 0x40
        val optionalSize = 240
        val out = ByteArray(0x810)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = 'M'.code.toByte(); out[1] = 'Z'.code.toByte()
        bb.putInt(0x3C, peOffset)
        out[peOffset] = 'P'.code.toByte(); out[peOffset + 1] = 'E'.code.toByte()
        bb.putShort(peOffset + 4, 0x8664.toShort())
        bb.putShort(peOffset + 6, 2)
        bb.putShort(peOffset + 20, optionalSize.toShort())
        bb.putShort(peOffset + 22, 0x0002.toShort())
        val opt = peOffset + 24
        bb.putShort(opt, 0x20b.toShort())
        bb.putInt(opt + 16, 0x1000)
        bb.putLong(opt + 24, 0x140000000L)
        bb.putInt(opt + 56, 0x3000)
        bb.putInt(opt + 60, 0x200)
        bb.putInt(opt + 108, 16)
        bb.putInt(opt + 112 + 1 * 8, 0x2000)
        bb.putInt(opt + 112 + 1 * 8 + 4, 40)
        fun section(at: Int, name: String, va: Int, rawSize: Int, rawPtr: Int, chars: Int) {
            val bytes = name.toByteArray(Charsets.US_ASCII)
            System.arraycopy(bytes, 0, out, at, bytes.size)
            bb.putInt(at + 8, rawSize)
            bb.putInt(at + 12, va)
            bb.putInt(at + 16, rawSize)
            bb.putInt(at + 20, rawPtr)
            bb.putInt(at + 36, chars)
        }
        val sh = peOffset + 24 + optionalSize
        section(sh, ".text", 0x1000, 0x200, 0x200, 0x60000020)
        section(sh + 40, ".rdata", 0x2000, 0x400, 0x400, 0x40000040)
        // Import descriptor at rva 0x2000 -> file 0x400.
        bb.putInt(0x400, 0x2100)
        bb.putInt(0x40C, 0x2080)
        bb.putInt(0x410, 0x2120)
        bb.putInt(0x414, 0)
        "KERNEL32.dll".toByteArray(Charsets.US_ASCII).copyInto(out, 0x480)
        bb.putLong(0x500, 0x2140L)
        bb.putLong(0x508, java.lang.Long.parseUnsignedLong("8000000000000007", 16))
        bb.putShort(0x540, 0)
        "ExitProcess".toByteArray(Charsets.US_ASCII).copyInto(out, 0x542)
        val file = temp(out)
        try {
            val report = BinaryAnalysis.inspect(file)
            val pe = report.getJSONObject("pe")
            assertEquals(1, pe.getJSONArray("dataDirectories").length())
            assertEquals("Import Table", pe.getJSONArray("dataDirectories").getJSONObject(0).getString("name"))
            val imports = pe.getJSONArray("imports")
            assertEquals(1, imports.length())
            assertEquals("KERNEL32.dll", imports.getJSONObject(0).getString("dll"))
            val funcs = imports.getJSONObject(0).getJSONArray("functions")
            assertEquals(2, funcs.length())
            assertEquals("ExitProcess", funcs.getJSONObject(0).getString("name"))
            assertEquals(7, funcs.getJSONObject(1).getInt("ordinal"))
            assertEquals(16L, pe.getJSONObject("overlay").getLong("size"))
            assertEquals(0x800L, pe.getJSONObject("overlay").getLong("offset"))
            assertEquals(".text", pe.getString("entrySection"))
            assertTrue(pe.getJSONArray("sections").getJSONObject(0).has("entropy"))
        } finally { file.delete() }
    }

    @Test fun branchTargetsAndTextOutputResolveAddresses() {
        val file = temp(byteArrayOf(0xEB.toByte(), 0x01, 0x90.toByte(), 0xC3.toByte()))
        try {
            val report = BinaryDisassembly.disassemble(file, archRaw = "x64")
            val first = report.getJSONArray("instructions").getJSONObject(0)
            assertEquals("0x3", first.getString("targetAddress"))
            assertEquals(3L, first.getLong("targetOffset"))
            val text = BinaryDisassembly.formatText(report)
            assertTrue(text.contains("ADDRESS"))
            assertTrue(text.contains("jmp 0x3"))
            assertTrue(text.contains("; -> 0x3 (file 0x3)"))
        } finally { file.delete() }
    }

    @Test fun malformedMzAndMissingArchitectureAreReportedWithoutThrowing() {
        val file = temp(byteArrayOf(0x4D, 0x5A.toByte(), 1, 2, 3, 4, 5, 6, 7, 8))
        try {
            val report = BinaryDisassembly.disassemble(file)
            assertEquals("ARCH_UNKNOWN", report.getJSONArray("errors").getJSONObject(0).getString("code"))
            assertEquals(0, report.getJSONArray("instructions").length())
        } finally { file.delete() }
    }
}
