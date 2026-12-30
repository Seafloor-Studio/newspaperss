package com.app.newspaperss.listen

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoreFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    /** An edition's folder deleted while its audio was being made or fetched stays deleted. */
    @Test
    fun aWriteThatFinishesAfterItsFolderIsDeletedBringsNothingBack() {
        val folder = tmp.newFolder("7")
        val note = File(folder, "voice")
        writeInFolder(note, "HEART")
        assertEquals("HEART", readOrNull(note))

        folder.deleteRecursively()
        writeInFolder(note, "HEART")

        assertFalse(folder.exists())
        assertNull(readOrNull(note))
    }
}
