package com.app.newspaperss.listen

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileNotFoundException

/**
 * The recordings downloaded for Listen, on disk: a folder for each edition, a file for each
 * recording, named by its address's hash (an address can carry a subscriber's key). A recording
 * two editions play is a file in each, the same one linked where the phone allows, so each
 * edition's go with it and no other's.
 *
 * Only a whole recording has the name [file] looks for: it arrives under another ([part]) and is
 * renamed once it's all there ([keep]), so Listen never plays half of one as if it were whole.
 *
 * An edition's folder is made by [open] and, once deleted, nothing writes into it again: a
 * download that finishes after its edition went is dropped.
 */
class RecordingStore(val dir: File) {
    private val _changes = MutableStateFlow(0)

    /** Moves on whenever a recording is kept or deleted: for screens to follow. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private fun changed() = _changes.update { it + 1 }

    private fun folder(editionId: Long) = File(dir, editionId.toString())

    private fun named(editionId: Long, url: String, kind: String) = File(folder(editionId), "${hash(url)}.$kind")

    /** [url]'s recording for [editionId], if all of it is here. */
    fun file(editionId: Long, url: String): File? = named(editionId, url, AUDIO).takeIf { it.exists() }

    /** Where [url]'s recording is written as it arrives. */
    fun part(editionId: Long, url: String): File = named(editionId, url, PART)

    /**
     * Makes [editionId]'s folder, unless its downloads were deleted by hand or [hasBook] says its
     * book has gone. Both are asked once the folder is there, so an edition deleted meanwhile
     * either says so here or finds the folder to delete.
     */
    suspend fun open(editionId: Long, hasBook: suspend () -> Boolean): Boolean {
        folder(editionId).mkdirs()
        if (!removed(editionId) && hasBook()) return true
        delete(editionId)
        return false
    }

    /** Under the lock: a [deleteAll] under way has written how far it reaches by the time this answers. */
    @Synchronized
    private fun removed(editionId: Long) = editionId <= removedThrough()

    /** Whether [editionId]'s folder is (still) here. */
    fun has(editionId: Long): Boolean = folder(editionId).exists()

    /** Every edition with a folder here. */
    fun editions(): List<Long> = (dir.listFiles() ?: emptyArray()).mapNotNull { it.name.toLongOrNull() }

    /** What the server called the file that [part] holds the start of (see [com.app.newspaperss.core.net.DownloadHead.validator]). */
    fun validator(editionId: Long, url: String): String? = read(named(editionId, url, TAG))?.ifBlank { null }

    fun setValidator(editionId: Long, url: String, validator: String?) {
        if (validator == null) named(editionId, url, TAG).delete() else write(named(editionId, url, TAG), validator)
    }

    /** How many times [url] was tried for [editionId] without getting anywhere. */
    fun tries(editionId: Long, url: String): Int = read(named(editionId, url, TRIES))?.trim()?.toIntOrNull() ?: 0

    fun setTries(editionId: Long, url: String, tries: Int) = write(named(editionId, url, TRIES), tries.toString())

    /** Why [url] isn't downloaded for [editionId], and won't be tried again; null if it still may be. */
    fun skipped(editionId: Long, url: String): String? = read(named(editionId, url, SKIP))

    /** [url] can't be downloaded for [editionId] ([why], for the log): Listen plays it from the web. */
    fun skip(editionId: Long, url: String, why: String) {
        write(named(editionId, url, SKIP), why)
        part(editionId, url).delete()
        setValidator(editionId, url, null)
        named(editionId, url, TRIES).delete()
    }

    /** [part] is the whole recording: it's the one [file] finds from now. False if its edition's folder has gone. */
    @Synchronized
    fun keep(editionId: Long, url: String): Boolean {
        val part = part(editionId, url)
        val kept = folder(editionId).exists() && part.renameTo(named(editionId, url, AUDIO))
        if (!kept) part.delete()
        setValidator(editionId, url, null)
        named(editionId, url, TRIES).delete()
        changed()
        return kept
    }

    /**
     * Deletes what's arrived of each of [editionId]'s recordings that isn't all here, but for
     * those at [keep]. Whole recordings stay.
     */
    @Synchronized
    fun dropParts(editionId: Long, keep: Collection<String> = emptyList()) {
        val kept = keep.map(::hash)
        val gone = (folder(editionId).listFiles() ?: return).filter { it.extension in UNFINISHED && it.nameWithoutExtension !in kept }
        if (gone.isEmpty()) return
        gone.forEach { it.delete() }
        changed()
    }

    /**
     * Gives [editionId] the recording of [url] another edition already has, without fetching it
     * again: linked where the phone allows, so it takes no more space, and copied where it
     * doesn't. False if no edition has it.
     */
    @Synchronized
    fun reuse(editionId: Long, url: String): Boolean {
        val from = editions().filter { it != editionId }.firstNotNullOfOrNull { file(it, url) } ?: return false
        if (!folder(editionId).exists()) return false
        val part = part(editionId, url)
        part.delete()
        try {
            java.nio.file.Files.createLink(part.toPath(), from.toPath())
        } catch (_: Exception) {
            try {
                from.copyTo(part, overwrite = true)
            } catch (_: java.io.IOException) {
                part.delete()
                return false
            }
        }
        return keep(editionId, url)
    }

    /**
     * The space the downloads take, in bytes, one still arriving included; a recording linked into
     * two editions is counted once.
     */
    fun bytes(): Long {
        val seen = mutableSetOf<Any>()
        return editions().sumOf { id ->
            // Not File.walk(): a delete on another thread can take the folder away part way.
            (folder(id).listFiles() ?: emptyArray()).sumOf { file ->
                when {
                    !file.name.endsWith(".$AUDIO") && !file.name.endsWith(".$PART") -> 0L
                    fileKey(file)?.let { !seen.add(it) } == true -> 0L
                    else -> file.length()
                }
            }
        }
    }

    private fun fileKey(file: File): Any? = try {
        java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
    } catch (_: Exception) {
        null
    }

    /** The newest edition whose downloads the reader deleted by hand: none up to it is downloaded again. */
    fun removedThrough(): Long = read(File(dir, REMOVED))?.trim()?.toLongOrNull() ?: 0L

    @Synchronized
    fun delete(editionId: Long) {
        folder(editionId).deleteRecursively()
        changed()
    }

    /** Deletes every download, and notes that the editions up to [through] aren't to have theirs again. */
    @Synchronized
    fun deleteAll(through: Long) {
        dir.deleteRecursively()
        if (through > 0) {
            dir.mkdirs()
            File(dir, REMOVED).writeText(through.toString())
        }
        changed()
    }

    private fun read(file: File): String? = try {
        file.readText()
    } catch (_: FileNotFoundException) {
        null
    }

    /** Does nothing once the file's folder is deleted, so nothing finishing late brings it back. */
    private fun write(file: File, text: String) {
        try {
            if (file.parentFile?.exists() == true) file.writeText(text)
        } catch (_: FileNotFoundException) {
            // Deleted between the check and the write.
        }
    }

    private companion object {
        const val AUDIO = "audio"
        const val PART = "part"
        const val TAG = "tag"
        const val TRIES = "tries"
        const val SKIP = "skip"
        const val REMOVED = "removed"
        val UNFINISHED = setOf(PART, TAG, TRIES)

        fun hash(text: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    }
}
