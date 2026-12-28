package local.mangadl

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

internal fun chapterKey(source: String, item: IndexedChapter): String {
    val ch = item.chapter
    val id = if (ch.id != 0L) ch.id.toString() else ch.url.ifBlank { "index-${item.orderIndex}" }
    return "$source:$id"
}

internal data class Part(val file: File, val index: Int, val total: Int, val offset: Long, val length: Long) {
    val name = if (total == 1) file.name else file.name + ".part%02d".format(index + 1)
    val caption = if (total == 1) "${file.nameWithoutExtension} · ${"%.1f".format(file.length() / 1048576.0)} MiB"
        else "Parte ${index + 1}/$total de ${file.name}"

    // Stream a range of the immutable original. No duplicate part files on the VM.
    fun body() = object : RequestBody() {
        override fun isOneShot() = true
        override fun contentType() = "application/octet-stream".toMediaType()
        override fun contentLength() = length
        override fun writeTo(sink: BufferedSink) {
            RandomAccessFile(file, "r").use { input ->
                input.seek(offset)
                val buffer = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0) {
                    val size = minOf(buffer.size.toLong(), remaining).toInt()
                    input.readFully(buffer, 0, size)
                    sink.write(buffer, 0, size)
                    remaining -= size
                }
            }
        }
    }
}

internal data class Shipment(val job: String, val key: String, val title: String, val number: Double,
                             val replay: Boolean = false)

/** Checkpoint a part before its HTTP request and immediately after confirmation.
 * A transport error cannot tell us if Telegram accepted the file. Never blindly retry it. */
internal class Delivery(
    private val stateLock: Any,
    private val checkpoint: () -> Unit,
    private val rate: TelegramRate,
    private val upload: (DeliveryTarget, Part) -> JSONObject,
    private val maxFile: Long = 49 * MIB,
    private val partSize: Long = 45 * MIB,
    val parallel: Int = limit("TG_UPLOAD_PARALLEL", 1, 2),
) {
    private val slots = Semaphore(parallel)
    val active get() = parallel - slots.availablePermits

    suspend fun send(top: JSONObject, shipment: Shipment, file: File): Boolean {
        val key = shipment.key
        val target = DeliveryTarget(top.getLong("chat"), top.getInt("thread"))
        val size = file.length()
        require(size > 0)
        val chunk = if (size <= maxFile) size else partSize
        val total = ((size - 1) / chunk + 1).toInt()
        val entry = synchronized(stateLock) {
            val sent = top.optJSONArray("sent") ?: JSONArray().also { top.put("sent", it) }
            if ((0 until sent.length()).any {
                    val row = sent.getJSONObject(it)
                    row.optString("job") == shipment.job && row.optString("key") == key
                }) return true
            val pending = top.optJSONObject("pending") ?: JSONObject().also { top.put("pending", it) }
            val old = pending.optJSONObject(key)
            if (old != null && !(shipment.replay && old.optString("job") != shipment.job)) {
                check(!old.optBoolean("sending") && old.optLong("bytes") == size &&
                    old.optLong("modified") == file.lastModified() && old.optLong("chunk") == chunk) {
                    "Confira a entrega de ${file.name} no Telegram antes de pedir um reenvio explícito"
                }
                old
            } else {
                JSONObject().put("job", shipment.job).put("bytes", size).put("modified", file.lastModified())
                    .put("chunk", chunk).put("file", file.name).put("ids", JSONArray())
                    .also { pending.put(key, it) }
            }
        }
        val ids = entry.getJSONArray("ids")
        check(ids.length() <= total)
        for (i in ids.length() until total) {
            val offset = i * chunk
            val part = Part(file, i, total, offset, minOf(chunk, size - offset))
            fun sending(value: Boolean) = synchronized(stateLock) {
                entry.put("sending", value)
                checkpoint()
            }
            val result = slots.withPermit {
                rate.execute(target.chat, document = true, onFlood = { sending(false) }) {
                    sending(true)
                    upload(target, part)
                }
            }
            val id = result.optJSONObject("result")?.optInt("message_id", 0) ?: 0
            if (!result.optBoolean("ok") || id <= 0) {
                val code = result.optInt("error_code")
                if (!result.optBoolean("ok") && code in 400..499 && code != 408) {
                    sending(false)
                    return false
                }
                error("Entrega incerta de ${part.name}. Confira o tópico antes de usar /enviar.")
            }
            synchronized(stateLock) {
                ids.put(id)
                entry.put("sending", false)
                checkpoint()
            }
        }
        synchronized(stateLock) {
            val row = JSONObject().put("key", key).put("job", shipment.job).put("file", file.name)
                .put("chapter", shipment.title).put("number", shipment.number)
                .put("at", System.currentTimeMillis()).put("bytes", size)
            if (total == 1) row.put("messageId", ids.getInt(0)) else row.put("messageIds", ids)
            top.getJSONArray("sent").put(row)
            top.getJSONObject("pending").remove(key)
            checkpoint()
        }
        return true
    }
}
