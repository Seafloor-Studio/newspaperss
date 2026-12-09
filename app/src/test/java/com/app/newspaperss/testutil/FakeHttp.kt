package com.app.newspaperss.testutil

import com.app.newspaperss.core.net.HttpBytes
import com.app.newspaperss.core.net.DownloadHead
import com.app.newspaperss.core.net.HttpClient
import com.app.newspaperss.core.net.HttpDownload
import com.app.newspaperss.core.net.HttpRange
import com.app.newspaperss.core.net.HttpResponse
import java.io.IOException

class FakeHttp : HttpClient {
    /** url -> (status, body); a missing url is a 404. */
    val pages = mutableMapOf<String, Pair<Int, String>>()
    val unreachable = mutableSetOf<String>()
    /** Feed urls whose [pages] are only the start of a feed over the size limit, as [getFeed] marks one. */
    val cutShort = mutableSetOf<String>()
    /** Urls whose POSTs time out, as OkHttp reports a slow server. */
    val timingOut = mutableSetOf<String>()
    /** Runs after the request is "sent" and before the response returns, to simulate edits made meanwhile. */
    var beforeResponse: suspend (url: String) -> Unit = {}

    /** url -> (content type, bytes) for [getBytes]; a missing url is a 404. */
    val files = mutableMapOf<String, Pair<String?, ByteArray>>()
    /** The headers each [getBytes] call sent, by url. */
    val bytesRequests = mutableMapOf<String, Map<String, String>>()

    /** Answers [postJson] with (status, body); by default every POST is a 404. */
    var onPost: suspend (url: String, body: String) -> Pair<Int, String> = { _, _ -> 404 to "" }

    /** The Content-Type [get] answers with, by url; none unless set. */
    val contentTypes = mutableMapOf<String, String>()

    fun page(url: String, body: String, code: Int = 200) { pages[url] = code to body }

    override suspend fun postJson(url: String, body: String): HttpResponse {
        if (url in unreachable) throw IOException("unreachable")
        if (url in timingOut) throw java.net.SocketTimeoutException("timeout")
        val (code, reply) = onPost(url, body)
        return HttpResponse(code, url, "application/json", reply)
    }

    /** Urls whose body is over the client's limit, by the Content-Type they claim, as [get] throws for them. */
    val tooLarge = mutableMapOf<String, String?>()

    override suspend fun get(url: String): HttpResponse {
        if (url in unreachable) throw IOException("unreachable")
        if (url in tooLarge) throw com.app.newspaperss.core.net.TooLargeException(tooLarge[url])
        beforeResponse(url)
        val (code, body) = pages[url] ?: (404 to "")
        return HttpResponse(code, url, contentTypes[url], body)
    }

    override suspend fun getFeed(url: String): HttpResponse {
        val response = get(url)
        return if (url in cutShort) HttpResponse(response.code, response.finalUrl, response.contentType, response.body, truncated = true) else response
    }

    /** Urls whose server sends the whole file whatever range [getRange] asks for. */
    val ignoresRanges = mutableSetOf<String>()
    /** The file size [getRange] claims, by url, where it isn't the file's own. */
    val claimedSizes = mutableMapOf<String, Long>()
    /** Each [getRange] asked for, as (url, from). */
    val ranges = mutableListOf<Pair<String, Long>>()

    /** Serves [files] in part, as a server that honours ranges does unless the url is in [ignoresRanges]. */
    override suspend fun getRange(url: String, from: Long, length: Int): HttpRange {
        ranges += url to from
        if (url in unreachable) throw IOException("unreachable")
        val (_, bytes) = files[url] ?: return HttpRange(404, 0, null, ByteArray(0))
        val start = if (url in ignoresRanges) 0 else from.toInt().coerceAtMost(bytes.size)
        return HttpRange(if (url in ignoresRanges) 200 else 206, start.toLong(), claimedSizes[url] ?: bytes.size.toLong(), bytes.copyOfRange(start, minOf(bytes.size, start + length)))
    }

    /** Each [download] asked for. */
    val downloads = mutableListOf<String>()

    /** Writes the file in [files] for [url], if [accept] takes it; a missing url is a 404. */
    override suspend fun download(url: String, into: java.io.File, validator: String?, maxBytes: Long, accept: (DownloadHead) -> Boolean): HttpDownload {
        downloads += url
        if (url in unreachable) throw IOException("unreachable")
        beforeResponse(url)
        val (type, bytes) = files[url] ?: return HttpDownload(404, saved = false)
        if (bytes.size > maxBytes) return HttpDownload(200, saved = false, tooLarge = true)
        if (!accept(DownloadHead(type, bytes.size.toLong(), null))) return HttpDownload(200, saved = false)
        into.writeBytes(bytes)
        return HttpDownload(200, saved = true)
    }

    override suspend fun getBytes(url: String, headers: Map<String, String>): HttpBytes {
        bytesRequests[url] = headers
        if (url in unreachable) throw IOException("unreachable")
        beforeResponse(url)
        val (type, bytes) = files[url] ?: return HttpBytes(404, null, ByteArray(0))
        return HttpBytes(200, type, bytes)
    }
}

fun rss(title: String, vararg items: Pair<String, String>) = buildString {
    append("<rss version=\"2.0\"><channel><title>").append(title).append("</title><link>https://example.com/</link>")
    items.forEach { (guid, itemTitle) ->
        append("<item><title>").append(itemTitle).append("</title><link>https://example.com/").append(guid)
            .append("</link><guid>").append(guid).append("</guid><description>Body of ").append(itemTitle).append("</description></item>")
    }
    append("</channel></rss>")
}
