package local.mangadl

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class EpubChapter(
    val title: String,
    val markdown: String,
)

object EpubBuilder {
    fun build(
        outputFile: File,
        bookTitle: String,
        author: String,
        description: String,
        chapters: List<EpubChapter>,
        coverBytes: ByteArray? = null,
        language: String = "en",
    ) {
        val lang = if (language == "pt") "pt" else "en"
        val bookId = "urn:uuid:${UUID.randomUUID()}"
        val safeTitle = escapeXml(bookTitle)
        val safeAuthor = escapeXml(author.ifBlank { "Unknown" })
        val safeDesc = escapeXml(description)

        val tmpFile = File.createTempFile(".book-", ".tmp", outputFile.parentFile)

        ZipOutputStream(FileOutputStream(tmpFile)).use { zip ->
            // 1. mimetype MUST be first and STORED (uncompressed)
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zip.putNextEntry(mimeEntry)
            zip.write(mimeBytes)
            zip.closeEntry()

            // 2. META-INF/container.xml
            writeTextEntry(
                zip,
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/xhtml+xml" />
  </rootfiles>
</container>""".replace("application/xhtml+xml", "application/oebps-package+xml"),
            )

            // 3. OEBPS/style.css
            writeTextEntry(
                zip,
                "OEBPS/style.css",
                """body { font-family: Georgia, serif; line-height: 1.65; margin: 1.2em; }
h1, h2, h3 { font-family: sans-serif; line-height: 1.3; margin-top: 1.2em; margin-bottom: 0.6em; }
p { margin: 0 0 0.9em 0; text-align: left; }
hr { border: none; border-top: 1px solid #888; margin: 1.5em 0; }""",
            )

            // 4. Optional cover image
            val jpeg = coverBytes?.let(::jpegCover)
            val hasCover = jpeg != null
            if (hasCover) {
                zip.putNextEntry(ZipEntry("OEBPS/cover.jpg"))
                zip.write(jpeg!!)
                zip.closeEntry()
            }

            // 5. Chapter XHTML files
            val manifestItems = StringBuilder()
            val spineItems = StringBuilder()
            val ncxNavPoints = StringBuilder()
            val navListItems = StringBuilder()

            if (hasCover) {
                manifestItems.append("""    <item id="cover-img" href="cover.jpg" media-type="image/jpeg" properties="cover-image"/>""").append("\n")
            }

            chapters.forEachIndexed { idx, ch ->
                val num = idx + 1
                val fileName = String.format("ch%04d.xhtml", num)
                val itemId = String.format("ch%04d", num)
                val safeChTitle = escapeXml(ch.title)

                val bodyHtml = markdownToXhtmlBody(ch.markdown)
                val xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="$lang">
<head>
  <meta charset="UTF-8"/>
  <title>$safeChTitle</title>
  <link rel="stylesheet" type="text/css" href="style.css"/>
</head>
<body>
  <h2>$safeChTitle</h2>
$bodyHtml
</body>
</html>"""
                writeTextEntry(zip, "OEBPS/$fileName", xhtml)

                manifestItems.append("""    <item id="$itemId" href="$fileName" media-type="application/xhtml+xml"/>""").append("\n")
                spineItems.append("""    <itemref idref="$itemId"/>""").append("\n")
                ncxNavPoints.append(
                    """    <navPoint id="navPoint-$num" playOrder="$num">
      <navLabel><text>$safeChTitle</text></navLabel>
      <content src="$fileName"/>
    </navPoint>""",
                ).append("\n")
                navListItems.append("""      <li><a href="$fileName">$safeChTitle</a></li>""").append("\n")
            }

            // 6. nav.xhtml (EPUB 3)
            writeTextEntry(
                zip,
                "OEBPS/nav.xhtml",
                """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="$lang">
<head>
  <meta charset="UTF-8"/>
  <title>Table of Contents</title>
</head>
<body>
  <nav epub:type="toc" id="toc">
    <h1>$safeTitle</h1>
    <ol>
$navListItems    </ol>
  </nav>
</body>
</html>""",
            )

            // 7. toc.ncx (EPUB 2 compatibility)
            writeTextEntry(
                zip,
                "OEBPS/toc.ncx",
                """<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
  <head>
    <meta name="dtb:uid" content="$bookId"/>
    <meta name="dtb:depth" content="1"/>
    <meta name="dtb:totalPageCount" content="0"/>
    <meta name="dtb:maxPageNumber" content="0"/>
  </head>
  <docTitle><text>$safeTitle</text></docTitle>
  <navMap>
$ncxNavPoints  </navMap>
</ncx>""",
            )

            // 8. content.opf
            val coverMeta = if (hasCover) """    <meta name="cover" content="cover-img"/>""" else ""
            writeTextEntry(
                zip,
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="BookId">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="BookId">$bookId</dc:identifier>
    <dc:title>$safeTitle</dc:title>
    <dc:creator>$safeAuthor</dc:creator>
    <dc:language>$lang</dc:language>
    <dc:description>$safeDesc</dc:description>
$coverMeta
  </metadata>
  <manifest>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="css" href="style.css" media-type="text/css"/>
$manifestItems  </manifest>
  <spine toc="ncx">
$spineItems  </spine>
</package>""",
            )
        }

        tmpFile.publishTo(outputFile)
    }

    // Some catalogs supply WebP or PNG. The OPF and file name declare JPEG.
    private fun jpegCover(bytes: ByteArray): ByteArray? {
        if (bytes.size >= 3 && bytes[0] == (-1).toByte() && bytes[1] == (-40).toByte() && bytes[2] == (-1).toByte()) {
            return bytes
        }
        return try {
            val image = ImageIO.read(bytes.inputStream()) ?: return null
            val rgb = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
            val g = rgb.createGraphics()
            try {
                g.drawImage(image, 0, 0, java.awt.Color.WHITE, null)
            } finally {
                g.dispose()
            }
            val out = ByteArrayOutputStream()
            if (ImageIO.write(rgb, "jpeg", out)) out.toByteArray() else null
        } catch (_: Exception) {
            null // An unreadable optional image must not prevent reading the book.
        }
    }

    private fun writeTextEntry(zip: ZipOutputStream, path: String, content: String) {
        zip.putNextEntry(ZipEntry(path))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun markdownToXhtmlBody(md: String): String {
        val sb = StringBuilder()
        val lines = md.replace("\r\n", "\n").split("\n")
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line == "---" || line == "***" || line == "___" -> sb.append("  <hr/>\n")
                line.startsWith("### ") -> sb.append("  <h3>").append(formatInline(line.drop(4))).append("</h3>\n")
                line.startsWith("## ") -> sb.append("  <h2>").append(formatInline(line.drop(3))).append("</h2>\n")
                line.startsWith("# ") -> sb.append("  <h1>").append(formatInline(line.drop(2))).append("</h1>\n")
                else -> sb.append("  <p>").append(formatInline(line)).append("</p>\n")
            }
        }
        return sb.toString()
    }

    private fun formatInline(text: String): String {
        var s = escapeXml(text)
        s = s.replace(Regex("\\*\\*(.+?)\\*\\*")) { "<strong>${it.groupValues[1]}</strong>" }
        s = s.replace(Regex("\\*(.+?)\\*")) { "<em>${it.groupValues[1]}</em>" }
        return s
    }

    private fun escapeXml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
