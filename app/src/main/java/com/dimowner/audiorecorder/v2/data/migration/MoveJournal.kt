package com.dimowner.audiorecorder.v2.data.migration

import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Remembers the destination file a move is writing, so that a copy cut short by the process dying
 * can be found and removed afterwards.
 *
 * [RecordsStorageMover] cleans up a failed copy itself, but only in code that runs: a force-stop or
 * a low-memory kill ends the process mid-copy, and the half-written file stays behind under its
 * final name, in a folder other apps read. It could not be told apart from a recording by looking
 * at the folder, and guessing — "an unreferenced file named like the source" — risks deleting a
 * user's own file. The journal names exactly the file this app created and had not finished.
 */
interface MoveJournal {

    /**
     * Notes that [target] is about to be written. Best effort: a move is not worth failing over a
     * journal that could not be written, it just goes unprotected.
     */
    fun begin(target: String)

    /** The file a previous move was writing when it was cut off, or null if none was. */
    fun interrupted(): String?

    /** Forgets the current entry: the move finished, or its file has been dealt with. */
    fun clear()
}

/**
 * [MoveJournal] kept in a single file.
 *
 * Synced to disk before [begin] returns — a buffered write could be lost with the very kill it
 * exists to survive. Meant to live in a directory that is not backed up: restoring an entry onto
 * another device would name a path that means something else there.
 */
class FileMoveJournal(private val file: File) : MoveJournal {

    override fun begin(target: String) {
        try {
            FileOutputStream(file).use { output ->
                output.write(target.toByteArray())
                output.fd.sync()
            }
        } catch (e: IOException) {
            Timber.w(e, "Could not write the move journal, an interrupted copy would go unnoticed")
        }
    }

    override fun interrupted(): String? = try {
        if (file.exists()) file.readText().takeIf { it.isNotBlank() } else null
    } catch (e: IOException) {
        Timber.w(e, "Could not read the move journal")
        null
    }

    override fun clear() {
        if (file.exists() && !file.delete()) {
            Timber.w("Could not delete the move journal %s", file.absolutePath)
        }
    }
}
