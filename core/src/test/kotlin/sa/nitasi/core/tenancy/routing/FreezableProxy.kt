package sa.nitasi.core.tenancy.routing

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Stands between the core and a database, for the tests, and can stop passing bytes while it
 * keeps every connection open. That is how a server looks that has stopped answering: no error
 * comes back, so only a time limit ends the wait.
 */
internal class FreezableProxy(private val targetHost: String, private val targetPort: Int) : AutoCloseable {

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()

    val host: String = "127.0.0.1"
    val port: Int get() = server.localPort

    /** While true, nothing passes in either direction. */
    @Volatile
    var frozen = false

    /**
     * Freezes by itself once one connection has sent this many bytes towards the database. A
     * login is a few hundred bytes, so a few thousand lands in the middle of what follows it.
     */
    @Volatile
    var freezeAfterBytesToTheDatabase = Long.MAX_VALUE

    init {
        thread(isDaemon = true, name = "freezable-proxy") {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                try {
                    val database = Socket(targetHost, targetPort)
                    sockets += listOf(client, database)
                    pump(client, database, towardsTheDatabase = true)
                    pump(database, client, towardsTheDatabase = false)
                } catch (_: IOException) {
                    client.close()
                }
            }
        }
    }

    private fun pump(from: Socket, to: Socket, towardsTheDatabase: Boolean) = thread(isDaemon = true, name = "freezable-proxy-pump") {
        val buffer = ByteArray(8192)
        var passed = 0L
        try {
            while (true) {
                val read = from.getInputStream().read(buffer)
                if (read < 0) break
                if (towardsTheDatabase) {
                    passed += read
                    if (passed > freezeAfterBytesToTheDatabase) frozen = true
                }
                // Held, not dropped: the bytes go on once the proxy thaws.
                while (frozen) Thread.sleep(10)
                to.getOutputStream().write(buffer, 0, read)
                to.getOutputStream().flush()
            }
        } catch (_: IOException) {
            // One side closed.
        } catch (_: InterruptedException) {
            // The test is over.
        } finally {
            runCatching { to.close() }
            runCatching { from.close() }
        }
    }

    /** Passes bytes again, and no longer freezes by itself. */
    fun thaw() {
        freezeAfterBytesToTheDatabase = Long.MAX_VALUE
        frozen = false
    }

    override fun close() {
        thaw()
        server.close()
        sockets.forEach { runCatching { it.close() } }
    }
}
