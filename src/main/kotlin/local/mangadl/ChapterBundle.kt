package local.mangadl

import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal data class OutgoingChapter(val shipment: Shipment, val file: File)
internal fun bundlePrefix(slot: Int) = "c%02d_".format(Locale.ROOT, slot)

/** One regular CBZ for Telegram. The prefix is also the PC receiver's slice boundary. */
internal object ChapterBundle {
    private const val MAX_PAGES = 60000

    fun count(files: List<OutgoingChapter>, cap: Long): Int {
        var total = 22L // End of central directory, no ZIP comment.
        var pages = 0
        for ((index, chapter) in files.withIndex()) {
            if (chapter.file.length() > cap) return index
            ZipFile(chapter.file).use { zip ->
                for (page in comicPages(zip, chapter.file.length())) {
                    // Each STORED entry has two headers, two copies of a short ASCII name and no extra data.
                    total += page.size + 128L
                    if (++pages > MAX_PAGES || total > cap) return index
                }
            }
        }
        return files.size
    }

    fun write(items: List<OutgoingChapter>, out: File, cap: Long) {
        ZipOutputStream(out.outputStream().buffered()).use { dest ->
            items.forEachIndexed { i, chapter ->
                ZipFile(chapter.file).use { zip ->
                    comicPages(zip, chapter.file.length()).forEachIndexed { page, entry ->
                        val ext = entry.name.substringAfterLast('.').lowercase()
                        val name = bundlePrefix(i + 1) + "%06d.%s".format(Locale.ROOT, page + 1, ext)
                        copyPage(zip, entry, dest, name)
                    }
                }
            }
        }
        check(out.length() in 1..cap && PageEngine.validArchive(out)) { "Pacote de capítulos inválido." }
    }
}

internal fun copyPage(zip: ZipFile, entry: ZipEntry, out: ZipOutputStream, name: String) {
    out.putNextEntry(ZipEntry(name).apply {
        method = ZipEntry.STORED
        size = entry.size
        crc = entry.crc
    })
    zip.getInputStream(entry).use { it.copyTo(out, 64 * 1024) }
    out.closeEntry()
}
