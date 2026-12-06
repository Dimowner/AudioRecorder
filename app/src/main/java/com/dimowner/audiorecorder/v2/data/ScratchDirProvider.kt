package com.dimowner.audiorecorder.v2.data

import java.io.File

/**
 * Supplies the app-private directory for intermediate files — PCM buffers, tag-rewrite
 * temporaries, AAC frame index sidecars, crash-recovery scratch.
 *
 * Scratch files cannot sit next to a recording once recordings live in shared storage:
 * MediaProvider validates a new file's extension against the collection it is created in and
 * rejects anything that is not audio.
 *
 * This is a one-method seam rather than a `Context` so that the audio classes needing scratch space
 * stay constructible in plain JVM tests, where passing `ScratchDirProvider { null }` reproduces the
 * old behaviour of working alongside the source file.
 */
fun interface ScratchDirProvider {

    /**
     * The scratch directory, or null when none is available — callers must then fall back to the
     * source file's own directory rather than failing.
     */
    fun get(): File?
}
