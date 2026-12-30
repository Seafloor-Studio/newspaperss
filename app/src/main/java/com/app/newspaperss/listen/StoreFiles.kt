package com.app.newspaperss.listen

import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/*
 * What [PodcastStore] and [RecordingStore] both do with files: each keeps an edition's audio in a
 * folder of its own that can be deleted at any moment, on another thread, while something is
 * still being read or written there.
 */

/** A name for [text] (an address, a sentence) that's safe in a file name and as good as unique. */
internal fun shortHash(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

/** [from] at [to] too: linked where the phone allows, so it takes no more space, and copied where it doesn't. */
internal fun linkOrCopy(from: File, to: File) {
    try {
        Files.createLink(to.toPath(), from.toPath())
    } catch (_: Exception) {
        from.copyTo(to, overwrite = true)
    }
}

/** What tells one file from another whatever it's called: two links to one file share it. Null where the phone doesn't say. */
internal fun fileKey(file: File): Any? = try {
    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey()
} catch (_: Exception) {
    null
}

/**
 * [file]'s text, or null if it isn't there. Not checked with exists() first: a delete can land
 * between the check and the read, and the screen showing it would throw.
 */
internal fun readOrNull(file: File): String? = try {
    file.readText()
} catch (_: FileNotFoundException) {
    null
}

/** Writes [text] to [file], unless its folder is deleted: nothing finishing late brings it back. */
internal fun writeInFolder(file: File, text: String) {
    try {
        if (file.parentFile?.exists() == true) file.writeText(text)
    } catch (_: FileNotFoundException) {
        // Deleted between the check and the write.
    }
}
