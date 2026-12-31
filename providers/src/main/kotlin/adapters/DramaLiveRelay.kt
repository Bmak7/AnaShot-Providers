package adapters

import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Loopback HLS relay for v2 hosts, which have no URL-replacement capability. No player API changes. */
internal object DramaLiveRelay {
    private const val IDLE_MS = 10 * 60_000L
    private class Session(val origin: HttpUrl, val headers: Map<String, String>, val swaps: Map<String, String>, val http: OkHttpClient) {
        var touched = System.currentTimeMillis()
        val paths = mutableMapOf<String, String>()
    }
    private data class Resource(val session: Session, val url: HttpUrl, var touched: Long = System.currentTimeMillis())
    private val resources = linkedMapOf<String, Resource>()
    private var listener: ServerSocket? = null

    @Synchronized fun register(url: HttpUrl, headers: Map<String, String>, swaps: JSONObject, client: OkHttpClient): String {
        cleanup()
        check(resources.values.map { it.session }.distinct().size < 64) { "Too many active DramaLive streams" }
        val server = listener ?: ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).also {
            it.soTimeout = 5000
            listener = it
            start(it)
        }
        val rules = swaps.keys().asSequence().filter { it.isNotEmpty() }.associateWith { swaps.getString(it) }
        require(rules.size <= 32 && rules.all { it.key.length <= 256 && it.value.length <= 256 })
        val transport = client.newBuilder().followRedirects(false).followSslRedirects(false)
            .callTimeout(30, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        return route(Resource(Session(url, headers, rules, transport), url), server.localPort)
    }

    @Synchronized private fun route(resource: Resource, port: Int): String {
        cleanup()
        val path = resource.session.paths[resource.url.toString()]?.also { resources[it]?.touched = System.currentTimeMillis() } ?: run {
            if (resources.size >= 4096) throw IOException("DramaLive relay capacity exceeded")
            val token = "/" + UUID.randomUUID().toString().replace("-", "")
            resources[token] = resource
            resource.session.paths[resource.url.toString()] = token
            token
        }
        return "http://127.0.0.1:$port$path"
    }

    @Synchronized private fun cleanup() {
        val expired = System.currentTimeMillis() - IDLE_MS
        val iterator = resources.entries.iterator()
        while (iterator.hasNext()) {
            val (path, resource) = iterator.next()
            if (resource.session.touched < expired || resource.touched < expired) {
                resource.session.paths.remove(resource.url.toString(), path)
                iterator.remove()
            }
        }
    }

