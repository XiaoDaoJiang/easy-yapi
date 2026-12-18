package com.itangcent.easyapi.core.http

import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class IntelliJHttpClientTest : EasyApiLightCodeInsightFixtureTestCase() {

    fun testGzipJsonIsDecodedBeforeReadingText() {
        val json = """{"errcode":0,"data":[{"name":"分类"}]}"""
        val response = fetch(json.toByteArray(), gzip = true)
        assertEquals(200, response.code)
        assertEquals(json, response.body)
    }

    fun testPlainJsonAndEmptyResponse() {
        assertEquals("{}", fetch("{}".toByteArray()).body)
        val empty = fetch(byteArrayOf(), status = 204)
        assertEquals(204, empty.code)
        assertTrue(empty.body.isNullOrEmpty())
    }

    fun testCompressedLengthDoesNotKeepLargeDecodedFilesInMemory() {
        val size = ResponseBody.MAX_IN_MEMORY_BYTES + 1
        val response = fetch(ByteArray(size.toInt()), gzip = true, type = "application/octet-stream")
        val file = response.responseBody as ResponseBody.File
        try {
            assertEquals(size, Files.size(file.path))
        } finally {
            Files.deleteIfExists(file.path)
        }
    }

    private fun fetch(
        data: ByteArray,
        gzip: Boolean = false,
        type: String = "application/json",
        status: Int = 200
    ): HttpResponse {
        val payload = if (gzip) {
            val buffer = ByteArrayOutputStream()
            GZIPOutputStream(buffer).use { it.write(data) }
            buffer.toByteArray()
        } else data
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                it.responseHeaders.set("Content-Type", type)
                if (gzip) it.responseHeaders.set("Content-Encoding", "gzip")
                it.sendResponseHeaders(status, if (status == 204) -1L else payload.size.toLong())
                if (payload.isNotEmpty()) it.responseBody.write(payload)
            }
        }
        server.start()
        return try {
            runBlocking {
                IntelliJHttpClient().execute(HttpRequest("http://127.0.0.1:${server.address.port}/"))
            }
        } finally {
            server.stop(0)
        }
    }
}
