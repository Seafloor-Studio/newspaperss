package com.app.newspaperss.core.net

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

class HttpResponse(
    val code: Int,
    /** Where the request ended up after redirects. */
    val finalUrl: String,
    val contentType: String?,
    val body: String,
    /** The body is only the start of a longer one: see [HttpClient.getFeed]. */
    val truncated: Boolean = false,
    /** The response's headers, names as the server sent them; a name can come more than once. */
    val headers: List<Pair<String, String>> = emptyList(),
) {
    val isSuccessful get() = code in 200..299
}

/**
 * Part of a file: [body] starts at byte [from] of it ([from] is 0 if the server sent the file from
 * its start, ignoring the range asked for), and the file is [total] bytes long, if the server said.
 */
class HttpRange(val code: Int, val from: Long, val total: Long?, val body: ByteArray) {
    val isSuccessful get() = code in 200..299
}

class HttpBytes(
    val code: Int,
    val contentType: String?,
    val body: ByteArray,
) {
    val isSuccessful get() = code in 200..299
}

/** What a server says ahead of a file it's about to send: enough to refuse it unread. */
class DownloadHead(
    val contentType: String?,
    /** The whole file's size, if the server said. */
    val length: Long?,
    /**
     * What a later request hands back to be sent only the rest of this same file; null if the
     * server gave nothing to be sure by. Only an exact name for these bytes and their count will
     * do: a date, or a name for "much the same file", is shared by versions of an episode that
     * differ in length (other adverts), and the rest of one would be joined to the start of another.
     */
    val validator: String?,
)

/**
 * How [HttpClient.download] ended: [saved] with the whole file written, else why not. With
 * [startOver] the answer wasn't one to build on (not the rest of the file asked for, or not the
 * file's own bytes): what arrived before is to be thrown away. Otherwise, not saved and not
 * [tooLarge] is an error status in [code], or with a 2xx, a file the caller refused.
 */
class HttpDownload(val code: Int, val saved: Boolean, val tooLarge: Boolean = false, val startOver: Boolean = false)

interface HttpClient {
    /** Fetches [url]; throws IOException on network failure, never on an HTTP error status. */
    suspend fun get(url: String): HttpResponse

    /**
     * Fetches a feed at [url] like [get], except that one over the size limit comes back cut
     * short, marked [HttpResponse.truncated], rather than refused: some sites put every post they
     * ever wrote in one feed, newest first, so its start is all an app needs.
     */
    suspend fun getFeed(url: String): HttpResponse = get(url)

    /**
     * Fetches [url] as raw bytes, for images, sending [headers] as well; throws IOException on
     * network failure or a body over the implementation's image size limit, never on an HTTP error status.
     */
    suspend fun getBytes(url: String, headers: Map<String, String> = emptyMap()): HttpBytes

    /**
     * POSTs [body] as JSON to [url]; throws IOException on network failure, never on an HTTP error
     * status. Redirects are not followed: a 3xx comes back as is, with its Location as `finalUrl`.
     */
    suspend fun postJson(url: String, body: String): HttpResponse

    /**
     * Up to [length] bytes of [url] from byte [from], for reading an audio file's header without
     * downloading the file; throws IOException on network failure, never on an HTTP error status.
     */
    suspend fun getRange(url: String, from: Long, length: Int): HttpRange = throw IOException("Ranges aren't supported here.")

    /**
     * Writes the file at [url] to [into], never holding it in memory: for files of any size, up to
     * [maxBytes]. [accept] sees what the server said first and can refuse the file before any of
     * it is written. Throws IOException on a network failure or a body cut short, leaving what
     * arrived in [into], and when [into] is deleted meanwhile, which stops the transfer; never on
     * an HTTP error status.
     *
     * With [validator], the [DownloadHead.validator] an earlier, interrupted try was given, only
     * the bytes [into] doesn't have yet are asked for, and only if the file hasn't changed since:
     * otherwise the server sends all of it and [into] is written from its start.
     */
    suspend fun download(url: String, into: File, validator: String? = null, maxBytes: Long, accept: (DownloadHead) -> Boolean = { true }): HttpDownload =
        throw IOException("Downloads aren't supported here.")
}

