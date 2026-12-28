package local.mangadl

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.io.InputStream
import javax.imageio.stream.FileImageInputStream
import javax.imageio.stream.FileImageOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

enum class CompressionPreset(val id: String, val label: String, val maxWidth: Int, val jpegQuality: Float) {
    NONE("none", "Original (sem compactação)", Int.MAX_VALUE, 1.0f),
    BALANCED("balanced", "Compactado (JPG 82%, máx 1600px)", 1600, 0.82f),
    HIGH("high", "Máxima economia (JPG 70%, máx 1200px)", 1200, 0.70f);

    companion object {
        fun fromId(id: String?): CompressionPreset =
            entries.find { it.id.equals(id, ignoreCase = true) } ?: BALANCED
    }
}

data class CachedPage(val file: File, val originalSize: Long)

object ImageCompressor {
    // Reserva espaço para a imagem de origem, a de destino e os buffers dos codecs.
    private val heap = Runtime.getRuntime().maxMemory()
    private val pixelLimit = minOf(20_000_000L, heap / 32)
    private val byteLimit = minOf(16L * 1024 * 1024, heap / 24)

    /** O cache só pode enxergar uma página depois de a transferência terminar. */
    fun cachePage(
        input: InputStream,
        originalExt: String,
        preset: CompressionPreset,
        dir: File,
        number: Int,
        expectedLength: Long = -1,
    ): CachedPage {
        val raw = File.createTempFile(".page-", ".tmp", dir)
        try {
            val size = raw.outputStream().use { input.copyTo(it, 64 * 1024) }
            check(size > 0 && (expectedLength < 0 || size == expectedLength)) {
                "Página incompleta ($size bytes recebidos, $expectedLength esperados)"
            }
            return finishPage(raw, originalExt, preset, dir, number)
        } finally {
            raw.delete()
        }
    }

    internal fun finishPage(raw: File, originalExt: String, preset: CompressionPreset, dir: File, number: Int): CachedPage {
        val size = raw.length()
        var jpeg: File? = null
        try {
            val base = "%03d".format(number)
            if (preset != CompressionPreset.NONE && size <= byteLimit &&
                !PageEngine.keepOriginal(raw, originalExt, preset)) {
                val candidate = File.createTempFile(".jpg-", ".tmp", dir)
                jpeg = candidate
                if (compress(raw, candidate, preset) && candidate.length() > 0 &&
                    (candidate.length() < size || originalExt.equals("png", ignoreCase = true))) {
                    val target = File(dir, "$base.jpg")
                    candidate.publishTo(target)
                    return CachedPage(target, size)
                }
            }
            val target = File(dir, "$base.$originalExt")
            raw.publishTo(target)
            return CachedPage(target, size)
        } finally {
            raw.delete()
            jpeg?.delete()
        }
    }

    private fun compress(raw: File, jpeg: File, preset: CompressionPreset): Boolean {
        return try {
            val image = toRgb(raw, preset) ?: return false
            val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
            try {
                val param = writer.defaultWriteParam
                param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                param.compressionQuality = preset.jpegQuality
                FileImageOutputStream(jpeg).use { ios ->
                    writer.output = ios
                    writer.write(null, IIOImage(image, null, null), param)
                }
            } finally {
                writer.dispose()
            }
            true
        } catch (_: Exception) {
            false // O leitor não reconheceu a página ou não conseguiu convertê-la. Mantém o original.
        }
    }

    private fun toRgb(raw: File, preset: CompressionPreset): BufferedImage? {
        val img = FileImageInputStream(raw).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.setInput(input, true, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width <= 0 || height <= 0 || width.toLong() * height > pixelLimit) return null
                reader.read(0)
            } finally {
                reader.dispose()
            }
        }
        if (img.width <= preset.maxWidth &&
            (img.type == BufferedImage.TYPE_3BYTE_BGR || img.type == BufferedImage.TYPE_INT_RGB)) return img
        val targetW: Int
        val targetH: Int
        if (img.width > preset.maxWidth) {
            val scale = preset.maxWidth.toDouble() / img.width.toDouble()
            targetW = preset.maxWidth
            targetH = (img.height * scale).toInt().coerceAtLeast(1)
        } else {
            targetW = img.width
            targetH = img.height
        }
        val rgbImage = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
        val g = rgbImage.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, targetW, targetH)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(img, 0, 0, targetW, targetH, null)
        } finally {
            g.dispose()
        }
        return rgbImage
    }
}
