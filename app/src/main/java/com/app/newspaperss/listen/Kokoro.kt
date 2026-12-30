package com.app.newspaperss.listen

import android.content.Context
import android.os.Build
import android.os.Process
import com.app.newspaperss.core.listen.KokoroFile
import com.app.newspaperss.core.listen.KokoroManifest
import com.app.newspaperss.core.listen.KokoroText
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.settings.Settings
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Where the Kokoro voice lives on this phone. A file counts once its whole content matched the
 * manifest; those are listed in [verified], so a download stopped part way doesn't check them again.
 */
class KokoroInstall(val dir: File, manifest: () -> List<KokoroFile>) {
    private val verified = File(dir, ".verified")

    val files: List<KokoroFile> by lazy(manifest)

    val bytes: Long get() = files.sumOf { it.size }

    fun file(path: String) = File(dir, path)

    /** Files that matched the manifest and are still there. */
    @Synchronized
    fun verifiedPaths(): Set<String> = if (verified.exists()) verified.readLines().filter { file(it).exists() }.toSet() else emptySet()

    @Synchronized
    fun markVerified(path: String) {
        // Removed meanwhile: don't bring the folder back for one file.
        if (!dir.exists()) return
        verified.appendText(path + "\n")
    }

    val complete: Boolean get() = verifiedPaths().containsAll(files.map { it.path })

    /**
     * The natural voice is chosen and here to make audio with. Playing what's made needs only the
     * choice; this is for asking for audio and making it. Reads a file: not for the main thread.
     */
    fun inUse(settings: Settings): Boolean = settings.listenVoice == ListenVoice.PODCAST && complete

    /**
     * Kokoro's own bytes on the phone now, whole or part: a stopped download keeps what arrived.
     * Not the dot-named notes kept beside them (what's verified, how many tries failed), which a
     * download that never got a byte leaves too.
     */
    val onDisk: Long get() = dir.walkTopDown().filter { it.isFile && !it.name.startsWith(".") }.sumOf { it.length() }

    @Synchronized
    fun remove() {
        dir.deleteRecursively()
    }

    companion object {
        fun of(context: Context) = KokoroInstall(File(context.filesDir, "kokoro")) {
            KokoroManifest.parse(context.assets.open("kokoro/files.tsv").bufferedReader().use { it.readText() })
        }

        /**
         * sherpa-onnx ships only 64-bit code with the app, and Kokoro is too slow for 32-bit phones.
         * The app itself must run as 64-bit, not only the phone be able to.
         */
        val supported: Boolean
            get() = android.os.Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" || it == "x86_64" }
    }
}

/**
 * Downloads the Kokoro voice from Hugging Face, at the revision the manifest pins, [LANES] files
 * at a time: most of them are small, and one at a time the round trips take longer than the
 * bytes. A file stopped part way carries on from where it was; each is checked against its hash.
 */
