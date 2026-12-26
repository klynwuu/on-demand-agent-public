package dev.r1reborn.agent0.net

import dev.r1reborn.agent0.core.ApiError
import dev.r1reborn.agent0.core.ApiResult
import dev.r1reborn.agent0.core.BridgeApi
import dev.r1reborn.agent0.core.BridgeConfig
import dev.r1reborn.agent0.core.ChunkBody
import dev.r1reborn.agent0.core.EventsPage
import dev.r1reborn.agent0.core.ItemMeta
import dev.r1reborn.agent0.core.ItemStatus
import dev.r1reborn.agent0.core.ItemTranscript
import dev.r1reborn.agent0.core.Protocol
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * r1-bridge over HttpURLConnection. [baseUrl] and [token] are read on every call, so a settings
 * change applies to the next request.
 */
class BridgeHttp(
    private val baseUrl: () -> String,
    private val token: () -> String?,
) : BridgeApi {
    override fun health(): ApiResult<Unit> = call("GET", "/healthz", auth = false) { _, _ -> Unit }

    override fun config(): ApiResult<BridgeConfig> = call("GET", "/v1/config") { _, body ->
        Protocol.parseConfig(body) ?: throw BadBody("config")
    }

    override fun register(meta: ItemMeta): ApiResult<ItemStatus> =
        call("POST", "/v1/items", json = Protocol.itemRegistration(meta)) { _, body ->
            Protocol.parseItemStatus(body) ?: throw BadBody("item")
        }

    override fun putContent(id: String, first: Long, total: Long, body: ChunkBody): ApiResult<Long> {
        val last = first + body.length - 1
        return call(
            "PUT", "/v1/items/${enc(id)}/content", chunk = body,
            headers = mapOf("Content-Range" to "bytes $first-$last/$total"),
        ) { _, text -> Protocol.parseReceived(text) ?: throw BadBody("received_bytes") }
    }

    override fun complete(id: String): ApiResult<ItemStatus> =
        call("POST", "/v1/items/${enc(id)}/complete", json = "{}") { _, body ->
            Protocol.parseItemStatus(body) ?: throw BadBody("item")
        }

    override fun item(id: String): ApiResult<ItemStatus> = call("GET", "/v1/items/${enc(id)}") { _, body ->
        Protocol.parseItemStatus(body) ?: throw BadBody("item")
    }

    override fun postMessage(id: String, botId: String, createdAt: String, text: String?, itemId: String?, attachments: List<String>): ApiResult<Unit> =
        call("POST", "/v1/messages", json = Protocol.messageBody(id, botId, createdAt, text, itemId, attachments)) { _, _ -> Unit }

    /** 200: the transcript; 202 `{"state":"transcribing"}`: null (spec 0.5.0 section 4.1). */
    override fun transcript(id: String): ApiResult<ItemTranscript?> = call("GET", "/v1/items/${enc(id)}/transcript") { code, body ->
        if (code == 202) null else Protocol.parseTranscript(body) ?: throw BadBody("transcript")
    }

    override fun events(after: Long, waitSec: Int): ApiResult<EventsPage> =
        call("GET", "/v1/events?after=$after&wait=${waitSec.coerceIn(0, 25)}", readTimeoutMs = (waitSec + 15) * 1000) { _, body ->
            Protocol.parseEvents(body) ?: throw BadBody("events")
        }

    override fun putCrop(id: String, json: String): ApiResult<Unit> =
        call("PUT", "/v1/items/${enc(id)}/crop", json = json) { _, _ -> Unit }

    override fun speech(id: String, waitSec: Int, out: File): ApiResult<Boolean> {
        val wait = waitSec.coerceIn(0, 25)
        return call(
            "GET", "/v1/messages/${enc(id)}/speech?wait=$wait", readTimeoutMs = (wait + 15) * 1000,
            accept = "audio/mp4, application/json",
            stream = { code, ins, length -> if (code == 200) save(ins, length, out) else ins.use { it.readBytes(); false } },
        ) { _, _ -> false }
    }

    /** Written next to the target and moved in place, so a half file is never played. */
    private fun save(ins: InputStream, length: Long, out: File): Boolean {
        val part = File(out.path + ".part")
        val n = ins.use { i -> part.outputStream().use { o -> i.copyTo(o) } }
        if ((length >= 0 && n != length) || !part.renameTo(out)) {
            part.delete()
            throw IOException("speech not saved: $n of $length bytes")
        }
        return true
    }

    private class BadBody(what: String) : IOException("unexpected response body: $what")

    private fun <T> call(
        method: String,
        path: String,
        auth: Boolean = true,
        json: String? = null,
        chunk: ChunkBody? = null,
        headers: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = 30_000,
        accept: String = "application/json",
        stream: ((Int, InputStream, Long) -> T)? = null,
        parse: (Int, String) -> T,
    ): ApiResult<T> {
        val base = baseUrl().trim().trimEnd('/')
        if (base.isEmpty()) return ApiResult.NetFail("not_configured")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "agent0-r1/1")
                if (auth) token()?.let { setRequestProperty("Authorization", "Bearer $it") }
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            when {
                json != null -> {
                    val bytes = json.toByteArray(Charsets.UTF_8)
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.setFixedLengthStreamingMode(bytes.size)
                    conn.outputStream.use { it.write(bytes) }
                }
                chunk != null -> {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/octet-stream")
                    conn.setFixedLengthStreamingMode(chunk.length)
                    conn.outputStream.use { chunk.writeTo(it) }
                }
            }
            val code = conn.responseCode
            if (code in 200..299 && stream != null) {
                ApiResult.Ok(code, stream(code, conn.inputStream, conn.contentLengthLong))
            } else if (code in 200..299) {
                val body = read(conn.inputStream)
                ApiResult.Ok(code, parse(code, body))
            } else {
                val body = conn.errorStream?.let { read(it) }
                val retryAfter = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                ApiResult.Http(code, if (code == 401) ApiError("unauthorized", null, null) else Protocol.parseError(body).copy(retryAfterS = retryAfter))
            }
        } catch (e: IOException) {
            ApiResult.NetFail(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } catch (e: RuntimeException) {
            ApiResult.NetFail(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } finally {
            conn?.disconnect()
        }
    }

    private fun read(ins: InputStream): String = ins.use { String(it.readBytes(), Charsets.UTF_8) }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
