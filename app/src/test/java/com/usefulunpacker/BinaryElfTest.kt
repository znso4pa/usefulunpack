package com.usefulunpacker

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BinaryElfTest {
    private fun elf64(): ByteArray {
        val out = ByteArray(0x600)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = 0x7F
        out[1] = 'E'.code.toByte(); out[2] = 'L'.code.toByte(); out[3] = 'F'.code.toByte()
        out[4] = 2; out[5] = 1; out[6] = 1
        bb.putShort(16, 2)          // ET_EXEC
        bb.putShort(18, 62)         // EM_X86_64
        bb.putInt(20, 1)
        bb.putLong(24, 0x401000L)   // entry
        bb.putLong(32, 0x40L)       // phoff
        bb.putLong(40, 0x400L)      // shoff
        bb.putShort(52, 64)         // ehsize
        bb.putShort(54, 56)         // phentsize
        bb.putShort(56, 1)          // phnum
        bb.putShort(58, 64)         // shentsize
        bb.putShort(60, 6)          // shnum
        bb.putShort(62, 5)          // shstrndx

        // One PT_LOAD mapping 0x401000 -> file 0x200.
        bb.putInt(0x40, 1)
        bb.putInt(0x44, 5)          // PF_R | PF_X
        bb.putLong(0x48, 0x200L)
        bb.putLong(0x50, 0x401000L)
        bb.putLong(0x58, 0x401000L)
        bb.putLong(0x60, 4L)
        bb.putLong(0x68, 4L)
        bb.putLong(0x70, 0x1000L)

        // .text
        val text = byteArrayOf(0x48, 0x89.toByte(), 0xE5.toByte(), 0xC3.toByte())
        System.arraycopy(text, 0, out, 0x200, text.size)
        // .dynstr: "\0libc.so.6\0puts\0"
        val dynstr = "\u0000libc.so.6\u0000puts\u0000".toByteArray(Charsets.US_ASCII)
        System.arraycopy(dynstr, 0, out, 0x210, dynstr.size)
        // .dynamic: DT_NEEDED(1) -> dynstr offset 1, DT_NULL
        bb.putLong(0x230, 1L); bb.putLong(0x238, 1L)
        bb.putLong(0x240, 0L); bb.putLong(0x248, 0L)
        // .dynsym: null + undefined puts
        bb.putInt(0x260 + 24, 11)
        out[0x260 + 24 + 4] = 0x12   // GLOBAL FUNC
        bb.putShort(0x260 + 24 + 6, 0)
        // .shstrtab
        val names = "\u0000.text\u0000.dynstr\u0000.dynamic\u0000.dynsym\u0000.shstrtab\u0000".toByteArray(Charsets.US_ASCII)
        System.arraycopy(names, 0, out, 0x300, names.size)

        val sh = 0x400
        fun section(index: Int, name: Int, type: Int, flags: Long, addr: Long, offset: Long, size: Long, link: Int, entsize: Long) {
            val at = sh + index * 64
            bb.putInt(at, name)
            bb.putInt(at + 4, type)
            bb.putLong(at + 8, flags)
            bb.putLong(at + 16, addr)
            bb.putLong(at + 24, offset)
            bb.putLong(at + 32, size)
            bb.putInt(at + 40, link)
            bb.putLong(at + 48, 8)
            bb.putLong(at + 56, entsize)
        }
        section(0, 0, 0, 0, 0, 0, 0, 0, 0)
        section(1, 1, 1, 0x6, 0x401000, 0x200, 4, 0, 0)
        section(2, 7, 3, 0x2, 0x402000, 0x210, dynstr.size.toLong(), 0, 0)
        section(3, 15, 6, 0x2, 0x402100, 0x230, 32, 2, 16)
        section(4, 24, 11, 0x2, 0x402200, 0x260, 48, 2, 24)
        section(5, 32, 3, 0, 0, 0x300, names.size.toLong(), 0, 0)
        return out
    }

    @Test fun elfMetadataDescribesSectionsDynamicAndSymbols() {
        val file = File.createTempFile("uu-elf-", ".so")
        try {
            file.writeBytes(elf64())
            val elf = BinaryElf.inspect(file)!!
            assertEquals("ELF64", elf.getString("format"))
            assertEquals("little", elf.getString("endian"))
            assertEquals("x86-64", elf.getString("arch"))
            assertEquals("EXEC", elf.getString("type"))
            assertEquals("0x401000", elf.getString("entry"))
            assertEquals(0x200L, elf.getLong("entryOffset"))
            assertEquals("libc.so.6", elf.getJSONArray("needed").getString(0))
            assertTrue(elf.getJSONArray("sections").toString().contains(".dynsym"))
            assertTrue(elf.getJSONArray("sections").getJSONObject(1).getBoolean("executable"))
            val symbols = elf.getJSONArray("symbols")
            assertEquals(1, symbols.length())
            assertEquals("puts", symbols.getJSONObject(0).getString("name"))
            assertEquals("FUNC", symbols.getJSONObject(0).getString("type"))
            assertFalse(symbols.getJSONObject(0).getBoolean("defined"))
            assertEquals("libc.so.6", elf.getJSONArray("needed").getString(0))
            val inspected = BinaryAnalysis.inspect(file)
            assertEquals("x86-64", inspected.getJSONObject("elf").getString("arch"))
        } finally {
            file.delete()
        }
    }

    @Test fun nonElfAndTruncatedHeadersReturnNull() {
        val file = File.createTempFile("uu-not-elf-", ".bin")
        try {
            file.writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1))
            assertNull(BinaryElf.inspect(file))
            file.writeBytes(ByteArray(16) { 0x20 })
            assertNull(BinaryElf.inspect(file))
        } finally {
            file.delete()
        }
    }
}
