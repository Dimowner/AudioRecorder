package com.dimowner.audiorecorder.v2.data.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

/**
 * What a failed move reports: the file type and the error, never the file's name or path, which
 * are the user's.
 */
class MoveFailureTest {

    @Test
    fun `the extension is lowercase and without the dot`() {
        assertEquals("m4a", moveFileExtension("Record-1.m4a"))
        assertEquals("m4a", moveFileExtension("Record-1.M4A"))
        assertEquals("3gp", moveFileExtension("Call.3gp"))
    }

    @Test
    fun `a legacy trash file reports del`() {
        assertEquals("del", moveFileExtension("Record-1.m4a.del"))
    }

    @Test
    fun `a name without an extension reports none`() {
        assertEquals("none", moveFileExtension("Record-1"))
        assertEquals("none", moveFileExtension("Record-1."))
        assertEquals("none", moveFileExtension(".trash-Record-1"))
    }

    @Test
    fun `the trash prefix does not hide the extension`() {
        assertEquals("m4a", moveFileExtension(".trash-Record-1.m4a"))
    }

    @Test
    fun `what only looks like an extension is not reported, since it is part of the name`() {
        assertEquals("other", moveFileExtension("Interview 3.5 John"))
        assertEquals("other", moveFileExtension("Meeting.with-Anna"))
        assertEquals("other", moveFileExtension("Notes.verylongextension"))
    }

    @Test
    fun `an errno is reported without the path in front of it`() {
        val error = FileNotFoundException(
            "/storage/emulated/0/Recordings/AudioRecorder/John Smith.m4a: open failed: EACCES (Permission denied)",
        )

        val text = describeMoveError(error)

        assertEquals("FileNotFoundException: open failed: EACCES (Permission denied)", text)
    }

    @Test
    fun `a refusal from createNewFile keeps its message`() {
        assertEquals("IOException: Operation not permitted", describeMoveError(IOException("Operation not permitted")))
    }

    @Test
    fun `a name in the app's own message is hidden, and the path after it cut`() {
        val error = IOException(
            "Could not create John Smith interview.m4a in content://com.android.externalstorage.documents/tree/primary%3AMusic",
            IllegalStateException("Failed to create /storage/emulated/0/Music/John Smith interview.m4a"),
        )

        val text = describeMoveError(error, listOf("John Smith interview.m4a", "John Smith interview"))

        assertFalse(text, text.contains("John"))
        assertFalse(text, text.contains("/storage"))
        assertFalse(text, text.contains("content://"))
        assertTrue(text, text.startsWith("IOException/IllegalStateException: "))
    }

    @Test
    fun `a name of one or two characters is hidden where it stands on its own`() {
        val text = describeMoveError(
            IOException("Provider refused to create Al in content://com.android.externalstorage.documents/tree/x"),
            listOf("Al"),
        )

        assertEquals("IOException: Provider refused to create <name> in <path>", text)
    }

    @Test
    fun `the short stem of a name is hidden in front of a clash suffix`() {
        val text = describeMoveError(IOException("Could not create Jo-1.m4a"), listOf("Jo.m4a", "Jo"))

        assertEquals("IOException: Could not create <name>-1.m4a", text)
    }

    @Test
    fun `a short name is not hidden inside other words`() {
        val text = describeMoveError(IOException("Already exists: Al"), listOf("Al"))

        assertEquals("IOException: Already exists: <name>", text)
    }

    @Test
    fun `an exception without a message is reported by its classes`() {
        assertEquals(
            "IOException/SecurityException",
            describeMoveError(IOException(null as String?, SecurityException())),
        )
    }

    @Test
    fun `the text fits an analytics parameter and stays on one line`() {
        val text = describeMoveError(IOException("a\tb\nc " + "x".repeat(300)))

        assertTrue(text.length <= MAX_MOVE_ERROR_LENGTH)
        assertFalse(text.contains('\n'))
        assertFalse(text.contains('\t'))
    }
}
