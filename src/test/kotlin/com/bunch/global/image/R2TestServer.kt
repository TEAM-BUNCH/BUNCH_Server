package com.bunch.global.image

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** A local S3 wire stub. It intentionally never records Authorization or query strings. */
class R2TestServer(
    private val concurrentPutFailure: ((Request) -> Boolean)? = null
) : AutoCloseable {
    data class Request(
        val method: String,
        val path: String,
        val body: ByteArray,
        val cacheControl: String?,
        val contentType: String?
    )

    data class StoredObject(
        val body: ByteArray,
        val contentType: String?
    )

    val requests = Collections.synchronizedList(mutableListOf<Request>())
    val objects = ConcurrentHashMap<String, StoredObject>()
    var onPut: () -> Unit = {}
    var failPuts = false
    var failThumbnail = false
    var failDeletes = false
    var failHeads = false
    var failGets = false

    private val handlers = concurrentPutFailure?.let { Executors.newVirtualThreadPerTaskExecutor() }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        handlers?.let { executor = it }
        createContext("/") { exchange ->
            val request = Request(
                exchange.requestMethod,
                exchange.requestURI.path,
                exchange.requestBody.readBytes(),
                exchange.requestHeaders.getFirst("Cache-Control"),
                exchange.requestHeaders.getFirst("Content-Type")
            )
            requests.add(request)
            val putFailed = request.method == "PUT" && concurrentPutFailure?.invoke(request) == true
            if (request.method == "PUT") onPut()
            val isThumbnail = request.path.endsWith("thumbnail.jpg") || request.path.endsWith("thumbnail.webp")
            val fail = putFailed || (request.method == "PUT" && (failPuts || (failThumbnail && isThumbnail))) ||
                (request.method == "DELETE" && failDeletes) ||
                (request.method == "HEAD" && failHeads) ||
                (request.method == "GET" && failGets)
            if (fail) {
                val body = "<Error><Code>AccessDenied</Code></Error>".toByteArray()
                val length = if (request.method == "HEAD") -1L else body.size.toLong()
                exchange.sendResponseHeaders(403, length)
                if (request.method != "HEAD") {
                    exchange.responseBody.use { it.write(body) }
                }
            } else {
                when (request.method) {
                    "PUT" -> {
                        objects[request.path] = StoredObject(request.body, request.contentType)
                        exchange.responseHeaders.add("ETag", "\"test\"")
                        exchange.sendResponseHeaders(200, -1)
                    }
                    "DELETE" -> {
                        objects.remove(request.path)
                        exchange.responseHeaders.add("ETag", "\"test\"")
                        exchange.sendResponseHeaders(204, -1)
                    }
                    "HEAD" -> {
                        val stored = objects[request.path]
                        if (stored == null) {
                            exchange.sendResponseHeaders(404, -1)
                        } else {
                            stored.contentType?.let { exchange.responseHeaders.set("Content-Type", it) }
                            exchange.responseHeaders.set("Content-Length", stored.body.size.toString())
                            exchange.responseHeaders.add("ETag", "\"test\"")
                            exchange.sendResponseHeaders(200, -1)
                        }
                    }
                    "GET" -> {
                        val stored = objects[request.path]
                        if (stored == null) {
                            val body = "<Error><Code>NoSuchKey</Code></Error>".toByteArray()
                            exchange.sendResponseHeaders(404, body.size.toLong())
                            exchange.responseBody.use { it.write(body) }
                        } else {
                            stored.contentType?.let { exchange.responseHeaders.set("Content-Type", it) }
                            exchange.responseHeaders.add("ETag", "\"test\"")
                            exchange.sendResponseHeaders(200, stored.body.size.toLong())
                            exchange.responseBody.use { it.write(stored.body) }
                        }
                    }
                    else -> {
                        exchange.responseHeaders.add("ETag", "\"test\"")
                        exchange.sendResponseHeaders(200, -1)
                    }
                }
            }
            exchange.close()
        }
        start()
    }
    val endpoint = "http://127.0.0.1:${server.address.port}"
    val storage = R2ObjectStorage(endpoint, "bunch-test", "test-key", "test-secret")

    override fun close() {
        storage.close()
        server.stop(0)
        handlers?.close()
    }
}
