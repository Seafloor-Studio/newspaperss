package com.app.newspaperss.listen

import com.app.newspaperss.settings.PodcastVoice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Podcasts made ahead, a folder per edition. Each page's audio is kept in pieces of a couple of
 * minutes, each with the time its lines start, so work stopped part way through a long article
 * (unplugged, or Android's limits on background work) carries on from the last piece kept. A piece
 * is there whole or not at all.
 *
 * A folder is made only when a podcast is asked for, and once deleted (with its edition, or with
 * Kokoro) nothing writes into it again: a piece finishing after that is dropped. [write] is where
 * that's kept, and [keep] for the audio.
 *
 * Each page also notes its [saidKey]: what's said on it and in which voice. An article that comes
 * back in a later edition (one not sent gives its articles back) has the same key, and [reuse]
 * links the audio already made rather than Kokoro making it again.
 *
 * A page Listen plays a recording for is left to it ([leaveToRecording]): none of it is made, and
 * it's settled all the same. It isn't [made], which is what keeps it from being played as a page's
 * audio or passed to another edition as one.
 */
class PodcastStore(val dir: File) {
    private val _changes = MutableStateFlow(0)

    /** Moves on whenever a podcast is asked for, gains a page, is finished or deleted: for screens to follow. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private fun changed() = _changes.update { it + 1 }

    private val _making = MutableStateFlow<Long?>(null)

    /** The edition whose podcast is being made right now, in this process; null when none is. */
    val making: StateFlow<Long?> = _making.asStateFlow()

    fun making(editionId: Long?) {
        _making.value = editionId
    }

    /** Notes how many lines [page] has, so how far it's made can be shown. */
    @Synchronized
    fun lines(editionId: Long, page: Int, lines: Int) {
        write(editionId, "$page.$LINES", lines.toString())
        // Pieces kept before the count was known show from now, not from the next piece.
        changed()
    }

    /**
     * How much of [page] is made, 0 to 1: whole once it's made or left to its recording (nothing
     * more is coming), by its lines while it's being made.
     */
    fun share(editionId: Long, page: Int): Double {
        if (made(editionId, page) || leftToRecording(editionId, page)) return 1.0
        val lines = read(editionId, "$page.$LINES")?.toIntOrNull()?.takeIf { it > 0 } ?: return 0.0
        return (linesMade(editionId, page).toDouble() / lines).coerceIn(0.0, 1.0)
    }

    private fun folder(editionId: Long) = File(dir, editionId.toString())

    /**
     * Asks for [editionId]'s podcast in [voice]. Asked again, it keeps the voice it was started in,
     * and one stopped carries on.
     */
    @Synchronized
    fun want(editionId: Long, voice: PodcastVoice) {
        folder(editionId).mkdirs()
        // Rewritten if unreadable: the app may have died as it was first written.
        if (voice(editionId) == null) {
            write(editionId, VOICE, voice.name)
            write(editionId, ASKED, UUID.randomUUID().toString())
        }
        File(folder(editionId), STOPPED).delete()
        changed()
    }

    /** Stops making [editionId]'s podcast, keeping what's made, until it's asked for again. */
    @Synchronized
    fun stop(editionId: Long) {
        write(editionId, STOPPED, "")
        changed()
    }

    fun stopped(editionId: Long): Boolean = File(folder(editionId), STOPPED).exists()

    /**
     * Which asking for [editionId]'s podcast this is: deleted and asked for again, it's another, so
     * a run still making the first can tell its work no longer belongs.
     */
    fun asked(editionId: Long): String? = read(editionId, ASKED)

    /** Whether [editionId]'s podcast is still to be made: asked for, and neither stopped nor deleted since. */
    fun wanted(editionId: Long): Boolean = voice(editionId) != null && !stopped(editionId)

    /** [wanted], and still the asking a run started on ([asked]). */
    fun wanted(editionId: Long, asked: String?): Boolean = wanted(editionId) && asked(editionId) == asked

    /** Every edition with a podcast's folder, whether or not it's still wanted. */
    fun editions(): List<Long> = (dir.listFiles() ?: emptyArray()).mapNotNull { it.name.toLongOrNull() }

    /** Editions whose podcast was asked for and isn't finished or stopped, newest first. */
    fun waiting(): List<Long> = editions().filter { wanted(it) && !finished(it) }.sortedDescending()

    /** The space [editionId]'s podcast's audio takes, in bytes: none until a piece is kept. */
    fun bytes(editionId: Long): Long = audioBytes(folder(editionId))

    /**
     * The space deleting [editionId]'s podcast gives back, in bytes: not the audio another edition
     * links to as well, which stays on the phone until that one goes too.
     */
    fun frees(editionId: Long): Long {
        val elsewhere = mutableSetOf<Any>()
        editions().filter { it != editionId }.forEach { audioBytes(folder(it), elsewhere) }
        return audioBytes(folder(editionId), elsewhere)
    }

    /** The space every podcast's audio takes, in bytes: audio one edition reused from another counted once. */
    fun bytes(): Long = audioBytes(dir, mutableSetOf())

    // Not File.walk(): it asserts a folder it entered is still one, and a delete on another thread
    // can take it away in between, as it can a file (whose length is then 0).
    private fun audioBytes(folder: File, seen: MutableSet<Any>? = null): Long = (folder.listFiles() ?: emptyArray()).sumOf { file ->
        when {
            file.isDirectory -> audioBytes(file, seen)
            !file.name.endsWith(".$AUDIO") -> 0L
            // A piece linked into two editions is one file: its inode says so, where the phone tells it.
            seen != null && fileKey(file)?.let { !seen.add(it) } == true -> 0L
            else -> file.length()
        }
    }

    private fun fileKey(file: File): Any? = try {
        java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
    } catch (_: Exception) {
        null
    }

    fun voice(editionId: Long): PodcastVoice? =
        read(editionId, VOICE)?.let { name -> PodcastVoice.entries.firstOrNull { it.name == name } }

    /** [page]'s audio made so far, in order. */
    fun pieces(editionId: Long, page: Int): List<PodcastPiece> {
        val prefix = "$page$SEP"
        return (folder(editionId).listFiles() ?: emptyArray())
            .filter { it.name.startsWith(prefix) && it.name.endsWith(".$AUDIO") }
            .mapNotNull { audio ->
                val first = audio.name.removePrefix(prefix).removeSuffix(".$AUDIO").toIntOrNull() ?: return@mapNotNull null
                val starts = read(editionId, audio.name.removeSuffix(AUDIO) + STARTS)
                    ?.lines()?.mapNotNull { it.toDoubleOrNull() } ?: return@mapNotNull null
                PodcastPiece(audio, first, starts)
            }
            .sortedBy { it.firstLine }
    }

    /**
     * A clip of [text] made for [editionId] in its voice, or null until it is: what the voice says
     * around a recording, which isn't a line of any page (see [Readings.spokenAround]).
     */
    fun clip(editionId: Long, text: String): File? = clipFile(editionId, text).takeIf { it.exists() }

    private fun clipFile(editionId: Long, text: String) = File(folder(editionId), "$CLIP$SEP${hash(text)}.$AUDIO")

    /** Where a clip of [text] is written, before [keepClip]. */
    fun clipScratch(editionId: Long, text: String): File = File(dir, "$editionId$SEP$CLIP$SEP${hash(text)}.$PART")

    /**
     * Marks a clip of [text] being made, and unmarks it once it's made or failed: a mark left behind
     * means the app ended while it was made, for the [death]th time in a row. As [saying] for a line.
     */
    @Synchronized
    fun tryingClip(editionId: Long, text: String, trying: Boolean, death: Int = 1, at: Long = System.currentTimeMillis()) {
        val mark = File(folder(editionId), "$CLIP$SEP${hash(text)}.$SAYING")
        if (trying) write(editionId, mark.name, "$death $at") else mark.delete()
    }

    /**
     * How many times in a row the app ended making a clip of [text], and when the last try began;
     * null if none is marked. A mark with nothing in it counts once, begun at a time unknown.
     */
    @Synchronized
    fun clipDeaths(editionId: Long, text: String): Pair<Int, Long?>? {
        val mark = "$CLIP$SEP${hash(text)}.$SAYING"
        if (!File(folder(editionId), mark).exists()) return null
        val parts = read(editionId, mark)?.split(' ').orEmpty()
        return (parts.getOrNull(0)?.toIntOrNull() ?: 1) to parts.getOrNull(1)?.toLongOrNull()
    }

    /** Keeps a clip of [text] written to [made]; with the podcast deleted, or asked for again, since [asked], it's dropped. */
    @Synchronized
    fun keepClip(editionId: Long, asked: String?, text: String, made: File) {
        if (!folder(editionId).exists() || asked(editionId) != asked) {
            made.delete()
            return
        }
        if (!made.renameTo(clipFile(editionId, text))) throw IOException("Couldn't keep a clip")
        changed()
    }

    /** How many of [page]'s lines are made: where making it carries on from. */
    fun linesMade(editionId: Long, page: Int): Int = pieces(editionId, page).lastOrNull()?.let { it.firstLine + it.starts.size } ?: 0

    fun made(editionId: Long, page: Int): Boolean = File(folder(editionId), "$page.$MADE").exists()

    /** Whether [page] is left to the phone's voice: not English, or something Kokoro couldn't say. */
    fun live(editionId: Long, page: Int): Boolean = File(folder(editionId), "$page.$LIVE").exists()

    /**
     * Whether [page] is left to the recording Listen plays in its place (or, an audio version
     * passed over, on its post's page): the voice isn't asked for its body, so it isn't made.
     */
    fun leftToRecording(editionId: Long, page: Int): Boolean = File(folder(editionId), "$page.$RECORDED").exists()

    /** The pages of [editionId] left to a recording. */
    fun leftToRecordings(editionId: Long): List<Int> = (folder(editionId).listFiles() ?: emptyArray())
        .mapNotNull { it.name.takeIf { n -> n.endsWith(".$RECORDED") }?.removeSuffix(".$RECORDED")?.toIntOrNull() }
        .sorted()

    /** Leaves [page] to its recording, keeping whatever of it is made: it's wanted again if the voice is ([wantWhole]). */
    @Synchronized
    fun leaveToRecording(editionId: Long, page: Int) {
        write(editionId, "$page.$RECORDED", "")
        changed()
    }

    /**
     * Wants [page] made after all: the voice is to read it, not its recording. Its podcast is no
     * longer finished, so the next run makes it, from whatever of it is made. False if it wasn't
     * left to a recording.
     */
    @Synchronized
    fun wantWhole(editionId: Long, page: Int): Boolean {
        if (!File(folder(editionId), "$page.$RECORDED").delete()) return false
        File(folder(editionId), FINISHED).delete()
        changed()
        return true
    }

    fun settled(editionId: Long, page: Int): Boolean = made(editionId, page) || live(editionId, page) || leftToRecording(editionId, page)

    fun finished(editionId: Long): Boolean = File(folder(editionId), FINISHED).exists()

    /**
     * Keeps a piece of [page] from [firstLine], written to [made], with its lines' [starts]. The
     * audio is renamed into place last, so a piece with audio always has its times. With the
     * podcast deleted, or asked for again, since [asked], it's dropped: false.
     */
    @Synchronized
    fun keep(editionId: Long, asked: String?, page: Int, firstLine: Int, made: File, starts: List<Double>): Boolean {
        val folder = folder(editionId)
        // Checked here, under the lock: a piece closed slowly can outlast its podcast, and the one asked for since is another.
        if (!folder.exists() || read(editionId, ASKED) != asked) {
            made.delete()
            return false
        }
        val name = "$page$SEP$firstLine"
        write(editionId, "$name.$STARTS", starts.joinToString("\n", postfix = "\n") { "%.3f".format(Locale.ROOT, it) })
        if (!made.renameTo(File(folder, "$name.$AUDIO"))) throw IOException("Couldn't keep $name")
        changed()
        return true
    }

    @Synchronized
    fun complete(editionId: Long, page: Int) {
        write(editionId, "$page.$MADE", "")
        File(folder(editionId), "$page.$RECORDED").delete()
        changed()
    }

    /** Leaves [page] to the phone's voice, dropping any of it made: an article doesn't change voice part way. */
    @Synchronized
    fun leaveLive(editionId: Long, page: Int) {
        folder(editionId).listFiles { file -> file.name.startsWith("$page$SEP") }?.forEach { it.delete() }
        write(editionId, "$page.$LIVE", "")
        changed()
    }

    /**
     * Finishes [editionId]'s podcast, of [pages] pages, if every one is [settled] at this moment.
     * False, and not finished, if one isn't: a page left to its recording can be wanted after all
     * ([wantWhole]) while the pages after it are made, and nothing would look at it again.
     */
    @Synchronized
    fun finish(editionId: Long, pages: Int): Boolean {
        if ((0 until pages).any { !settled(editionId, it) }) return false
        write(editionId, FINISHED, "")
        changed()
        return true
    }

    /**
     * Unfinishes a podcast said to be finished with one of its [pages] pages not [settled], so the
     * next run makes it: true if it was one.
     */
    @Synchronized
    fun unfinishUnsettled(editionId: Long, pages: Int): Boolean {
        if (!finished(editionId) || (0 until pages).all { settled(editionId, it) }) return false
        File(folder(editionId), FINISHED).delete()
        changed()
        return true
    }

    /** Adds to what making [editionId]'s podcast has cost: time spent, and seconds of speech made. */
    @Synchronized
    fun addCost(editionId: Long, nanos: Long, speechSeconds: Double) {
        val (n, s) = cost(editionId)
        write(editionId, COST, "${n + nanos} ${"%.3f".format(Locale.ROOT, s + speechSeconds)}")
    }

    /** What making [editionId]'s podcast has cost so far, over every run: nanoseconds, and seconds of speech. */
    fun cost(editionId: Long): Pair<Long, Double> =
        read(editionId, COST)?.split(' ')
            ?.let { (it.getOrNull(0)?.toLongOrNull() ?: 0L) to (it.getOrNull(1)?.toDoubleOrNull() ?: 0.0) } ?: (0L to 0.0)

    /**
     * The line of [page] the app died saying, and how many tries in a row it has: (-1, 0) if none.
     * Only the app dying leaves this behind; see [saying].
     */
    @Synchronized
    fun deaths(editionId: Long, page: Int): Pair<Int, Int> =
        read(editionId, "$page.$SAYING")?.split(' ')?.take(2)?.mapNotNull { it.toIntOrNull() }
            ?.takeIf { it.size == 2 }?.let { it[0] to it[1] } ?: (-1 to 0)

    /** When the line [deaths] names was begun, in the phone's time; null if the marker is older than that. */
    @Synchronized
    fun sayingSince(editionId: Long, page: Int): Long? =
        read(editionId, "$page.$SAYING")?.split(' ')?.getOrNull(2)?.toLongOrNull()

    /**
     * Notes that [line] is being said, and that if the app dies saying it, it's the [death]th time
     * in a row. Kokoro's native code can take the app down, and a line that does would otherwise
     * do it on every charge. [said] clears it.
     */
    @Synchronized
    fun saying(editionId: Long, page: Int, line: Int, death: Int, at: Long = System.currentTimeMillis()) {
        write(editionId, "$page.$SAYING", "$line $death $at")
    }

    @Synchronized
    fun said(editionId: Long, page: Int) {
        File(folder(editionId), "$page.$SAYING").delete()
    }

    /** Counts a run that failed on [page] for some other reason than a full disk, and returns how many have. */
    @Synchronized
    fun failed(editionId: Long, page: Int): Int {
        val count = (read(editionId, "$page.$FAILED")?.toIntOrNull() ?: 0) + 1
        write(editionId, "$page.$FAILED", count.toString())
        return count
    }

    /**
     * Counts an encoder Android took back while [page] was made, and returns how many have been
     * since [encoderKept]. [page] is [PodcastMaker.CLIPS] for an edition's clips.
     */
    @Synchronized
    fun encoderLost(editionId: Long, page: Int): Int {
        val count = (read(editionId, "$page.$LOST")?.toIntOrNull() ?: 0) + 1
        write(editionId, "$page.$LOST", count.toString())
        return count
    }

    /** Something of [page] was kept, so the encoder works: losses before it don't count against it. */
    @Synchronized
    fun encoderKept(editionId: Long, page: Int) {
        File(folder(editionId), "$page.$LOST").delete()
    }

    /** Somewhere to write a piece before it's kept: inside [dir], so keeping it is a rename. */
    fun scratch(editionId: Long, page: Int, firstLine: Int): File {
        dir.mkdirs()
        return File(dir, "$editionId$SEP$page$SEP$firstLine.$PART")
    }

    /** Notes what's said on [page] and in which voice ([PodcastMaker.saidKey]), for a later edition to [reuse] its audio. */
    @Synchronized
    fun saidKey(editionId: Long, page: Int, key: String) {
        write(editionId, "$page.$KEY", key)
    }

    fun saidKey(editionId: Long, page: Int): String? = read(editionId, "$page.$KEY")

    /**
     * The pages made whole in editions other than [except], by what their audio says: each key's
     * edition and page. Read once for a run of lookups; [reuse] checks the page is still made.
     */
    fun madeKeys(except: Long): Map<String, Pair<Long, Int>> {
        val found = HashMap<String, Pair<Long, Int>>()
        // In a set order, the newest edition first: a folder lists in whatever order the file
        // system keeps, and which edition's audio is taken (and logged) shouldn't follow that.
        val folders = (dir.listFiles() ?: emptyArray()).mapNotNull { f -> f.name.toLongOrNull()?.takeIf { it != except }?.let { it to f } }.sortedByDescending { it.first }
        for ((editionId, folder) in folders) {
            for (file in (folder.listFiles() ?: emptyArray()).sortedBy { it.name }) {
                val page = file.name.takeIf { it.endsWith(".$KEY") }?.removeSuffix(".$KEY")?.toIntOrNull() ?: continue
                if (!made(editionId, page)) continue
                read(editionId, file.name)?.takeIf { it != NO_KEY }?.let { found.putIfAbsent(it, editionId to page) }
            }
        }
        return found
    }

    /** Editions with made pages that have no key noted: [PodcastMaker] notes theirs from their books. */
    fun unkeyed(): Map<Long, List<Int>> = (dir.listFiles() ?: emptyArray()).mapNotNull { folder ->
        val editionId = folder.name.toLongOrNull() ?: return@mapNotNull null
        val pages = (folder.listFiles() ?: emptyArray())
            .mapNotNull { it.name.takeIf { n -> n.endsWith(".$MADE") }?.removeSuffix(".$MADE")?.toIntOrNull() }
            .filter { saidKey(editionId, it) == null }
            // In page order: a folder lists its files in whatever order the file system keeps them.
            .sorted()
        (editionId to pages).takeIf { pages.isNotEmpty() }
    }.toMap()

    /**
     * Makes [page] of [editionId] whole with the audio of [fromPage] of [from], which says the same:
     * each piece hard-linked where the phone allows (no more space taken, and still there when the
     * other edition is deleted), copied where it doesn't. False if either is gone.
     */
    @Synchronized
    fun reuse(from: Long, fromPage: Int, editionId: Long, page: Int, asked: String?): Boolean {
        val folder = folder(editionId)
        val pieces = pieces(from, fromPage)
        // Checked here, under the lock: deleted and asked for again (perhaps in another voice), it's another podcast.
        if (!folder.exists() || read(editionId, ASKED) != asked || pieces.isEmpty() || !made(from, fromPage)) return false
        for (piece in pieces) {
            val name = "$page$SEP${piece.firstLine}"
            val target = File(folder, "$name.$AUDIO")
            if (target.exists()) continue
            val part = scratch(editionId, page, piece.firstLine)
            part.delete()
            try {
                java.nio.file.Files.createLink(part.toPath(), piece.audio.toPath())
            } catch (_: Exception) {
                piece.audio.copyTo(part, overwrite = true)
            }
            write(editionId, "$name.$STARTS", piece.starts.joinToString("\n", postfix = "\n") { "%.3f".format(Locale.ROOT, it) })
            if (!part.renameTo(target)) {
                part.delete()
                throw IOException("Couldn't keep $name")
            }
        }
        write(editionId, "$page.$MADE", "")
        File(folder, "$page.$RECORDED").delete()
        saidKey(from, fromPage)?.let { write(editionId, "$page.$KEY", it) }
        changed()
        return true
    }

    /** Pieces left half-written by an app that died: only called with nothing being made. */
    fun dropScratch() {
        dir.listFiles { file -> file.name.endsWith(".$PART") }?.forEach { it.delete() }
    }

    // Not checked with exists() first: the readers aren't synchronized, so a delete can land between
    // the check and the read, and the screen showing the podcast would throw.
    private fun read(editionId: Long, name: String): String? = try {
        File(folder(editionId), name).readText()
    } catch (_: FileNotFoundException) {
        null
    }

    /** Does nothing once [editionId]'s folder is deleted, so nothing finishing late brings it back. */
    private fun write(editionId: Long, name: String, text: String) {
        val folder = folder(editionId)
        if (folder.exists()) File(folder, name).writeText(text)
    }

    @Synchronized
    fun delete(editionId: Long) {
        folder(editionId).deleteRecursively()
        changed()
    }

    @Synchronized
    fun deleteAll() {
        dir.deleteRecursively()
        changed()
    }

    companion object {
        /** A made page whose key couldn't be found from its book: not tried again. */
        const val NO_KEY = "-"
        private const val SEP = "-"
        private const val VOICE = "voice"
        private const val FINISHED = "finished"
        private const val STOPPED = "stopped"
        private const val ASKED = "asked"
        private const val AUDIO = "m4a"
        private const val STARTS = "starts"
        private const val MADE = "made"
        private const val LIVE = "live"
        private const val SAYING = "saying"
        private const val FAILED = "failed"
        private const val LOST = "lost"
        private const val COST = "cost"
        private const val LINES = "lines"
        private const val PART = "part"
        private const val KEY = "said"
        private const val CLIP = "clip"
        private const val RECORDED = "recorded"

        private fun hash(text: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    }
}

/** Part of a page's audio, from its [firstLine]: when each of its lines starts, in seconds into [audio]. */
data class PodcastPiece(val audio: File, val firstLine: Int, val starts: List<Double>)