class KokoroDownload(
    private val client: OkHttpClient,
    private val install: KokoroInstall,
    private val baseUrl: String = BASE,
) {
    suspend fun run(onProgress: (got: Long, total: Long) -> Unit) = coroutineScope {
        val done = install.verifiedPaths()
        val got = AtomicLong(install.files.filter { it.path in done }.sumOf { it.size })
        install.dir.mkdirs()
        // What's still to come: a part already on disk counts as there.
        val needed = install.files.filter { it.path !in done }
            .sumOf { it.size - File(install.file(it.path).path + ".part").length().coerceAtMost(it.size) }
        if (install.dir.usableSpace < needed + SPARE) throw NoSpaceException(needed + SPARE)
        onProgress(got.get(), install.bytes)
        val lanes = Semaphore(LANES)
        install.files.filter { it.path !in done }
            // The largest first, so the 325 MB model isn't left to download alone at the end.
            .sortedByDescending { it.size }
            .map { file -> async(Dispatchers.IO) { lanes.withPermit { fetch(file, got, onProgress) } } }
            .awaitAll()
    }

    private suspend fun fetch(file: KokoroFile, got: AtomicLong, onProgress: (Long, Long) -> Unit) =
        // A run cancelled while blocked in a read can still be writing when the next starts.
        writing.computeIfAbsent(install.file(file.path).path) { Mutex() }.withLock { fetchAlone(file, got, onProgress) }

    private suspend fun fetchAlone(file: KokoroFile, got: AtomicLong, onProgress: (Long, Long) -> Unit) {
        val target = install.file(file.path)
        target.parentFile?.mkdirs()
        val part = File(target.path + ".part")
        val have = part.length().takeIf { it in 1..file.size } ?: 0L
        var digest = file.digest()
        if (have > 0) {
            part.inputStream().use { input -> feed(input, have) { buf, n -> digest.update(buf, 0, n) } }
            got.addAndGet(have)
        }
        // A part that's all there (stopped just before it was kept) is only checked.
        if (have < file.size) download(file, part, have, digest, got, onProgress)?.let { digest = it }
        if (part.length() != file.size || !file.matches(digest)) {
            part.delete()
            throw DamagedException(file.path)
        }
        if (!part.renameTo(target)) throw IOException("Couldn't save ${file.path}")
        install.markVerified(file.path)
    }

    /** Fetches the rest of [file] into [part], returning a fresh digest if it had to start again. */
    private suspend fun download(file: KokoroFile, part: File, had: Long, digest: java.security.MessageDigest, got: AtomicLong, onProgress: (Long, Long) -> Unit): java.security.MessageDigest? {
        var have = had
        var restarted: java.security.MessageDigest? = null
        val request = Request.Builder().url(url(file)).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
        val call = client.newCall(request)
        coroutineScope {
            // Cancelling the work closes the connection, so a read waiting on it ends now, not at its timeout.
            // Started at once, so a cancellation that comes before it would have been dispatched isn't missed.
            val watch = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Hugging Face answered ${response.code} for ${file.path}")
                    if (have > 0 && response.code != HTTP_PARTIAL) {
                        // The whole file came back rather than the rest of it: start it again.
                        got.addAndGet(-have)
                        have = 0
                        restarted = file.digest()
                    }
                    val into = restarted ?: digest
                    FileOutputStream(part, have > 0).use { out ->
                        val body = response.body.byteStream()
                        feed(body, file.size - have) { buf, n ->
                            out.write(buf, 0, n)
                            into.update(buf, 0, n)
                            onProgress(got.addAndGet(n.toLong()), install.bytes)
                        }
                        // More than the file holds isn't the file: stop before it fills the phone.
                        if (body.read() != -1) throw DamagedException(file.path)
                    }
                }
            } finally {
                watch.cancel()
            }
        }
        return restarted
    }

    private suspend fun feed(input: java.io.InputStream, limit: Long, use: (ByteArray, Int) -> Unit) {
        val buf = ByteArray(BUFFER)
        var left = limit
        while (left > 0) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) break
            use(buf, n)
            left -= n
        }
    }

    private fun url(file: KokoroFile) =
        "$baseUrl/" + file.path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    /** A file arrived, but not as the manifest says it should be. */
    class DamagedException(path: String) : IOException("$path arrived damaged")

    class NoSpaceException(val bytes: Long) : IOException("Needs $bytes bytes free")

    companion object {
        private val writing = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

        /** Room left over: a full phone misbehaves in other ways. */
        private const val SPARE = 50_000_000L

        const val BASE = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/f7b96bb6bef5c5da4d3aa4f4e0498fbbf62dc78b"
        private const val LANES = 8
        private const val BUFFER = 64 * 1024
        private const val HTTP_PARTIAL = 206
    }
}

/** Speech made ahead, as samples. */
class Speech(val samples: FloatArray, val sampleRate: Int) {
    val seconds: Double get() = samples.size.toDouble() / sampleRate
}

/**
 * [text] said by [say] a piece at a time ([KokoroText.pieces]) and joined into one [Speech], with a
 * comma's pause between pieces. A line short enough is one call, as it is.
 */
fun speakInPieces(text: String, say: (String) -> Speech): Speech {
    val speeches = KokoroText.pieces(text).map(say)
    if (speeches.size == 1) return speeches[0]
    val rate = speeches[0].sampleRate
    val gap = (rate * PIECE_GAP_SECONDS).toInt()
    val joined = FloatArray(speeches.sumOf { it.samples.size } + gap * (speeches.size - 1))
    var at = 0
    for (speech in speeches) {
        speech.samples.copyInto(joined, at)
        at += speech.samples.size + gap
    }
    return Speech(joined, rate)
}

/** The quiet between the pieces of a long line: about a comma's. */
const val PIECE_GAP_SECONDS = 0.12

/** Makes speech in one of Kokoro's voices. Not thread-safe; [release] when done. */
interface PodcastEngine {
    fun speak(text: String): Speech

    fun release()
}

/**
 * Runs Kokoro's native code on one thread at low priority. Making a podcast keeps several cores
 * busy for an hour; at normal priority that starves what the phone is doing meanwhile, the network
 * included. The threads Kokoro starts take the priority of the thread that starts them, so they
 * all give way too.
 */
internal object KokoroThread {
    /**
     * Just above [Process.THREAD_PRIORITY_BACKGROUND]: at that or lower, Android also moves the
     * thread into the background group, which some phones hold to a sliver of one small core, and
     * an hour's podcast would take many.
     */
    const val PRIORITY = Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_MORE_FAVORABLE

    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "kokoro") }

    /** Runs [block] there and waits for it, throwing what it throws. */
    fun <T> run(block: () -> T): T = try {
        executor.submit(
            Callable {
                Process.setThreadPriority(PRIORITY)
                block()
            },
        ).get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }
}

/**
 * Held while a Kokoro is loaded (the check, or a podcast being made): each holds the 325 MB model,
 * and its native code runs on after a stop until the sentence ends.
 */
val kokoroLock = Mutex()

/**
 * Threads Kokoro is given unless something says otherwise. Fastest on a Pixel 8's Tensor G3: 1 and
 * 2 were slower, and all 9 cores slower still — measured cool, which is not the phone a night's
 * making runs on, and [KokoroTrial] is trying fewer against it.
 *
 * Here rather than with the engine: the engine is debug-only since release builds leave out
 * sherpa-onnx, and what the maker asks for has to be nameable from main.
 */
const val KOKORO_THREADS = 4
