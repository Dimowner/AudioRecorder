/*
 * Copyright 2021 Dmytro Ponomarenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dimowner.audiorecorder.util

import android.annotation.TargetApi
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.audio.AudioDecoder
import timber.log.Timber
import java.io.*

private const val BUFFER_SIZE = 10240
private const val MAX_INSERT_ATTEMPTS = 32

/**
 * Copies list of files into Download directory.
 * @author Dimowner
 */
/**
 * @param preparationFailures selected recordings that could not even be prepared for copying; they
 * count as failed in the result message, so a partial export is never reported as a full success.
 */
fun downloadFiles(
	context: Context,
	list: List<File>,
	preparationFailures: Int,
	listener: OnCopyListListener?,
) {
	var copied = 0
	var copiedPercent = 0
	var failed = preparationFailures
	val total = list.size + preparationFailures
	var totalSize = 0f
	for (f in list) {
		totalSize += f.length()
	}
	totalSize /= 100

	for (f in list) {
		val size = f.length()/100f
		listener?.onStartCopy(f.name)
		val copyListener = object : OnCopyListener {
			override fun isCancel(): Boolean = listener?.isCancel ?: false

			override fun onCopyProgress(percent: Int) {
				val globalProgress = copiedPercent + (percent * size) / totalSize
				listener?.onCopyProgress(globalProgress.toInt())
			}

			override fun onCanceled() {
				listener?.onCanceled()
			}

			override fun onCopyFinish(message: String) {
				copied++
				copiedPercent += ((size * 100) / totalSize).toInt()
				if (copied + failed == total) {
					if (total == 1) {
						listener?.onCopyFinish(message)
					} else if (copied == total) {
						listener?.onCopyFinish(context.resources.getQuantityString(R.plurals.downloading_success_count, copied, copied))
					} else if (failed == total) {
						listener?.onCopyFinish(context.resources.getQuantityString(R.plurals.downloading_failed_count, failed, failed))
					} else if (copied > 0 && failed > 0) {
						listener?.onCopyFinish(context.getString(R.string.downloading_success_and_fail_count, copied, failed))
					} else {
						listener?.onCopyFinish(message)
					}
				}
			}

			override fun onError(message: String) {
				failed++
				if (copied + failed == total) {
					if (total == 1) {
						listener?.onError(message)
					} else if (copied > 0 && failed > 0) {
						listener?.onCopyFinish(context.getString(R.string.downloading_success_and_fail_count, copied, failed))
					} else if (failed == total) {
						listener?.onCopyFinish(context.resources.getQuantityString(R.plurals.downloading_failed_count, failed, failed))
					}
				}
			}
		}
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			downloadFile(context, f, copyListener)
		} else {
			downloadFile28(context, f, copyListener)
		}
	}
}

/**
 * Copies file into Download directory.
 * @author Dimowner
 */
@RequiresApi(29)
fun downloadFile(context: Context, sourceFile: File, listener: OnCopyListener?) {
	val sourceName = sourceFile.name
	var isCancel = false
	if (sourceFile.exists()) {
		val mime = AudioDecoder.readRecordMime(sourceFile)
		if (!isUriFileAlreadyExists(context, sourceName)) {
			val resolver: ContentResolver = context.contentResolver
			val uri = insertDownloadEntry(resolver, sourceName, mime)
			if (uri != null) {
				try {
					val outputStream = resolver.openOutputStream(uri)
					if (outputStream != null) {
						val input = FileInputStream(sourceFile)
						val bis = BufferedInputStream(input)
						val sourceSize = bis.available()

						var size = BUFFER_SIZE
						var off = 0
						var buf = ByteArray(size)
						loop@ while (bis.available() > 0) {
							isCancel = listener?.isCancel ?: false
							if (isCancel) break@loop
							if (bis.available() < size) {
								size = bis.available()
								buf = ByteArray(size)
							}
							off += bis.read(buf, 0, size)
							outputStream.write(buf)
							listener?.onCopyProgress((100f * off.toFloat() / sourceSize.toFloat()).toInt())
						}
						outputStream.flush()
						outputStream.close()
						bis.close()
						input.close()
						if (isCancel) {
							resolver.delete(uri, null, null)
							listener?.onCanceled()
						} else {
							listener?.onCopyFinish(context.resources.getString(R.string.downloading_success, sourceName))
						}
					} else {
						resolver.delete(uri, null, null)
						listener?.onError(context.resources.getString(R.string.downloading_failed, sourceName))
					}
				} catch (e: IOException) {
					Timber.e(e)
					resolver.delete(uri, null, null)
					listener?.onError(context.resources.getString(R.string.downloading_failed, sourceName))
				}
			} else {
				listener?.onError(context.resources.getString(R.string.downloading_failed, sourceName))
			}
		} else {
			listener?.onError(context.resources.getString(R.string.downloading_failed_file_already_exists, sourceName))
		}
	} else {
		listener?.onError(context.resources.getString(R.string.downloading_failed, sourceName))
	}
}

