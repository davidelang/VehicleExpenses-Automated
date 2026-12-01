package com.davidlang.vehicleexpensesautomated.data.transfer

import com.davidlang.vehicleexpensesautomated.data.transfer.DataTransferTar.TarException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class DataTransferTarTest {

    @Test
    fun roundTrip_normalFile_andLongPath_byteForByte() {
        val normal = "files/hello.txt"
        val normalBytes = "hello tar".toByteArray()
        val longPath = "files/" + "d".repeat(90) + "/" + "f".repeat(20) + ".bin"
        assertTrue(longPath.toByteArray(Charsets.UTF_8).size > 100)
        assertTrue(longPath.toByteArray(Charsets.UTF_8).size <= DataTransferTar.MAX_PATH_BYTES)
        val longBytes = ByteArray(600) { i -> (i * 17 + 3).toByte() }

        val archive = ByteArrayOutputStream()
        DataTransferTar.Writer(archive).useWriter {
            it.writeFile(normal, normalBytes.size.toLong(), ByteArrayInputStream(normalBytes))
            it.writeFile(longPath, longBytes.size.toLong(), ByteArrayInputStream(longBytes))
        }

        val reader = DataTransferTar.Reader(ByteArrayInputStream(archive.toByteArray()))
        val first = reader.next()!!
        assertEquals(normal, first.path)
        assertArrayEquals(normalBytes, reader.readBodyBytes(first))
        val second = reader.next()!!
        assertEquals(longPath, second.path)
        assertArrayEquals(longBytes, reader.readBodyBytes(second))
        assertEquals(null, reader.next())
    }

    @Test
    fun reader_rejectsDotDot_absolute_symlink_andHardlink() {
        assertRejects(craft("files/../../x", '0'), "path contains ..")
        assertRejects(craft("/etc/passwd", '0'), "absolute path not allowed")
        assertRejects(craft("files/link", '2', "files/target"), "symlink not allowed")
        assertRejects(craft("files/hard", '1', "files/target"), "hard link not allowed")
    }

    private fun assertRejects(archive: ByteArray, messagePart: String) {
        val reader = DataTransferTar.Reader(ByteArrayInputStream(archive))
        try {
            reader.next()
            throw AssertionError("expected TarException containing $messagePart")
        } catch (e: TarException) {
            assertTrue(e.message.orEmpty(), messagePart in e.message.orEmpty())
        }
    }

    private fun craft(path: String, type: Char, linkName: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ustarHeader(path, size = 0L, typeFlag = type, linkName = linkName))
        out.write(ByteArray(512))
        out.write(ByteArray(512))
        return out.toByteArray()
    }

    /** Forged ustar header with a correct checksum, so the reader gets past the header and applies its real rejection rules. */
    private fun ustarHeader(path: String, size: Long, typeFlag: Char, linkName: String): ByteArray {
        val header = ByteArray(512)
        val name = path.toByteArray(Charsets.UTF_8)
        require(name.size <= 100) { "test helper only writes short names" }
        name.copyInto(header, 0)
        fun putOctal(offset: Int, length: Int, value: Long) {
            val digits = value.toString(8).padStart(length - 1, '0')
            require(digits.length == length - 1) { "octal field overflow" }
            for (i in digits.indices) header[offset + i] = digits[i].code.toByte()
            header[offset + length - 1] = 0
        }
        putOctal(100, 8, if (typeFlag == '5') 0x755L else 0x644L)
        putOctal(108, 8, 0L)
        putOctal(116, 8, 0L)
        putOctal(124, 12, size)
        putOctal(136, 12, 0L)
        for (i in 148 until 156) header[i] = 0x20
        header[156] = typeFlag.code.toByte()
        if (linkName.isNotEmpty()) {
            val link = linkName.toByteArray(Charsets.UTF_8)
            require(link.size <= 100) { "test helper only writes short link names" }
            link.copyInto(header, 157)
        }
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
        "00".toByteArray(Charsets.US_ASCII).copyInto(header, 263)
        var sum = 0
        for (b in header) sum += b.toInt() and 0xff
        val chk = sum.toString(8).padStart(6, '0')
        require(chk.length <= 6) { "checksum overflow" }
        for (i in chk.indices) header[148 + i] = chk[i].code.toByte()
        header[154] = 0
        header[155] = 0x20
        return header
    }

    private fun DataTransferTar.Writer.useWriter(block: (DataTransferTar.Writer) -> Unit) {
        block(this)
        finish()
    }
}
