package com.dimowner.audiorecorder.v2.data

/**
 * Prefix of the name a recording's file carries while the recording is in the trash.
 *
 * A leading dot is what hides it. MediaProvider does not file a dot-named file as media, so music
 * players and other apps reading MediaStore stop seeing it, and file managers hide it unless asked
 * to show hidden files. The extension is left alone, so the file keeps passing the "audio only"
 * check shared storage applies to what is created or renamed there, and decoders and taggers can
 * still tell its format.
 *
 * Not `.trashed-`: MediaProvider keeps that prefix, followed by a timestamp, for its own trash
 * and would read this app's names as its own.
 */
internal const val TRASHED_NAME_PREFIX = ".trash-"

/** Whether [fileName], a file's name without its directory, is the hidden name of a trashed file. */
internal fun isTrashedFileName(fileName: String): Boolean = fileName.startsWith(TRASHED_NAME_PREFIX)

/** The name a file is given in the trash. A name that already is one is returned as it is. */
internal fun trashedFileName(fileName: String): String =
    if (isTrashedFileName(fileName)) fileName else TRASHED_NAME_PREFIX + fileName

/** The name a trashed file goes back to. A name that is not a trashed one is returned as it is. */
internal fun restoredFileName(fileName: String): String = fileName.removePrefix(TRASHED_NAME_PREFIX)