private fun downloadFile28(context: Context, sourceFile: File, listener: OnCopyListener?) {
	val sourceName = sourceFile.name
	val created = FileUtil.createFile(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), sourceName)
	if (created != null) {
		FileUtil.copyFile(sourceFile, created,
				object : FileUtil.FileOnCopyListener {
					override fun isCancel(): Boolean {
						return listener?.isCancel ?: false
					}

					override fun onCopyProgress(percent: Int) {
						listener?.onCopyProgress(percent)
					}

					override fun onCanceled() {
						listener?.onCanceled()
					}

					override fun onCopyFinish(message: String?) {
						listener?.onCopyFinish(context.resources.getString(R.string.downloading_success, sourceName))
					}

					override fun onError(message: String?) {
						listener?.onError(context.resources.getString(R.string.downloading_failed, sourceName))
					}
				})
	} else {
		listener?.onError(context.resources.getString(R.string.downloading_failed, sourceName))
	}
}

fun copyFileToDir(context: Context, sourceFile: File, destinationFile: File, listener: OnCopyListener?) {
	val sourceName = sourceFile.name
	FileUtil.copyFile(sourceFile, destinationFile,
		object : FileUtil.FileOnCopyListener {
			override fun isCancel(): Boolean {
				return listener?.isCancel ?: false
			}

			override fun onCopyProgress(percent: Int) {
				listener?.onCopyProgress(percent)
			}

			override fun onCanceled() {
				listener?.onCanceled()
			}

			override fun onCopyFinish(message: String?) {
				listener?.onCopyFinish(sourceName)
			}

			override fun onError(message: String?) {
				listener?.onError(sourceName)
			}
		})
}

/**
 * Inserts a new entry into the Downloads collection.
 *
 * MediaStore makes the display name unique by looking at the file system, but the uniqueness of
 * the underlying `_data` column is enforced by the database. When a stale row points to a path
 * that no longer exists on disk (file removed outside of MediaStore, app reinstalled, etc.)
 * MediaStore keeps the requested name and the insert fails with a UNIQUE constraint violation.
 * In that case retry with an explicitly uniquified name.
 *
 * @return Uri of the created entry or null if it was not possible to create it.
 */
@RequiresApi(29)
private fun insertDownloadEntry(resolver: ContentResolver, name: String, mime: String?): Uri? {
	val nameNoExt = FileUtil.removeFileExtension(name)
	val extension = name.removePrefix(nameNoExt)
	for (attempt in 0..MAX_INSERT_ATTEMPTS) {
		val displayName = if (attempt == 0) name else "$nameNoExt ($attempt)$extension"
		val contentValues = ContentValues()
		contentValues.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
		contentValues.put(MediaStore.MediaColumns.MIME_TYPE, mime)
		contentValues.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
		try {
			return resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
		} catch (e: SQLiteConstraintException) {
			Timber.w(e, "Failed to insert %s into Downloads, retrying with a unique name", displayName)
		} catch (e: IllegalArgumentException) {
			Timber.e(e)
			return null
		} catch (e: IllegalStateException) {
			Timber.e(e)
			return null
		}
	}
	return null
}

@RequiresApi(29)
private fun isUriFileAlreadyExists(context: Context, name: String): Boolean {
	val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
	val selection = MediaStore.MediaColumns.DISPLAY_NAME + " = ? AND " +
			MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?"
	val selectionArgs = arrayOf(name, "%" + Environment.DIRECTORY_DOWNLOADS + "%")
	val cursor = context.contentResolver.query(
		MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs, null, null
	)
	cursor.use {
		if (it != null && it.moveToFirst()) {
			do {
				if (name.equals(it.getString(0), ignoreCase = true)) {
					return true
				}
			} while (it.moveToNext())
		}
	}
	return false
}
