package sa.nitasi.core.tenancy.web

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Socket

/**
 * HTTP/1.1 written by hand, for the tests of the address. Java's own client will not send a Host
 * header of the test's choosing, nor two of them, nor a request line that names another host;
 * a gateway or an attacker can, so the tests must too.
 */
internal object RawHttp {

    class Response(val status: Int, val headers: Map<String, List<String>>, val body: String) {
        fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
        override fun toString() = "$status $headers $body"
    }

    /** A GET to the core on [port], with [host] as its Host header unless [headerLines] carries its own. */
    fun get(port: Int, host: String?, path: String, vararg headerLines: String, requestTarget: String = path): Response {
        val lines = buildList {
            add("GET $requestTarget HTTP/1.1")
            if (host != null) add("Host: $host")
            addAll(headerLines)
            add("Connection: close")
        }
        return send(port, lines.joinToString("\r\n", postfix = "\r\n\r\n"))
    }

    /** A request with a body, such as a POST, sent as plain text. */
    fun request(port: Int, method: String, host: String?, path: String, body: String, vararg headerLines: String): Response {
        val lines = buildList {
            add("$method $path HTTP/1.1")
            if (host != null) add("Host: $host")
            addAll(headerLines)
            add("Content-Type: text/plain; charset=utf-8")
            add("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}")
            add("Connection: close")
        }
        return send(port, lines.joinToString("\r\n", postfix = "\r\n\r\n") + body)
    }

    fun send(port: Int, request: String): Response =
        Socket("localhost", port).use { socket ->
            socket.soTimeout = 30_000
            socket.getOutputStream().apply { write(request.toByteArray(Charsets.UTF_8)); flush() }
            read(socket.getInputStream())
        }

    private fun read(input: InputStream): Response {
        val all = input.readAllBytes()
        val end = indexOf(all, "\r\n\r\n".toByteArray())
        check(end >= 0) { "No complete response: ${String(all, Charsets.UTF_8)}" }
        val head = String(all, 0, end, Charsets.ISO_8859_1).split("\r\n")
        val status = head.first().split(' ')[1].toInt()
        val headers = head.drop(1).groupBy({ it.substringBefore(':').trim().lowercase() }, { it.substringAfter(':').trim() })
        val rest = all.copyOfRange(end + 4, all.size)
        val body = if (headers["transfer-encoding"]?.any { it.equals("chunked", ignoreCase = true) } == true) dechunk(rest) else rest
        return Response(status, headers, String(body, Charsets.UTF_8))
    }

    private fun dechunk(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var at = 0
        while (true) {
            val lineEnd = indexOf(data, "\r\n".toByteArray(), at)
            val size = String(data, at, lineEnd - at, Charsets.ISO_8859_1).substringBefore(';').trim().toInt(16)
            if (size == 0) return out.toByteArray()
            out.write(data, lineEnd + 2, size)
            at = lineEnd + 2 + size + 2
        }
    }

    private fun indexOf(data: ByteArray, pattern: ByteArray, from: Int = 0): Int {
        for (i in from..data.size - pattern.size) {
            if (pattern.indices.all { data[i + it] == pattern[it] }) return i
        }
        return -1
    }
}
