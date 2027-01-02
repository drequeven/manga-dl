package local.mangadl

import okhttp3.OkHttpClient
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/** Translate CBZ offsets into Telegram documents, including legacy splits. */
internal class DocumentRanges(
    private val chapter: LibraryChapter,
    sizeOf: (Int) -> Long,
    private val fetch: (Int, Long, Int) -> ByteArray,
) {
    private val ends = LongArray(chapter.messages.size)

    init {
        var start = 0L
        for (i in ends.indices) {
            val size = when {
                i == ends.lastIndex -> chapter.bytes - start
                chapter.chunk > 0 -> chapter.chunk
                else -> sizeOf(i)
            }
            require(size in 1..(chapter.bytes - start))
            start += size
            ends[i] = start
        }
        require(start == chapter.bytes && start > 0)
    }

    fun read(offset: Long, length: Int): ByteArray {
        require(length in 0..(8 * MIB).toInt() && offset in 0..(chapter.bytes - length))
        val result = ByteArray(length)
        var done = 0
        var i = ends.binarySearch(offset + 1).let { if (it < 0) it.inv() else it }
        while (done < length) {
            val pos = offset + done
            val start = if (i == 0) 0 else ends[i - 1]
            val n = minOf(ends[i] - pos, (length - done).toLong()).toInt()
            val block = fetch(i, pos - start, n)
            check(block.size == n)
            block.copyInto(result, done)
            done += n
            i++
        }
        return result
    }
}

/** Bot API downloads whole parts. Keep at most three private temporary parts. */
internal class BotPartCache(private val files: TelegramFiles, private val dir: File) : AutoCloseable {
    private val parts = LinkedHashMap<String, File>(4, .75f, true)

    @Synchronized fun part(id: String, offset: Long = 0, length: Int = 0): Pair<Long, ByteArray> {
        require(id.isNotBlank())
        val file = parts[id] ?: run {
            dir.mkdirs()
            val tmp = File.createTempFile("part-", ".tmp", dir)
            try {
                tmp.outputStream().buffered().use { files.fetch(id, it, 20 * MIB) }
                if (parts.size >= 3) parts.remove(parts.keys.first())?.delete()
                parts[id] = tmp
                tmp
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
        val bytes = ByteArray(length)
        RandomAccessFile(file, "r").use { it.seek(offset); it.readFully(bytes) }
        return file.length() to bytes
    }

    @Synchronized override fun close() {
        parts.values.forEach { it.delete() }
        parts.clear()
    }
}

internal class TelegramLibrary(
    dir: File, http: OkHttpClient, token: String, env: Map<String, String> = readerEnvironment(),
) : AutoCloseable {
    val index = LibraryIndex(dir, env["MANGA_DL_OWNER_ID"], token.substringBefore(':').toLongOrNull())
    private val transport = token.takeIf { it.isNotBlank() }?.let { TelegramRanges(it, env) }
    val hasRanges get() = transport?.available == true
    val canRead get() = transport != null
    private val bot by lazy {
        BotPartCache(TelegramFiles(token, http.newBuilder().readTimeout(90, TimeUnit.SECONDS).build(),
            TelegramRate(dir.resolve("reader-rate.json"))), dir.resolve("reader-cache"))
    }
    private val archives = LinkedHashMap<LibraryChapter, RemoteCbz>(3, .75f, true)

    fun prime(current: LibraryChapter, following: List<LibraryChapter>) {
        if (following.isEmpty() || synchronized(archives) { archives.containsKey(current) }) return
        transport?.prime(current.chat, (listOf(current) + following).flatMap { it.messages }.distinct().take(100))
    }

    fun document(c: LibraryChapter): DocumentRanges {
        val client = checkNotNull(transport)
        val fallback = c.files.size == c.messages.size && c.files.none { it.isBlank() }
        fun <T> transfer(remote: () -> T, local: () -> T): T {
            if (client.available) {
                try { return remote() } catch (e: Exception) {
                    if (!fallback || e is InterruptedException) throw e
                }
            }
            check(fallback)
            return local()
        }
        return DocumentRanges(c, { i ->
            transfer({ client.size(c.chat, c.messages[i]) }, { bot.part(c.files[i]).first })
        }) { i, offset, length ->
            transfer({ client.read(c.chat, c.messages[i], offset, length) },
                { bot.part(c.files[i], offset, length).second })
        }
    }

    fun archive(c: LibraryChapter): RemoteCbz {
        // Cached foreground reads should not wait for the next chapter's ZIP directory.
        synchronized(archives) { archives[c]?.let { return it } }
        synchronized(this) {
            synchronized(archives) { archives[c]?.let { return it } }
            val archive = RemoteCbz(c.bytes, c.slot, document(c)::read)
            synchronized(archives) {
                // Current chapter plus four ahead, with a separate bound for unusually large directories.
                while (archives.isNotEmpty() && (archives.size >= 5 ||
                        archive.count + archives.values.sumOf { it.count } > 60000)) {
                    archives.remove(archives.keys.first())
                }
                archives[c] = archive
            }
            return archive
        }
    }

    override fun close() {
        transport?.close()
        if (canRead) bot.close()
        index.close()
    }
}
