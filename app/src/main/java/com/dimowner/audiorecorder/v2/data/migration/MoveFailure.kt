package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.analytics.ANALYTICS_VALUE_NONE
import com.dimowner.audiorecorder.v2.analytics.analyticsClassName
import com.dimowner.audiorecorder.v2.analytics.withoutPaths

/**
 * Where in [RecordsStorageMover.move] a record's move stopped, in the order a move goes through
 * them. [label] is stored in [MoveFailureLedger] and sent to analytics: keep the labels stable.
 */
enum class MoveStage(val label: String) {
    /** The source is in a picked folder that is out of reach (an SD card that is out). */
    UNREACHABLE_FOLDER("unreachable_folder"),

    /** The provider of a picked folder reports no size for the source, so no copy can be verified. */
    SIZE_UNKNOWN("size_unknown"),

    /** The provider of a picked folder reports no name for the source. */
    READ_NAME("read_name"),

    /** The file or document the copy goes into could not be created. */
    CREATE("create"),

    /** Reading the source or writing the copy failed. */
    COPY("copy"),

    /** The copy does not have the size of the source. */
    VERIFY("verify"),

    /** The record's row could not be pointed at the copy: it changed meanwhile. */
    REPOINT("repoint"),

    /**
     * After the row was pointed at the copy. The record has moved by then, so nothing here fails
     * it: a source that cannot be deleted is only a duplicate left behind.
     */
    DELETE_SOURCE("delete_source");

    /**
     * Whether a failure here counts towards leaving the record where it is. A folder that is out
     * of reach is no fault of the record, and comes back when the SD card does.
     */
    val counts: Boolean get() = this != UNREACHABLE_FOLDER

    companion object {
        fun fromLabel(label: String): MoveStage? = entries.firstOrNull { it.label == label }
    }
}

/** What kind of place a copy was going to. [label] is sent to analytics: keep the labels stable. */
enum class MoveTargetKind(val label: String) {
    /** [com.dimowner.audiorecorder.v2.data.RecordsDestination.Directory.dir]: shared audio or private storage. */
    AUDIO_DIR("audio_dir"),

    /** [com.dimowner.audiorecorder.v2.data.RecordsDestination.Directory.nonAudioDir]. */
    NON_AUDIO_DIR("non_audio_dir"),

    /** A picked folder. */
    DOCUMENT_TREE("document_tree"),
}

/**
 * Why a record's move failed.
 *
 * @property stage where it stopped.
 * @property extension the source's extension, see [moveFileExtension].
 * @property target where the copy was going.
 * @property errorText what went wrong, for [MoveFailureLedger] and analytics: the exception as
 * [describeMoveError] gives it, or a short description when nothing was thrown. Never a file name
 * or path.
 * @property error what was thrown, if anything was.
 */
class MoveFailure(
    val stage: MoveStage,
    val extension: String,
    val target: MoveTargetKind,
    val errorText: String,
    val error: Throwable? = null,
)

/** Longest error text kept: what Firebase keeps of a parameter value. */
internal const val MAX_MOVE_ERROR_LENGTH = 100

/** The longest extension reported as it is; a longer one is more likely part of a name. */
private const val MAX_EXTENSION_LENGTH = 8

/** An errno as libcore spells it at the end of a message: `open failed: EACCES (Permission denied)`. */
private val ERRNO_TEXT = Regex("""(?:[a-z_]+ failed: )?E[A-Z0-9]+ \([^()]*\)$""")

private const val NAME_PLACEHOLDER = "<name>"

/** Names at least this long are hidden wherever they appear; shorter ones only as whole words. */
private const val MIN_NAME_TO_HIDE_ANYWHERE = 3

/**
 * The extension of [fileName] as reported for a failed move: lowercase, without the dot, `none`
 * when it has none, `del` for a V1 trash file (`Record.m4a.del`), and `other` for anything that
 * does not look like an extension, which could be part of the name the user gave it
 * ("Interview 3.5 John").
 */
fun moveFileExtension(fileName: String): String {
    val dot = fileName.lastIndexOf('.')
    // A leading dot only hides the file, as the trash does: ".trash-Record" has no extension.
    if (dot <= 0 || dot == fileName.length - 1) return ANALYTICS_VALUE_NONE
    val extension = fileName.substring(dot + 1).lowercase()
    return if (extension.length <= MAX_EXTENSION_LENGTH && extension.all { it in 'a'..'z' || it in '0'..'9' }) {
        extension
    } else {
        "other"
    }
}

/**
 * [error] as `Class: detail`, for [MoveFailureLedger] and analytics. The detail is the errno when
 * a message in the chain ends with one, since that is what tells the failures apart and the path
 * before it would cut [withoutPaths] short; otherwise the innermost message. Each name in
 * [namesToHide] is replaced, because the app's own messages name the file without a path
 * ("Could not create Record-1.m4a in content://…"), and [withoutPaths] cuts the rest at the
 * first path. A name shorter than [MIN_NAME_TO_HIDE_ANYWHERE] is replaced only as a whole word.
 */
fun describeMoveError(error: Throwable, namesToHide: Collection<String> = emptyList()): String {
    val chain = generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }.take(8).toList()
    val messages = chain.mapNotNull { it.message?.trim()?.takeIf { message -> message.isNotEmpty() } }
    val errno = messages.firstNotNullOfOrNull { ERRNO_TEXT.find(it)?.value }
    val detail = errno ?: messages.lastOrNull()?.let { hideNames(it, namesToHide).withoutPaths() }
    val outer = error.analyticsClassName()
    val inner = chain.last().analyticsClassName()
    val classes = if (inner == outer) outer else "$outer/$inner"
    val text = if (detail == null) classes else "$classes: $detail"
    return text.replace('\t', ' ').replace('\n', ' ').take(MAX_MOVE_ERROR_LENGTH)
}

private fun hideNames(message: String, names: Collection<String>): String =
    names.map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sortedByDescending { it.length }
        .fold(message) { text, name ->
            if (name.length >= MIN_NAME_TO_HIDE_ANYWHERE) {
                text.replace(name, NAME_PLACEHOLDER)
            } else {
                // A name of one or two characters ("Al", the stem of "Jo-1.m4a") is still the
                // user's, but hidden inside other words it would mangle every word holding it.
                // Hidden where it stands on its own: not next to a letter or a digit.
                text.replace(Regex("(?<![\\p{L}\\p{N}])${Regex.escape(name)}(?![\\p{L}\\p{N}])"), NAME_PLACEHOLDER)
            }
        }
