package local.mangadl

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException

class TelegramRangesTest {
    @Test fun readsOnlyApplicationCredentialsAndRespectsProcessOverrides() {
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            root.resolve(".env").writeText("\uFEFFexport MANGA_DL_API_ID = '123' # local\n" +
                "MANGA_DL_API_HASH=\"example\"\nTELEGRAM_BOT_TOKEN=ignored\nMANGA_DL_PYTHON=ignored")
            assertEquals(config, readerEnvironment(root, emptyMap()))
            assertEquals("456", readerEnvironment(root, mapOf("MANGA_DL_API_ID" to "456"))["MANGA_DL_API_ID"])
        } finally { root.deleteRecursively() }
    }

    private val config = mapOf("MANGA_DL_API_ID" to "123", "MANGA_DL_API_HASH" to "example")

    private class FakePipe(write: DataOutputStream.() -> Unit) : Process() {
        val sent = ByteArrayOutputStream()
        private val replies = ByteArrayOutputStream().also { DataOutputStream(it).apply(write) }
        private val stream = ByteArrayInputStream(replies.toByteArray())
        var stopped = false
        override fun getOutputStream() = sent
        override fun getInputStream() = stream
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() { stopped = true }
    }

    @Test fun disabledWithoutConfigAndRejectsInvalidRanges() {
        TelegramRanges("test", emptyMap()) { error("must not start") }.use {
            assertFalse(it.available)
            assertThrows(IOException::class.java) { it.size(-1, 1) }
            assertThrows(IllegalArgumentException::class.java) { it.read(-1, 1, Long.MAX_VALUE, 1) }
            assertThrows(IllegalArgumentException::class.java) { it.read(-1, 1, 0, 9 * 1024 * 1024) }
        }
    }

    @Test fun metadataBatchKeepsRangeProtocolAligned() {
        val pipe = FakePipe { writeLong(1); writeLong(123) }
        TelegramRanges("test", config) { pipe }.use {
            it.prime(-42, listOf(10, 11, 12, 13, 14))
            assertEquals(123L, it.size(-42, 10))
            assertTrue(pipe.sent.toString().contains("warm -42 10 11 12 13 14\n-42 10 0 0\n"))
        }
    }

    @Test fun persistentPipeUsesLongOffsetsAndRejectsTruncatedPayload() {
        val pipe = FakePipe {
            writeLong(3_000_000_000L)
            writeLong(2)
            write(byteArrayOf(9, 2))
            writeLong(3)
            writeByte(9)
        }
        var launches = 0
        TelegramRanges("test", config) { launches++; pipe }.use {
            assertTrue(it.available)
            assertEquals(3_000_000_000L, it.size(-123, 45))
            assertArrayEquals(byteArrayOf(9, 2), it.read(-123, 45, 2_999_999_998L, 2))
            assertThrows(IOException::class.java) { it.read(-123, 45, 0, 3) }
        }
        assertEquals(1, launches)
        assertTrue(pipe.sent.toString().contains("-123 45 2999999998 2\n"))
        assertTrue(pipe.stopped)
    }

    @Test fun floodWaitSkipsOnlyTheAffectedBot() {
        val primary = FakePipe { writeLong(-60) }
        val secondary = FakePipe { writeLong(90); writeLong(100) }
        val pipes = listOf(primary, secondary).iterator()
        TelegramRanges("test", config + ("MANGA_DL_TRANSFER_BOTS" to "test, second")) { pipes.next() }.use {
            assertEquals(90L, it.size(-1, 1))
            assertEquals(100L, it.size(-1, 2))
        }
        assertFalse(primary.sent.toString().contains("-1 2 0 0"))
        assertTrue(secondary.sent.toString().contains("second"))
        assertTrue(primary.stopped && secondary.stopped)
    }
}
