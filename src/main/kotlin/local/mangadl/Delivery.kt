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

internal data class Part(val file: File, val index: Int, val total: Int, val offset: Long, val length: Long,
                         private val displayName: String = file.name) {
    val name = if (total == 1) displayName else file.name + ".part%02d".format(index + 1)
    val caption = if (total == 1) "${name.substringBeforeLast('.')} · ${"%.1f".format(file.length() / 1048576.0)} MiB"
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
    // The hosted Bot API can only fetch files up to 20 MB via getFile.
    private val maxFile: Long = 19 * MIB,
    private val partSize: Long = 19 * MIB,
    val parallel: Int = limit("TG_UPLOAD_PARALLEL", 2, 2),
) {
    private val slots = Semaphore(parallel)
    val active get() = parallel - slots.availablePermits

    private suspend fun transmit(target: DeliveryTarget, part: Part, sending: (Boolean) -> Unit): JSONObject? {
        val result = slots.withPermit {
            rate.execute(target.chat, document = true, onFlood = { sending(false) }) {
                sending(true)
                upload(target, part)
            }
        }
        val message = result.optJSONObject("result")
        if (result.optBoolean("ok") && message != null && message.optInt("message_id") > 0) return message
        val code = result.optInt("error_code")
        if (!result.optBoolean("ok") && code in 400..499 && code != 408) {
            if (code != 429) sending(false)
            return null
        }
        error("Entrega incerta de ${part.name}. Confira o tópico antes de usar /enviar.")
    }

    // Each topic has one writer. Never repackage a pending multipart upload or a confirmed chapter.
    suspend fun sendBatch(top: JSONObject, chapters: List<OutgoingChapter>, reserve: Long): Int {
        val first = chapters.first()
        // After a restart, an in-flight bundle may have reached Telegram without its
        // confirmation reaching disk. Replay it automatically (at-least-once delivery).
        // Telegram's Bot API cannot tell us whether the old request was accepted, so a
        // duplicate is possible. The original CBZ files remain the source of truth.
        synchronized(stateLock) {
            val pending = top.optJSONObject("pending")
            val interrupted = pending?.keys()?.asSequence()?.filter { key ->
                pending.optJSONObject(key)?.let {
                    it.optBoolean("sending") && it.optString("job") == first.shipment.job
                } == true
            }?.toList().orEmpty()
            if (interrupted.isNotEmpty()) {
                interrupted.forEach { pending?.remove(it) }
                checkpoint()
            }
        }
        val candidates = synchronized(stateLock) {
            val pending = top.optJSONObject("pending")
            val done = top.optJSONArray("sent")?.objects().orEmpty()
                .filter { it.optString("job") == first.shipment.job }.map { it.optString("key") }.toSet()
            chapters.takeWhile { (shipment, _) ->
                shipment.job == first.shipment.job && pending?.has(shipment.key) != true && shipment.key !in done
            }
        }
        val dir = first.file.parentFile
        val count = if (candidates.size < 2 || dir.usableSpace < reserve + maxFile) 1
            else ChapterBundle.count(candidates, maxFile)
        if (count < 2) return if (send(top, first.shipment, first.file)) 1 else 0
        val items = candidates.take(count)
        val tmp = File.createTempFile(".bundle-", ".tmp", dir)
        try {
            ChapterBundle.write(items, tmp, maxFile)
            val start = first.file.name.substringBefore('_')
            val end = items.last().file.name.substringBefore('_')
            val range = sanitizeFileName("${first.shipment.title} a ${items.last().shipment.title}").take(85)
            val part = Part(tmp, 0, 1, 0, tmp.length(), "$start-${end}_$range.cbz")
            val target = DeliveryTarget(top.getLong("chat"), top.getInt("thread"))
            val pending = synchronized(stateLock) {
                top.optJSONObject("pending") ?: JSONObject().also { top.put("pending", it) }
            }
            // A single Telegram message is the unit of recovery. Mark every member before sending.
            fun sending(active: Boolean) = synchronized(stateLock) {
                for ((shipment, _) in items) {
                    if (active) pending.put(shipment.key, JSONObject().put("sending", true)
                        .put("job", shipment.job).put("file", part.name))
                    else pending.remove(shipment.key)
                }
                checkpoint()
            }
            val message = transmit(target, part, ::sending) ?: return 0
            synchronized(stateLock) {
                val sent = top.optJSONArray("sent") ?: JSONArray().also { top.put("sent", it) }
                val fileId = message.optJSONObject("document")?.optString("file_id").orEmpty()
                items.forEachIndexed { i, (shipment, file) ->
                    sent.put(JSONObject().put("key", shipment.key).put("job", shipment.job).put("file", file.name)
                        .put("chapter", shipment.title).put("number", shipment.number)
                        .put("at", System.currentTimeMillis()).put("bytes", part.length).put("chunk", part.length)
                        .put("slot", i + 1).put("bundle", part.name).put("messageId", message.getInt("message_id"))
                        .put("fileIds", JSONArray().put(fileId)))
                    pending.remove(shipment.key)
                }
                checkpoint()
            }
            return count
        } finally {
            tmp.delete()
        }
    }

    suspend fun send(top: JSONObject, shipment: Shipment, file: File): Boolean {
        val key = shipment.key
        val target = DeliveryTarget(top.getLong("chat"), top.getInt("thread"))
        val size = file.length()
        require(size > 0)
        val newChunk = if (size <= maxFile) size else partSize
        val entry = synchronized(stateLock) {
            val sent = top.optJSONArray("sent") ?: JSONArray().also { top.put("sent", it) }
            if ((0 until sent.length()).any {
                    val row = sent.getJSONObject(it)
                    row.optString("job") == shipment.job && row.optString("key") == key
                }) return true
            val pending = top.optJSONObject("pending") ?: JSONObject().also { top.put("pending", it) }
            val old = pending.optJSONObject(key)
            if (old != null && !(shipment.replay && old.optString("job") != shipment.job)) {
                // A previous process may have stopped after Telegram accepted the
                // request but before it saved the response. Retry instead of asking
                // the owner to resolve every chapter by hand.
                old.put("sending", false)
                check(old.optLong("bytes") == size &&
                    old.optLong("modified") == file.lastModified() && old.optLong("chunk") in 1..size) {
                    "O arquivo pendente mudou desde a tentativa anterior: ${file.name}"
                }
                old
            } else {
                JSONObject().put("job", shipment.job).put("bytes", size).put("modified", file.lastModified())
                    .put("chunk", newChunk).put("file", file.name).put("ids", JSONArray())
                    .also { pending.put(key, it) }
            }
        }
        // In-flight deliveries from earlier versions must keep their original boundaries.
        val chunk = entry.getLong("chunk")
        val total = ((size - 1) / chunk + 1).toInt()
        val ids = entry.getJSONArray("ids")
        val files = synchronized(stateLock) {
            entry.optJSONArray("fileIds") ?: JSONArray().also { entry.put("fileIds", it) }
        }
        check(ids.length() <= total)
        for (i in ids.length() until total) {
            val offset = i * chunk
            val part = Part(file, i, total, offset, minOf(chunk, size - offset))
            fun sending(value: Boolean) = synchronized(stateLock) {
                entry.put("sending", value)
                checkpoint()
            }
            val message = transmit(target, part, ::sending) ?: return false
            synchronized(stateLock) {
                ids.put(message.getInt("message_id"))
                files.put(i, message.optJSONObject("document")?.optString("file_id").orEmpty())
                entry.put("sending", false)
                checkpoint()
            }
        }
        synchronized(stateLock) {
            val row = JSONObject().put("key", key).put("job", shipment.job).put("file", file.name)
                .put("chapter", shipment.title).put("number", shipment.number)
                .put("at", System.currentTimeMillis()).put("bytes", size)
            if (total == 1) row.put("messageId", ids.getInt(0)) else row.put("messageIds", ids)
            row.put("fileIds", files).put("chunk", chunk)
            top.getJSONArray("sent").put(row)
            top.getJSONObject("pending").remove(key)
            checkpoint()
        }
        return true
    }
}
