package local.mangadl

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ForumSyncTest {
    @get:Rule val tmp = TemporaryFolder()
    private val env = mapOf("MANGA_DL_API_ID" to "1", "MANGA_DL_API_HASH" to "example")

    private class Pipe : Process() {
        val commands = ByteArrayOutputStream()
        val replies = ByteArrayInputStream("5 5 3\ndone\n5 6 3\n6 6 4\ndone\n".toByteArray())
        var stopped = false
        override fun getOutputStream() = commands
        override fun getInputStream() = replies
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = 0
        override fun exitValue() = if (stopped) 0 else throw IllegalThreadStateException()
        override fun destroy() { stopped = true }
    }

    @Test fun startupAndManualCheckShareSession() {
        tmp.root.resolve("state.json").writeText("{}")
        val changes = LinkedBlockingQueue<Boolean>()
        val pipe = Pipe()
        var launches = 0
        ForumSync(tmp.root, env, { "fake" }) { _, _ -> launches++; pipe }.use { sync ->
            sync.watch { changes.put(true) }
            check(sync.status().getBoolean("automatic"))
            check(changes.poll(5, TimeUnit.SECONDS) == true)
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (sync.status().getBoolean("running") && System.nanoTime() < until) Thread.sleep(5)
            sync.start(false)
            check(changes.poll(5, TimeUnit.SECONDS) == true)
            check(launches == 1)
            check(pipe.commands.toString().endsWith("sync\nsync\n"))
        }
        check(pipe.stopped)
    }

    @Test fun automaticOffStillDetectsLocalChanges() {
        ForumSync(tmp.root, env + ("MANGA_DL_AUTO_SYNC" to "0"), { "fake" }).use { sync ->
            sync.watch { error("unexpected scan") }
            check(!sync.status().getBoolean("automatic"))
            val before = sync.revision()
            tmp.root.resolve("state.json").writeText("{}")
            check(before != sync.revision())
        }
    }
}
