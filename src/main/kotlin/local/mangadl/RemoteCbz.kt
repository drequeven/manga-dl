package local.mangadl

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.ZipEntry

/** Single-disk ZIP32, read by absolute byte range. Entry names never become filesystem paths. */
internal class RemoteCbz(
    private val size: Long,
    slot: Int,
    private val read: (Long, Int) -> ByteArray,
) {
    private companion object {
        const val BLOCK = 512 * 1024
        const val CACHE = 4 * 1024 * 1024
        val extensions = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "bmp", "jxl")
        val digits = Regex("""\d+""")
    }

    private data class Entry(
        val name: String, val offset: Long, val flags: Int, val method: Int,
        val packed: Int, val length: Int, val crc: Long,
    )

    private val directory: Long
    private val pages: List<Entry>
    private val cache = LinkedHashMap<Int, ByteArray>(16, 0.75f, true)
    private var cachedBytes = 0

    val count get() = pages.size
    fun extension(index: Int) = pages[index].name.substringAfterLast('.').lowercase()

    private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xffff
    private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and 0xffffffffL
    private fun header(at: Long, length: Int) = ByteBuffer.wrap(bytes(at, length)).order(ByteOrder.LITTLE_ENDIAN)

    private fun bytes(at: Long, length: Int): ByteArray {
        require(length > 0 && at in 0..size - length)
        fun block(start: Int): ByteArray {
            val n = minOf(length - start, BLOCK)
            return read(at + start, n).also { check(it.size == n) { "Trecho incompleto do CBZ." } }
        }
        if (length <= BLOCK) return block(0)
        val result = ByteArray(length)
        runBlocking(Dispatchers.IO) {
            orderedWindow((0 until length step BLOCK).toList(), 3, { true },
                produce = { block(it) }, consume = { start, data -> data.copyInto(result, start) })
        }
        return result
    }

    private fun endRecord(): ByteBuffer {
        // Our writer never emits a ZIP comment. Avoid fetching any page data in that case.
        val end = header(size - 22, 22)
        if (end.getInt(0) == 0x06054b50 && end.u16(20) == 0) return end
        val n = minOf(size, 65535L + 22).toInt()
        val tail = header(size - n, n)
        for (i in n - 23 downTo 0) {
            if (tail.getInt(i) == 0x06054b50 && i + 22 + tail.u16(i + 20) == n)
                return tail.slice(i, 22).order(ByteOrder.LITTLE_ENDIAN)
        }
        throw ComboProblem("Fim do CBZ inválido.")
    }

    init {
        require(size in 22..0xffffffffL && slot in 0..12)
        val end = endRecord()
        val entries = end.u16(10)
        require(end.getInt(4) == 0 && entries in 1..60000 && end.u16(8) == entries)
        directory = end.u32(16)
        val length = end.u32(12)
        require(length in 46..4 * MIB && directory + length == size - 22 - end.u16(20))
        val table = header(directory, length.toInt())
        val prefix = if (slot == 0) "" else bundlePrefix(slot)
        val found = mutableListOf<Pair<String, Entry>>()
        var pos = 0
        var keyChars = 0
        repeat(entries) {
            require(pos + 46 <= table.limit() && table.getInt(pos) == 0x02014b50 && table.u16(pos + 34) == 0)
            val nameSize = table.u16(pos + 28)
            val next = pos + 46 + nameSize + table.u16(pos + 30) + table.u16(pos + 32)
            require(nameSize in 1..1024 && next <= table.limit())
            val name = table.array().decodeToString(pos + 46, pos + 46 + nameSize, throwOnInvalidSequence = true)
            if (name.startsWith(prefix) && !name.startsWith("__MACOSX/") &&
                name.substringAfterLast('.', "").lowercase() in extensions) {
                val item = Entry(name, table.u32(pos + 42), table.u16(pos + 8), table.u16(pos + 10),
                    table.getInt(pos + 20), table.getInt(pos + 24), table.u32(pos + 16))
                require(item.flags and 1 == 0 && (item.method == ZipEntry.STORED || item.method == ZipEntry.DEFLATED))
                require(item.packed in 1..17 * MIB && item.length in 1..16 * MIB &&
                    item.offset + 30 + nameSize + item.packed <= directory)
                if (item.method == ZipEntry.STORED) require(item.packed == item.length)
                val key = digits.replace(name.lowercase()) { it.value.padStart(12, '0') }
                keyChars += key.length
                require(keyChars <= 4 * MIB)
                found += key to item
            }
            pos = next
        }
        require(pos == table.limit() && found.isNotEmpty()) { "CBZ sem páginas válidas." }
        found.sortBy { it.first }
        pages = found.map { it.second }
    }

    private fun unpack(item: Entry): ByteArray {
        val name = item.name.toByteArray()
        val local = header(item.offset, 30 + name.size)
        require(local.getInt(0) == 0x04034b50 && local.u16(6) == item.flags && local.u16(8) == item.method &&
            local.u16(26) == name.size && name.indices.all { name[it] == local.get(30 + it) })
        val start = item.offset + local.limit() + local.u16(28)
        require(start + item.packed <= directory)
        val data = bytes(start, item.packed)
        if (item.method == ZipEntry.STORED) return data
        val inflater = Inflater(true)
        try {
            inflater.setInput(data)
            val result = ByteArray(item.length)
            var written = 0
            while (written < result.size) {
                val n = inflater.inflate(result, written, result.size - written)
                require(n > 0)
                written += n
            }
            require(inflater.inflate(ByteArray(1)) == 0 && inflater.finished() && inflater.remaining == 0)
            return result
        } finally {
            inflater.end()
        }
    }

    /** Serialize page work per archive, including concurrent requests for the same missing page. */
    @Synchronized
    fun page(index: Int): ByteArray {
        cache[index]?.let { return it.copyOf() }
        val item = pages[index]
        val data = unpack(item)
        check(CRC32().apply { update(data) }.value == item.crc) { "CRC da página inválido." }
        if (data.size <= CACHE) {
            while (cachedBytes + data.size > CACHE || cache.size >= 16)
                cachedBytes -= cache.remove(cache.keys.first())!!.size
            cache[index] = data.copyOf()
            cachedBytes += data.size
        }
        return data
    }
}
