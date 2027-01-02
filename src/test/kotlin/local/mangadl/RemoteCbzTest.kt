package local.mangadl

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class RemoteCbzTest {
    private fun zip(vararg entries: Pair<String, ByteArray>, stored: Boolean = false, comment: String = "") =
        ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { out ->
                out.setComment(comment)
                for ((name, data) in entries) {
                    out.putNextEntry(ZipEntry(name).apply {
                        if (stored) {
                            method = ZipEntry.STORED
                            size = data.size.toLong()
                            crc = CRC32().apply { update(data) }.value
                        }
                    })
                    out.write(data)
                    out.closeEntry()
                }
            }
        }.toByteArray()

    private fun ByteArray.remote(slot: Int = 0, before: (Int, Int) -> Unit = { _, _ -> }) =
        RemoteCbz(size.toLong(), slot) { at, length ->
            before(at.toInt(), length)
            copyOfRange(at.toInt(), at.toInt() + length)
        }

    @Test fun bundleReadsOnlyRequestedPageInNaturalOrderAndCachesVerifiedBytes() {
        val first = byteArrayOf(1, 2, 3)
        val archive = zip("c01_1.jpg" to ByteArray(200000), "c02_10.jpg" to ByteArray(200000),
            "c02_2.PNG" to first, "c02_note.xml" to first, stored = true)
        var bytes = 0
        val reader = archive.remote(2) { _, n -> bytes += n }
        assertEquals(2, reader.count)
        assertEquals("png", reader.extension(0))
        assertArrayEquals(first, reader.page(0))
        assertTrue(bytes < 1024)
        val previous = bytes
        reader.page(0)[0] = 42
        assertArrayEquals(first, reader.page(0))
        assertEquals(previous, bytes)
        assertThrows(IndexOutOfBoundsException::class.java) { reader.page(2) }
        assertThrows(IllegalArgumentException::class.java) { archive.remote(3) }
    }

    @Test fun deflateSupportsCommentsAndDescriptors() {
        val page = Random(7).nextBytes(50000)
        val reader = zip("__MACOSX/cover.jpg" to page, "página.webp" to page, comment = "obra").remote()
        assertEquals(1, reader.count)
        assertArrayEquals(page, reader.page(0))
    }

    @Test fun parallelBlocksCanFinishOutOfOrder() {
        val page = Random(9).nextBytes(2700000)
        val second = CountDownLatch(1)
        val active = AtomicInteger()
        val reader = zip("1.jpg" to page, stored = true).remote { at, n ->
            assertTrue(n <= 512 * 1024)
            assertTrue(active.incrementAndGet() <= 3)
            try {
                if (at == 35) assertTrue(second.await(5, TimeUnit.SECONDS))
                if (at == 35 + 512 * 1024) second.countDown()
            } finally {
                active.decrementAndGet()
            }
        }
        assertArrayEquals(page, reader.page(0))
    }

    @Test fun rejectsTruncationForgedSizeAndCorruptionWithoutCachingFailures() {
        val page = byteArrayOf(3, 4)
        val archive = zip("1.jpg" to page, stored = true)
        assertThrows(IllegalStateException::class.java) { RemoteCbz(100L, 0) { _, n -> ByteArray(n - 1) } }
        val reader = archive.remote()
        archive[35] = 0
        assertThrows(IllegalStateException::class.java) { reader.page(0) }
        archive[35] = page.first()
        assertArrayEquals(page, reader.page(0))
        val table = ByteBuffer.wrap(archive).order(ByteOrder.LITTLE_ENDIAN)
        val directory = table.getInt(archive.size - 6)
        table.putInt(directory + 24, Int.MAX_VALUE)
        assertThrows(IllegalArgumentException::class.java) { archive.remote() }
        table.putInt(archive.size - 6, -1)
        assertThrows(IllegalArgumentException::class.java) { archive.remote() }
    }

    @Test fun cacheEvictsLeastRecentlyReadPage() {
        val archive = zip(*(1..17).map { "$it.png" to byteArrayOf(it.toByte()) }.toTypedArray())
        var calls = 0
        val reader = archive.remote { _, _ -> calls++ }
        repeat(16) { reader.page(it) }
        reader.page(0)
        reader.page(16)
        val previous = calls
        reader.page(0)
        assertEquals(previous, calls)
        reader.page(1)
        assertTrue(calls > previous)
    }
}
