package com.dimowner.audiorecorder.v2.data

import com.dimowner.audiorecorder.v2.data.extensions.isAcceptedInAudioCollection
import java.io.File

/**
 * Where finished recordings belong for the current storage location: a directory on the
 * filesystem, or a folder the user picked through the Storage Access Framework.
 */
sealed interface RecordsDestination {

    /**
     * Private or shared storage; `Record.path` is an absolute path inside [dir] or [nonAudioDir].
     *
     * @property nonAudioDir Where files [dir] refuses go, or null when [dir] takes anything. Set
     * for shared storage only: MediaProvider lets only audio types into `Music/` and `Recordings/`
     * (see [isAcceptedInAudioCollection]), so a `.3gp`, a V1 trash file (`.m4a.del`) or a file
     * without an extension needs a home next to it.
     */
    data class Directory(val dir: File, val nonAudioDir: File? = null) : RecordsDestination {

        /** The directory a file called [fileName] belongs in. */
        fun dirFor(fileName: String): File =
            if (nonAudioDir != null && !isAcceptedInAudioCollection(fileName)) nonAudioDir else dir

        /** Every directory a record can sit in and still count as being at this destination. */
        val directories: List<File> get() = listOfNotNull(dir, nonAudioDir)
    }

    /** A user-picked folder; `Record.path` is a document Uri built under [treeUri]. */
    data class DocumentTree(val treeUri: String) : RecordsDestination
}