/** A body over [OkHttpHttpClient.MAX_BYTES], and what the server said it was: a video, a big file. */
class TooLargeException(val contentType: String?) : IOException("Too large to be a feed or an article.")

class OkHttpHttpClient(
    private val client: OkHttpClient = defaultClient(),
) : HttpClient {
    // Images get a shorter deadline: an article can have 20, and one slow image host
    // mustn't push a whole edition past WorkManager's ten-minute limit.
    // No cache for images: a few would push every feed out of it, and each is fetched once anyway.
    private val imageClient = client.newBuilder().callTimeout(20, TimeUnit.SECONDS).cache(null).build()
    // Short: a few kilobytes of an audio file, read while a finished edition waits to go out.
    private val rangeClient = client.newBuilder().callTimeout(10, TimeUnit.SECONDS).cache(null).build()

    // No deadline for the whole of it, which a large file on a slow connection would pass: the
    // read timeout still ends one that stalls. No cache: one episode would push every feed out.
    private val downloadClient = client.newBuilder().callTimeout(0, TimeUnit.SECONDS).cache(null).build()

    // A POST carries credentials (tt-rss logins). OkHttp re-sends the body on a 307/308, to any
    // host and even from https to http, so redirects are handed back to the caller instead.
    private val postClient = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    // max-age=0: always ask the server, if only "not modified?". Otherwise OkHttp serves anything it
    // judges fresh (max-age, or a guess from Last-Modified) without a request, and a sync misses new
    // posts. Not no-cache, which in OkHttp skips the cache and its validators altogether.
    override suspend fun get(url: String): HttpResponse = text(request(url, emptyMap()) { cacheControl(REVALIDATE) })

    override suspend fun getFeed(url: String): HttpResponse = text(request(url, emptyMap()) { cacheControl(REVALIDATE) }, truncate = true)

    override suspend fun postJson(url: String, body: String): HttpResponse =
        text(request(url, emptyMap()) { post(body.toRequestBody(JSON)) }, postClient)

    // On IO throughout: closing a response it didn't read to the end reads the rest off the network.
    private suspend fun text(request: Request, via: OkHttpClient = client, truncate: Boolean = false): HttpResponse = withContext(Dispatchers.IO) {
        val call = via.newCall(request)
        call.await().use { r ->
            if (r.isRedirect) {
                val location = r.header("Location")?.let { r.request.url.resolve(it)?.toString() } ?: r.request.url.toString()
                return@use HttpResponse(r.code, location, r.header("Content-Type"), "", headers = r.headers.toList())
            }
            val source = r.body.source()
            // Someone may paste a link to a video or a huge file; don't read it all into memory.
            val tooLarge = source.request(MAX_BYTES + 1)
            if (tooLarge && !truncate) throw TooLargeException(r.header("Content-Type"))
            val bytes = if (tooLarge) source.readByteArray(MAX_BYTES) else source.readByteArray()
            // Cancelled, not just closed: closing reads the rest to store the whole of it in the
            // cache, more than the cache holds, which would push every other feed out of it.
            if (tooLarge) call.cancel()
            HttpResponse(r.code, r.request.url.toString(), r.header("Content-Type"), decode(bytes, r.body.contentType()?.charset()), truncated = tooLarge, headers = r.headers.toList())
        }
    }

    override suspend fun getRange(url: String, from: Long, length: Int): HttpRange = withContext(Dispatchers.IO) {
        rangeClient.newCall(request(url, mapOf("Range" to "bytes=$from-${from + length - 1}"))).await().use { r ->
            // Read no further than asked: a server that ignores the range sends the whole file.
            val source = r.body.source()
            source.request(length.toLong())
            val body = source.buffer.let { it.readByteArray(minOf(it.size, length.toLong())) }
            // Where the part sent starts may not be where it was asked to.
            val range = r.header("Content-Range")?.let(CONTENT_RANGE::find)
            if (r.code == 206 && range != null) {
                HttpRange(r.code, range.groupValues[1].toLong(), range.groupValues[2].toLongOrNull(), body)
            } else {
                HttpRange(r.code, 0, r.body.contentLength().takeIf { it >= 0 && r.code == 200 }, body)
            }
        }
    }

    override suspend fun download(url: String, into: File, validator: String?, maxBytes: Long, accept: (DownloadHead) -> Boolean): HttpDownload = withContext(Dispatchers.IO) {
        val resume = validator?.let(::resumeFrom)?.takeIf { into.length() in 1 until it.length }
        val have = if (resume != null) into.length() else 0L
        // Not gzipped on the way: the rest of a file is asked for by its own bytes.
        val headers = mapOf("Accept-Encoding" to "identity") +
            if (resume != null) mapOf("Range" to "bytes=$have-", "If-Range" to resume.etag) else emptyMap()
        val call = downloadClient.newCall(request(url, headers))
        coroutineScope {
            // A read blocked on the network doesn't see the coroutine cancelled: closing the
            // connection ends it now, not at its timeout. Started at once, so a cancellation that
            // comes before it would have been dispatched isn't missed.
            val watch = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
            try {
                call.await().use { r -> save(r, call, into, resume, maxBytes, accept) }
            } catch (e: IOException) {
                // The connection closed under a read because the coroutine was cancelled: that, not a network failure.
                ensureActive()
                throw e
            } finally {
                watch.cancel()
            }
        }
    }

    private suspend fun save(r: Response, call: Call, into: File, resume: Resume?, maxBytes: Long, accept: (DownloadHead) -> Boolean): HttpDownload {
        if (!r.isSuccessful) return HttpDownload(r.code, saved = false)
        // Sent packed though asked not to: saved as it is, it wouldn't play, and its bytes aren't the file's to count or carry on from.
        // Only the codings that pack: some servers leave a stray "aws-chunked" or "binary" on the file's own bytes.
        val encoding = r.header("Content-Encoding").orEmpty().lowercase()
        if (PACKED.any { it in encoding.split(',').map(String::trim) }) return HttpDownload(r.code, saved = false, startOver = true)
        val resumed = r.code == 206
        val have = if (resumed) into.length() else 0L
        val range = r.header("Content-Range")?.let(CONTENT_RANGE::find)
        val length = if (resumed) range?.groupValues?.get(2)?.toLongOrNull() else r.body.contentLength().takeIf { it >= 0 }
        // A part nobody asked for, from the wrong place, or of a file of another length isn't the rest of this one.
        if (resumed && (resume == null || range?.groupValues?.get(1)?.toLongOrNull() != have || length != resume.length)) {
            return HttpDownload(r.code, saved = false, startOver = true)
        }
        if (length != null && length > maxBytes) return HttpDownload(r.code, saved = false, tooLarge = true)
        // A weak ETag (W/) names any version that's much the same, which is no promise about its bytes.
        val etag = if (resumed) resume?.etag else r.header("ETag")?.trim()?.takeIf { it.startsWith("\"") }
        val validator = if (etag != null && length != null) "$length $etag" else null
        if (!accept(DownloadHead(r.header("Content-Type"), length, validator))) return HttpDownload(r.code, saved = false)
        var written = have
        FileOutputStream(into, resumed).use { out ->
            val body = r.body.byteStream()
            val buffer = ByteArray(DOWNLOAD_BUFFER)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = body.read(buffer)
                if (n < 0) break
                written += n
                // Deleted under the download: nobody will read what's written, so no more of it is fetched.
                if (!into.exists()) {
                    call.cancel()
                    throw IOException("The file was deleted while it was being written.")
                }
                // A server that gave no size, or the wrong one, is stopped at the limit all the same.
                if (written > maxBytes) {
                    call.cancel()
                    return HttpDownload(r.code, saved = false, tooLarge = true)
                }
                out.write(buffer, 0, n)
            }
        }
        if (length != null && written != length) throw IOException("The file was cut short.")
        return HttpDownload(r.code, saved = true)
    }

    override suspend fun getBytes(url: String, headers: Map<String, String>): HttpBytes = withContext(Dispatchers.IO) {
        imageClient.newCall(request(url, headers)).await().use { r ->
            val source = r.body.source()
            if (source.request(MAX_IMAGE_BYTES + 1)) throw IOException("Too large for an image.")
            HttpBytes(r.code, r.header("Content-Type"), source.readByteArray())
        }
    }

    private fun request(url: String, headers: Map<String, String>, configure: Request.Builder.() -> Unit = {}) = try {
        Request.Builder().url(url).header("User-Agent", USER_AGENT)
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .apply(configure)
            .build()
    } catch (e: IllegalArgumentException) {
        throw IOException("Not a web address: $url", e)
    }

    companion object {
        const val MAX_BYTES = 10L * 1024 * 1024
        const val MAX_IMAGE_BYTES = 8L * 1024 * 1024
        private const val DOWNLOAD_BUFFER = 64 * 1024
        private val JSON = "application/json; charset=utf-8".toMediaType()

        // "bytes 100-4195/52235": where the part sent starts, and the whole file's size. Some servers space it out.
        private val CONTENT_RANGE = Regex("""bytes\s+(\d+)\s*-\s*\d+\s*/\s*(\d+|\*)""")

        private val PACKED = setOf("gzip", "x-gzip", "deflate", "br", "zstd", "compress", "x-compress")

        /** What [DownloadHead.validator] holds: the file's length and its strong ETag. */
        private class Resume(val length: Long, val etag: String)

        private fun resumeFrom(validator: String): Resume? {
            val length = validator.substringBefore(' ').toLongOrNull() ?: return null
            return Resume(length, validator.substringAfter(' ', "").ifEmpty { return null })
        }
        private val WINDOWS_1252: Charset = Charset.forName("windows-1252")

        private val xmlEncoding = Regex("""^\s*<\?xml[^>]*encoding=["']([A-Za-z0-9._-]+)["']""")

        // <meta charset="…"> or <meta http-equiv="Content-Type" content="…; charset=…">.
        private val htmlCharset = Regex("""<meta[^>]+charset\s*=\s*["']?([A-Za-z0-9._-]+)""", RegexOption.IGNORE_CASE)

        /**
         * The header's charset, else the XML prolog's (feeds served as bare
         * text/xml often declare ISO-8859-1 or windows-1252 only there), else
         * an HTML page's meta charset, else UTF-8. A byte-order mark wins over
         * everything but the header.
         */
        internal fun decode(bytes: ByteArray, headerCharset: Charset?): String {
            // A header's Latin-1 is windows-1252 too: servers send that label for pages with curly quotes.
            if (headerCharset != null) return String(bytes, if (headerCharset == Charsets.ISO_8859_1 || headerCharset == Charsets.US_ASCII) WINDOWS_1252 else headerCharset)
            if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
                return String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
            }
            // The meta tag is required to be in the first 1024 bytes.
            val head = String(bytes, 0, minOf(bytes.size, 1024), Charsets.ISO_8859_1)
            val declared = xmlEncoding.find(head)?.groupValues?.get(1) ?: htmlCharset.find(head)?.groupValues?.get(1)
            val charset = declared?.let { runCatching { Charset.forName(it) }.getOrNull() }?.let(::browserEquivalent) ?: Charsets.UTF_8
            return String(bytes, charset).removePrefix("\uFEFF")
        }

        /**
         * What browsers actually use for a declared charset (the WHATWG encoding rules): pages
         * labelled Latin-1 or ASCII are really windows-1252, whose curly quotes and dashes Latin-1
         * decodes as control characters; a UTF-16 label on bytes read this way can only be wrong.
         */
        private fun browserEquivalent(declared: Charset): Charset = when (declared) {
            Charsets.ISO_8859_1, Charsets.US_ASCII -> WINDOWS_1252
            Charsets.UTF_16, Charsets.UTF_16BE, Charsets.UTF_16LE -> Charsets.UTF_8
            else -> declared
        }

        // A browser-like agent: some sites refuse unknown clients outright.
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Mobile Safari/537.36 newspaperss"

        /**
         * @param cacheDir where to keep an HTTP cache. With one, OkHttp revalidates a feed it has
         *   seen (If-None-Match / If-Modified-Since), and most answer 304 instead of the whole feed.
         */
        fun defaultClient(cacheDir: File? = null): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .apply { cacheDir?.let { cache(Cache(it, CACHE_BYTES)) } }
            .build()

        private const val CACHE_BYTES = 10L * 1024 * 1024
        private val REVALIDATE = CacheControl.Builder().maxAge(0, TimeUnit.SECONDS).build()
    }
}

/**
 * The call's response, and the call cancelled if the coroutine is: a blocking execute() would keep
 * a stopped edition build waiting on a slow server for up to its whole timeout.
 */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) = cont.resume(response) { _, value, _ -> value.close() }
        override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
    })
}
