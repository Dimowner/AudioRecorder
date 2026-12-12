package com.dimowner.audiorecorder.v2.data.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileMoveJournalTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun journalFile() = File(tempFolder.root, "journal")

    @Test
    fun `nothing is reported before anything is begun`() {
        assertNull(FileMoveJournal(journalFile()).interrupted())
    }

    @Test
    fun `begin is reported as interrupted until cleared`() {
        val journal = FileMoveJournal(journalFile())

        journal.begin("/storage/emulated/0/Music/AudioRecorder/Record-1.m4a")
        assertEquals("/storage/emulated/0/Music/AudioRecorder/Record-1.m4a", journal.interrupted())

        journal.clear()
        assertNull(journal.interrupted())
    }

    @Test
    fun `an entry outlives the instance that wrote it`() {
        FileMoveJournal(journalFile()).begin("content://provider/document/Record-2.m4a")

        assertEquals(
            "content://provider/document/Record-2.m4a",
            FileMoveJournal(journalFile()).interrupted(),
        )
    }

    @Test
    fun `a new entry replaces the previous one`() {
        val journal = FileMoveJournal(journalFile())

        journal.begin("/a/Record-long-name-3.m4a")
        journal.begin("/b/R.m4a")

        assertEquals("/b/R.m4a", journal.interrupted())
    }

    @Test
    fun `clearing with no entry is harmless`() {
        FileMoveJournal(journalFile()).clear()
    }

    @Test
    fun `an empty journal file means no interrupted move`() {
        journalFile().writeText("  \n")

        assertNull(FileMoveJournal(journalFile()).interrupted())
    }

    @Test
    fun `a journal that cannot be written does not fail the move`() {
        val journal = FileMoveJournal(File(tempFolder.root, "no-such-dir/journal"))

        journal.begin("/a/Record-4.m4a")

        assertNull(journal.interrupted())
    }
}
