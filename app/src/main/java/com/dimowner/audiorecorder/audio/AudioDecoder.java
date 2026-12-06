/*
 * Copyright 2020 Dmytro Ponomarenko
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

package com.dimowner.audiorecorder.audio;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import com.dimowner.audiorecorder.ARApplication;
import com.dimowner.audiorecorder.AppConstants;
import com.dimowner.audiorecorder.IntArrayList;
import com.dimowner.audiorecorder.app.info.RecordInfo;
import com.dimowner.audiorecorder.util.FileUtil;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import androidx.annotation.NonNull;
import timber.log.Timber;

import static com.dimowner.audiorecorder.AppConstants.SUPPORTED_EXT;

/**
 * Created on 14.03.2020.
 * @author Dimowner
 */
public class AudioDecoder {
	private static final int QUEUE_INPUT_BUFFER_EFFECTIVE = 1; // Most effective and fastest
	private static final int QUEUE_INPUT_BUFFER_SIMPLE = 2;	// Less effective and slower

	private float dpPerSec = AppConstants.SHORT_RECORD_DP_PER_SECOND;

	private int sampleRate;
	private int channelCount;
	private int[] oneFrameAmps;
	private int frameIndex = 0;

	private long duration;
	private static final String TRASH_EXT = "del";

	private IntArrayList gains;

	private AudioDecoder() {
	}

	/** What is decoded: a file, or a document in a folder the user picked. */
	private interface Source {
		/** Points [extractor] at the audio. */
		void open(@NonNull MediaExtractor extractor) throws IOException;

		/** File name, extension included, for the supported-format check and messages. */
		@NonNull String name();

		/** Size in bytes, or 0 or less when unknown; only used for the progress. */
		long length();
	}

	private static final class FileSource implements Source {
		private final File file;

		FileSource(File file) {
			this.file = file;
		}

		@Override
		public void open(@NonNull MediaExtractor extractor) throws IOException {
			extractor.setDataSource(file.getPath());
		}

		@NonNull
		@Override
		public String name() {
			return file.getName();
		}

		@Override
		public long length() {
			return file.length();
		}
	}

	/**
	 * A document opened through its provider. A content Uri has no File, so the extractor is given
	 * a file descriptor; it may be closed as soon as setDataSource returns.
	 */
	private static final class DocumentSource implements Source {
		private final Context context;
		private final Uri uri;
		private final String name;
		private long length = -1;

		DocumentSource(Context context, Uri uri, String name) {
			this.context = context.getApplicationContext();
			this.uri = uri;
			this.name = name;
		}

		@Override
		public void open(@NonNull MediaExtractor extractor) throws IOException {
			try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r")) {
				if (fd == null) {
					throw new FileNotFoundException("No file descriptor for " + uri);
				}
				length = fd.getStatSize();
				extractor.setDataSource(fd.getFileDescriptor());
			} catch (SecurityException e) {
				throw new IOException("No access to " + uri, e);
			}
		}

		@NonNull
		@Override
		public String name() {
			return name;
		}

