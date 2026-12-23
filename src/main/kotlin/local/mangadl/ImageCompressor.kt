package local.mangadl

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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

data class ProcessedImage(
    val ext: String,
    val bytes: ByteArray,
    val originalSize: Long,
)

object ImageCompressor {
    fun process(rawBytes: ByteArray, originalExt: String, preset: CompressionPreset): ProcessedImage {
        val origSize = rawBytes.size.toLong()
        if (preset == CompressionPreset.NONE) {
            return ProcessedImage(originalExt, rawBytes, origSize)
        }

        return try {
            val img = ImageIO.read(ByteArrayInputStream(rawBytes))
                ?: return ProcessedImage(originalExt, rawBytes, origSize)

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

            val baos = ByteArrayOutputStream()
            val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
            try {
                val param = writer.defaultWriteParam
                if (param.canWriteCompressed()) {
                    param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    param.compressionQuality = preset.jpegQuality
                }
                ImageIO.createImageOutputStream(baos).use { ios ->
                    writer.output = ios
                    writer.write(null, IIOImage(rgbImage, null, null), param)
                }
            } finally {
                writer.dispose()
            }

            val compressed = baos.toByteArray()
            if (compressed.size < rawBytes.size || originalExt.equals("png", ignoreCase = true)) {
                ProcessedImage("jpg", compressed, origSize)
            } else {
                ProcessedImage(originalExt, rawBytes, origSize)
            }
        } catch (_: Exception) {
            ProcessedImage(originalExt, rawBytes, origSize)
        }
    }
}