    private fun start(server: ServerSocket) {
        val workers = ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16), { job ->
            Thread(job, "DramaLive relay request").apply { isDaemon = true }
        })
        Thread({
            try {
                while (!server.isClosed) {
                    try {
                        val socket = server.accept()
                        try { workers.execute { socket.use { serve(it, server.localPort) } } }
                        catch (_: RejectedExecutionException) { socket.close() }
                    } catch (_: SocketTimeoutException) {
                        synchronized(this) {
                            cleanup()
                            if (resources.isEmpty() && listener === server) {
                                listener = null
                                server.close()
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // Closing the listener ends its lifetime; later resolve calls create a new owner.
            } finally {
                synchronized(this) { if (listener === server) listener = null }
                server.close()
                workers.shutdown()
            }
        }, "DramaLive relay listener").apply { isDaemon = true; start() }
    }

    private fun serve(socket: Socket, port: Int) {
        socket.soTimeout = 10_000
        val output = BufferedOutputStream(socket.getOutputStream())
        var committed = false
        try {
            val input = socket.getInputStream()
            // Read only the bounded request headers; never buffer a segment in memory.
            val head = java.io.ByteArrayOutputStream()
            var tail = 0
            while (head.size() < 16 * 1024) {
                val b = input.read()
                if (b < 0) return
                head.write(b)
                tail = (tail shl 8) or b
                if (tail == 0x0d0a0d0a) break
            }
            if (tail != 0x0d0a0d0a) return reply(output, 431)
            val lines = head.toString("ISO-8859-1").split("\r\n")
            val request = lines.first().split(' ')
            if (request.size != 3 || request[0] !in setOf("GET", "HEAD")) return reply(output, 405)
            val resource = synchronized(this) {
                resources[request[1]]?.also {
                    it.touched = System.currentTimeMillis()
                    it.session.touched = it.touched
                }
            } ?: return reply(output, 404)
            val range = lines.drop(1).firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
            if (range != null && !range.matches(Regex("bytes=[0-9]*-[0-9]*"))) return reply(output, 416)
            fetch(resource, request[0], range).use { response ->
                val body = response.body ?: return reply(output, 502)
                val source = body.source()
                val prefix = if (request[0] == "GET" && response.isSuccessful) {
                    source.request(16)
                    source.buffer.clone().readUtf8(minOf(16L, source.buffer.size)).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
                } else ""
                val playlist = prefix.startsWith("#EXTM3U")
                val data = if (playlist) {
                    if (source.request(1024L * 1024 + 1)) throw IOException("DramaLive playlist too large")
                    rewrite(source.readUtf8(), response.request.url, resource.session, port).toByteArray(Charsets.UTF_8)
                } else null
                val headers = linkedMapOf<String, String>()
                headers["Content-Type"] = if (playlist) "application/vnd.apple.mpegurl" else body.contentType()?.toString() ?: "application/octet-stream"
                if (data != null) headers["Content-Length"] = data.size.toString()
                else if (request[0] == "HEAD") response.header("Content-Length")?.let { headers["Content-Length"] = it }
                else if (body.contentLength() >= 0) headers["Content-Length"] = body.contentLength().toString()
                for (name in listOf("Content-Range", "Accept-Ranges")) response.header(name)?.let { headers[name] = it }
                writeHead(output, response.code, headers)
                committed = true
                if (request[0] == "GET") {
                    if (data != null) output.write(data)
                    else {
                        val buffer = ByteArray(64 * 1024)
                        val stream = source.inputStream()
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
                output.flush()
            }
        } catch (_: Exception) {
            // A failed transfer closes the response so the player can retry or resolve another server.
            if (!committed) runCatching { reply(output, 502) }
        }
    }

    private fun fetch(resource: Resource, method: String, range: String?): okhttp3.Response {
        var url = resource.url
        repeat(6) {
            val request = Request.Builder().url(url).method(method, null)
            resource.session.headers.forEach { (name, value) ->
                val origin = resource.session.origin
                val sameOrigin = url.host == origin.host && url.scheme == origin.scheme && url.port == origin.port
                if (name.lowercase() !in setOf("cookie", "authorization") || sameOrigin) request.header(name, value)
            }
            range?.let { request.header("Range", it) }
            val response = resource.session.http.newCall(request.build()).execute()
            if (response.code !in setOf(301, 302, 303, 307, 308)) return response
            val next = response.header("Location")?.let(url::resolve)
            response.close()
            if (next == null || next.username.isNotEmpty() || next.password.isNotEmpty() || (url.isHttps && !next.isHttps)) {
                throw IOException("Invalid DramaLive redirect")
            }
            url = next
        }
        throw IOException("DramaLive redirect limit exceeded")
    }

    private fun rewrite(text: String, base: HttpUrl, session: Session, port: Int): String {
        fun address(raw: String): String {
            var target = base.resolve(raw)?.toString() ?: throw IOException("Invalid playlist URL")
            session.swaps.forEach { (from, to) -> target = target.replace(from, to) }
            val url = target.toHttpUrlOrNull() ?: throw IOException("Invalid playlist URL")
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) throw IOException("Invalid playlist credentials")
            return route(Resource(session, url), port)
        }
        val attribute = Regex("URI=\"([^\"]+)\"")
        return text.lineSequence().joinToString("\n") { line ->
            when {
                line.trim().isEmpty() -> line
                line.trimStart().startsWith('#') -> attribute.replace(line) { "URI=\"${address(it.groupValues[1])}\"" }
                else -> address(line.trim())
            }
        }
    }

    private fun writeHead(output: BufferedOutputStream, code: Int, headers: Map<String, String> = emptyMap()) {
        val head = buildString {
            append("HTTP/1.1 $code Response\r\nConnection: close\r\nCache-Control: no-store\r\n")
            headers.forEach { (key, value) -> append("$key: $value\r\n") }
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
    }
    private fun reply(output: BufferedOutputStream, code: Int) { writeHead(output, code, mapOf("Content-Length" to "0")); output.flush() }

    @Synchronized internal fun close() {
        listener?.close()
        listener = null
        resources.clear()
    }
}