		@Override
		public long length() {
			return length;
		}
	}

	public static void decode(@NonNull String fileName, @NonNull AudioDecodingListener decodeListener) {
		try {
			File file = new File(fileName);
			if (!file.exists()) {
				throw new java.io.FileNotFoundException(fileName);
			}
			decode(new FileSource(file), decodeListener);
		} catch (Exception e) {
			decodeListener.onError(e);
		}
	}

	/**
	 * Decodes the document at [uri], a recording in a folder the user picked, named [displayName]
	 * (extension included). Reports to [decodeListener] as [decode] for a file does.
	 */
	public static void decodeDocument(
			@NonNull Context context,
			@NonNull Uri uri,
			@NonNull String displayName,
			@NonNull AudioDecodingListener decodeListener
	) {
		try {
			decode(new DocumentSource(context, uri, displayName), decodeListener);
		} catch (Exception e) {
			decodeListener.onError(e);
		}
	}

	private static void decode(@NonNull Source source, @NonNull AudioDecodingListener decodeListener)
			throws IOException {
		String name = source.name().toLowerCase();
		String[] components = name.split("\\.");
		if (components.length < 2) {
			throw new IOException("No extension: " + source.name());
		}
		if (!Arrays.asList(SUPPORTED_EXT).contains(components[components.length - 1])) {
			throw new IOException("Unsupported format: " + source.name());
		}
		AudioDecoder decoder = new AudioDecoder();
		decoder.decodeFile(source, decodeListener, QUEUE_INPUT_BUFFER_EFFECTIVE);
	}

	private int calculateSamplesPerFrame() {
		return (int)(sampleRate / dpPerSec);
	}

	private void decodeFile(@NonNull final Source mInputFile, @NonNull final AudioDecodingListener decodeListener, final int queueType)
			throws IOException, OutOfMemoryError, IllegalStateException {
		gains = new IntArrayList();
		final MediaExtractor extractor = new MediaExtractor();
		MediaFormat format = null;
		int i;

		mInputFile.open(extractor);
		int numTracks = extractor.getTrackCount();
		// find and select the first audio track present in the file.
		for (i = 0; i < numTracks; i++) {
			format = extractor.getTrackFormat(i);
			try {
				if (format.getString(MediaFormat.KEY_MIME).startsWith("audio/")) {
					extractor.selectTrack(i);
					break;
				}
			} catch (Exception e) {
				Timber.e(e);
			}
		}

		if (i == numTracks || format == null) {
			throw new IOException("No audio track found in " + mInputFile.name());
		}
		try {
			channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
		} catch (Exception e) {
			throw new IOException("Could not read channel count from " + mInputFile.name(), e);
		}
		try {
			sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
		} catch (Exception e) {
			throw new IOException("Could not read sample rate from " + mInputFile.name(), e);
		}
		try {
			if (format.containsKey(MediaFormat.KEY_DURATION)) {
				duration = format.getLong(MediaFormat.KEY_DURATION);
			}
		} catch (Exception e) {
			Timber.e(e);
		}

		//TODO: Make waveform independent from dpPerSec!!!
		dpPerSec = ARApplication.getDpPerSecond((float) duration/1000000f);
		oneFrameAmps = new int[calculateSamplesPerFrame() * channelCount];

		String mimeType;
		try {
			mimeType = format.getString(MediaFormat.KEY_MIME);
		} catch (Exception e) {
			throw new IOException("Could not read MIME type from " + mInputFile.name(), e);
		}
		if (mimeType == null || mimeType.isEmpty()) {
			throw new IOException("Empty MIME type for " + mInputFile.name());
		}
		//Start decoding
		MediaCodec decoder = MediaCodec.createDecoderByType(mimeType);

		decodeListener.onStartProcessing(duration, channelCount, sampleRate);
		decoder.setCallback(new MediaCodec.Callback() {

			private boolean mOutputEOS = false;
			private boolean mInputEOS = false;
			private long decoded = 0;
			private long totalSize = mInputFile.length();
			private int percent = 0;

			@Override
			public void onError(@NonNull MediaCodec codec, @NonNull MediaCodec.CodecException exception) {
				Timber.e(exception);
				if (queueType == QUEUE_INPUT_BUFFER_EFFECTIVE) {
					try {
						AudioDecoder decoder = new AudioDecoder();
						decoder.decodeFile(mInputFile, decodeListener, QUEUE_INPUT_BUFFER_SIMPLE);
					} catch (IllegalStateException | IOException | OutOfMemoryError e) {
						decodeListener.onError(exception);
					}
				} else {
					decodeListener.onError(exception);
				}
			}

			@Override
			public void onOutputFormatChanged(@NonNull MediaCodec codec, @NonNull MediaFormat format) {
			}

			@Override
			public void onInputBufferAvailable(@NonNull MediaCodec codec, int index) {
				if (mOutputEOS | mInputEOS) return;
				if (decodeListener.isCanceled()) {
					codec.queueInputBuffer(index, 0, 0, -1, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
					mInputEOS = true;
					return;
				}
				try {
					ByteBuffer inputBuffer = codec.getInputBuffer(index);
					if (inputBuffer == null) return;
					long sampleTime = 0;
					int result;
					if (queueType == QUEUE_INPUT_BUFFER_EFFECTIVE) {
						int total = 0;
						boolean advanced = false;
						int maxresult = 0;
						do {
							result = extractor.readSampleData(inputBuffer, total);
							if (result >= 0) {
								total += result;
								sampleTime = extractor.getSampleTime();
								advanced = extractor.advance();
								maxresult = Math.max(maxresult, result);
							}
						} while (result >= 0 && total < maxresult * 5 && advanced && inputBuffer.capacity() - inputBuffer.limit() > maxresult*3);//3 it is just for insurance. When remove it crash happens. it is ok if replace it by 2 number.
						decoded += total;
						if (total > 0) {
							if (advanced) {
								codec.queueInputBuffer(index, 0, total, sampleTime, 0);
							} else {
								// Last chunk: queue the data together with the EOS flag so it
								// is not discarded. Without this, short files (e.g. <2 s WAV
								// at 8 kHz) where all audio fits in a single read result in an
								// empty gains array and a blank waveform.
								codec.queueInputBuffer(index, 0, total, sampleTime, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
								mInputEOS = true;
							}
						} else {
							codec.queueInputBuffer(index, 0, 0, -1, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
							mInputEOS = true;
						}
					} else {
						//If QUEUE_INPUT_BUFFER_EFFECTIVE failed then trying this way.
						result = extractor.readSampleData(inputBuffer, 0);
						decoded += result;
						if (result >= 0) {
							sampleTime = extractor.getSampleTime();
							codec.queueInputBuffer(index, 0, result, sampleTime, 0);
							extractor.advance();
						} else {
							codec.queueInputBuffer(index, 0, 0, -1, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
							mInputEOS = true;
						}
					}
				} catch (IllegalStateException | IllegalArgumentException e) {
					Timber.e(e);
				}
				// A provider may not report the size; the progress then only reaches 100 at the end.
				int curProgress = totalSize > 0 ? (int)(100*decoded/(float)totalSize) : 0;
				if (curProgress != percent) {
					percent = curProgress;
					decodeListener.onProcessingProgress(percent);
				}
			}

			@Override
			public void onOutputBufferAvailable(@NonNull MediaCodec codec, int index, @NonNull MediaCodec.BufferInfo info) {
				try {
					ByteBuffer outputBuffer = codec.getOutputBuffer(index);
					if (outputBuffer != null) {
						outputBuffer.rewind();
						outputBuffer.order(ByteOrder.LITTLE_ENDIAN);
						while (outputBuffer.remaining() > 0) {
							oneFrameAmps[frameIndex] = outputBuffer.getShort();
							frameIndex++;
							if (frameIndex >= oneFrameAmps.length) {
								int j;
								int gain, value;
								gain = -1;
								for (j = 0; j < oneFrameAmps.length; j += channelCount) {
									value = 0;
									for (int k = 0; k < channelCount; k++) {
										value += oneFrameAmps[j + k];
									}
									value /= channelCount;
									if (gain < value) {
										gain = value;
									}
								}
								gains.add((int) Math.sqrt(Math.max(gain, 0)));
								frameIndex = 0;
							}
						}
					}

					mOutputEOS |= ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0);
					codec.releaseOutputBuffer(index, false);

					if (mOutputEOS) {
						// Emit the final partial frame (if any samples accumulated but
						// did not yet fill a complete frame). Without this, recordings
						// whose total sample count is not a multiple of the frame size
						// silently drop the trailing samples; for very short files this
						// can mean ALL samples are lost.
						if (frameIndex > 0) {
							int j;
							int gain = -1, value;
							for (j = 0; j < frameIndex; j += channelCount) {
								value = 0;
								for (int k = 0; k < channelCount && j + k < frameIndex; k++) {
									value += oneFrameAmps[j + k];
								}
								value /= channelCount;
								if (gain < value) {
									gain = value;
								}
							}
							gains.add((int) Math.sqrt(Math.max(gain, 0)));
							frameIndex = 0;
						}
						if (decodeListener.isCanceled()) {
							decodeListener.onProcessingCancel();
						} else {
							decodeListener.onProcessingProgress(100);
							decodeListener.onFinishProcessing(gains.getData(), duration);
						}
						codec.stop();
						codec.release();
						extractor.release();
					}
				} catch (IllegalStateException e) {
					Timber.e(e);
				}
			}
		});
		decoder.configure(format, null, null, 0);
		decoder.start();
	}

	public static RecordInfo readRecordInfo(@NonNull final File inputFile)
			throws OutOfMemoryError, IllegalStateException {

		boolean isInTrash = false;
		try {
			if (!inputFile.exists()) {
				throw new java.io.FileNotFoundException(inputFile.getAbsolutePath());
			}
			String name = inputFile.getName().toLowerCase();
			String[] components = name.split("\\.");
			if (components.length < 2) {
				throw new IOException();
			}
			isInTrash = TRASH_EXT.equalsIgnoreCase(components[components.length - 1]);
			if (!isInTrash && !FileUtil.isSupportedExtension(components[components.length - 1])) {
				throw new IOException();
			}

			final MediaExtractor extractor = new MediaExtractor();
			MediaFormat format = null;
			int i;

			extractor.setDataSource(inputFile.getPath());
			int numTracks = extractor.getTrackCount();
			// find and select the first audio track present in the file.
			for (i = 0; i < numTracks; i++) {
				format = extractor.getTrackFormat(i);
				try {
					if (format.getString(MediaFormat.KEY_MIME).startsWith("audio/")) {
						extractor.selectTrack(i);
						break;
					}
				} catch (Exception e) {
					Timber.e(e);
				}
			}

			if (i == numTracks || format == null) {
				throw new IOException("No audio track found in " + inputFile.toString());
			}
			int channelCount;
			try {
				if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
					channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
				} else {
					channelCount = 0;
				}
			} catch (Exception e) {
				Timber.e(e);
				channelCount = 0;
			}
			int sampleRate;
			try {
				if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
					sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
				} else {
					sampleRate = 0;
				}
			} catch (Exception e) {
				Timber.e(e);
				sampleRate = 0;
			}

			long duration;
			try {
				if (format.containsKey(MediaFormat.KEY_DURATION)) {
					duration = format.getLong(MediaFormat.KEY_DURATION);
				} else {
					duration = 0;
				}
			} catch (Exception e) {
				Timber.e(e);
				duration = 0;
			}

			int bitrate;
			try {
				if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
					bitrate = format.getInteger(MediaFormat.KEY_BIT_RATE);
				} else if (duration > 0) {
					int estimated = (int) (inputFile.length() * 8000000L / duration);
					bitrate = snapToStandardBitrate(estimated);
				} else {
					bitrate = 0;
				}
			} catch (Exception e) {
				Timber.e(e);
				bitrate = 0;
			}

			String mimeType;
			try {
				mimeType= format.getString(MediaFormat.KEY_MIME);
			} catch (Exception e) {
				Timber.e(e);
				mimeType = "";
			}

			return new RecordInfo(
					FileUtil.removeFileExtension(inputFile.getName()),
					readFileFormat(inputFile, mimeType),
					duration,
					inputFile.length(),
					inputFile.getAbsolutePath(),
					inputFile.lastModified(),
					sampleRate,
					channelCount,
					bitrate,
					isInTrash
			);
		} catch (Exception e) {
			Timber.e(e);
			return new RecordInfo(
					FileUtil.removeFileExtension(inputFile.getName()), "", 0, inputFile.length(),
					inputFile.getAbsolutePath(), inputFile.lastModified(), 0, 0, 0, isInTrash
			);
		}
	}

	public static String readRecordMime(@NonNull final File inputFile) {
		try {
			if (!inputFile.exists()) {
				throw new java.io.FileNotFoundException(inputFile.getAbsolutePath());
			}
			String name = inputFile.getName().toLowerCase();
			String[] components = name.split("\\.");
			if (components.length < 2) {
				throw new IOException();
			}

			final MediaExtractor extractor = new MediaExtractor();
			MediaFormat format = null;
			int i;

			extractor.setDataSource(inputFile.getPath());
			int numTracks = extractor.getTrackCount();
			// find and select the first audio track present in the file.
			for (i = 0; i < numTracks; i++) {
				format = extractor.getTrackFormat(i);
				try {
					if (format.getString(MediaFormat.KEY_MIME).startsWith("audio/")) {
						extractor.selectTrack(i);
						break;
					}
				} catch (Exception e) {
					Timber.e(e);
				}
			}

			if (i == numTracks || format == null) {
				throw new IOException("No audio track found in " + inputFile.toString());
			}

			String mimeType;
			try {
				if (format.containsKey(MediaFormat.KEY_MIME)) {
					mimeType = format.getString(MediaFormat.KEY_MIME);
				} else {
					mimeType = "";
				}
			} catch (Exception e) {
				Timber.e(e);
				mimeType = "";
			}
			return mimeType;
		} catch (Exception e) {
			Timber.e(e);
		}
		return "audio/*";
	}

	private static int snapToStandardBitrate(int estimatedBitrate) {
		int[] standardBitrates = {12000, 24000, 48000, 96000, 128000, 192000, 256000, 288000};
		int closest = standardBitrates[0];
		int minDiff = Math.abs(estimatedBitrate - closest);
		for (int standard : standardBitrates) {
			int diff = Math.abs(estimatedBitrate - standard);
			if (diff < minDiff) {
				minDiff = diff;
				closest = standard;
			}
		}
		// If the estimated logic is off by more than 20% from the closest standard, keep the estimate just in case
		if (minDiff > closest * 0.2f) {
			return estimatedBitrate;
		}
		return closest;
	}

	private static String readFileFormat(File file, String mime) {
		String name = file.getName().toLowerCase();
		if (name.contains(AppConstants.FORMAT_M4A) || (mime != null && mime.contains("audio") && mime.contains("mp4a"))) {
			return AppConstants.FORMAT_M4A;
		} else if (name.contains(AppConstants.FORMAT_WAV) || (mime != null && mime.contains("audio") && mime.contains("raw"))) {
			return AppConstants.FORMAT_WAV;
		} else if (name.contains(AppConstants.FORMAT_3GP) || (mime != null && mime.contains("audio") && mime.contains("3gpp"))) {
			return AppConstants.FORMAT_3GP;
		} else if (name.contains(AppConstants.FORMAT_3GPP)) {
			return AppConstants.FORMAT_3GPP;
		} else if (name.contains(AppConstants.FORMAT_MP3) || (mime != null && mime.contains("audio") && mime.contains("mpeg"))) {
			return AppConstants.FORMAT_MP3;
		} else if (name.contains(AppConstants.FORMAT_AMR)) {
			return AppConstants.FORMAT_AMR;
		} else if (name.contains(AppConstants.FORMAT_AAC)) {
			return AppConstants.FORMAT_AAC;
		} else if (name.contains(AppConstants.FORMAT_MP4)) {
			return AppConstants.FORMAT_MP4;
		} else if (name.contains(AppConstants.FORMAT_OGG)) {
			return AppConstants.FORMAT_OGG;
		} else if (name.contains(AppConstants.FORMAT_FLAC) || (mime != null && mime.contains("audio") && mime.contains(AppConstants.FORMAT_FLAC))) {
			return AppConstants.FORMAT_FLAC;
		}
		return "";

	}
}
