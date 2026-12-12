/*
 * Copyright 2018 Dmytro Ponomarenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dimowner.audiorecorder;

import android.app.PendingIntent;
import android.os.Build;

/**
 * AppConstants that may be used in multiple classes.
 */
public class AppConstants {

	private AppConstants() {}
	static {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
			PENDING_INTENT_FLAGS = PendingIntent.FLAG_IMMUTABLE;
		} else {
			PENDING_INTENT_FLAGS = 0;
		}
	}

	public static final int PENDING_INTENT_FLAGS;

	public static final String PREF_NAME = "com.dimowner.audiorecorder.data.PrefsImpl";
	public static final String PREF_KEY_IS_APP_V2 = "pref_is_app_v2";
	/** Written by V2's PrefsV2Impl; V1 clears it when handing over to V2. */
	public static final String PREF_KEY_IS_RECORDS_STORAGE_MIGRATED = "pref_key_is_records_storage_migrated";
	public static final String PREF_KEY_IS_LEGACY_APP_USER = "is_legacy_app_user";
	public static final String PREF_KEY_SWITCH_TO_V2_DIALOG_DISMISSED_TIME = "pref_switch_to_v2_dialog_dismissed_time";
	public static final String PREF_KEY_IS_FIRST_RUN = "is_first_run";
	public static final String PREF_KEY_RECORD_COUNTER = "record_counter";
	public static final String PREF_KEY_KEEP_SCREEN_ON = "keep_screen_on";
	public static final String PREF_KEY_ACTIVE_RECORD = "active_record";
	public static final String PREF_KEY_IS_DATABASE_MIGRATED_TO_ROOM = "pref_key_is_database_migrated_to_room";
	//Recording prefs.
	public static final String PREF_KEY_SETTING_RECORDING_FORMAT = "setting_recording_format";
	public static final String PREF_KEY_SETTING_BITRATE = "setting_bitrate";
	public static final String PREF_KEY_SETTING_SAMPLE_RATE = "setting_sample_rate";
	public static final String PREF_KEY_SETTING_NAMING_FORMAT = "setting_naming_format";
	public static final String PREF_KEY_SETTING_CHANNEL_COUNT = "setting_channel_count";

	public static final String REQUESTS_RECEIVER = "dmitriy.ponomarenko.ua@gmail.com";

	public static final String APPLICATION_NAME = "AudioRecorder";
	public static final String RECORDS_DIR = "records";
	public static final String SEPARATOR = ", ";
	public static final String EXTENSION_SEPARATOR = ".";
	public static final String BASE_RECORD_NAME = "Record-";
	public static final String TRASH_MARK_EXTENSION = "del";

	public static final String THEME_BLACK = "black";
	public static final String THEME_TEAL = "teal";
	public static final String THEME_BLUE = "blue";
	public static final String THEME_PURPLE = "purple";
	public static final String THEME_PINK = "pink";
	public static final String THEME_ORANGE = "orange";
	public static final String THEME_RED = "red";
	public static final String THEME_BROWN = "brown";
	public static final String THEME_BLUE_GREY = "blue_gray";

	public static final String[] SUPPORTED_EXT = new String[]{"mp3", "wav", "3gpp", "3gp", "amr", "aac", "m4a", "mp4", "ogg", "flac"};
	//.mkv, .aiff .aif .aifc ??

	public static final String FORMAT_M4A = "m4a";
	public static final String FORMAT_WAV = "wav";
	public static final String FORMAT_3GP = "3gp";
	public static final String FORMAT_3GPP = "3gpp";
	public static final String FORMAT_MP3 = "mp3";
	public static final String FORMAT_AMR = "amr";
	public static final String FORMAT_AAC = "aac";
	public static final String FORMAT_MP4 = "mp4";
	public static final String FORMAT_OGG = "ogg";
	public static final String FORMAT_FLAC = "flac";

	public static final String NAME_FORMAT_RECORD = "record";
	public static final String NAME_FORMAT_TIMESTAMP = "timestamp";
	public static final String NAME_FORMAT_DATE = "date";
	public static final String NAME_FORMAT_DATE_US = "date_us";
	public static final String NAME_FORMAT_DATE_ISO8601 = "date_iso8601";

	public static final int MAX_RECORD_NAME_LENGTH = 50;

	public static final int NAMING_COUNTED = 0;
	public static final int NAMING_DATE = 1;

	public static final int RECORDING_FORMAT_M4A = 0;
	public static final int RECORDING_FORMAT_WAV = 1;

	public static final int DEFAULT_PER_PAGE = 50;

	public final static long RECORD_IN_TRASH_MAX_DURATION = 5184000000L; // 1000 X 60 X 60 X 24 X 60 = 60 Days
	public final static long MIN_REMAIN_RECORDING_TIME = 10000; // 1000 X 10 = 10 Seconds
	public final static long DECODE_DURATION = 7200000; // 2 X 60 X 60 X 1000 = 2 Hours

	//BEGINNING-------------- Waveform visualisation constants ----------------------------------

	/** Density pixel count per one second of time.
	 *  Used for short records (shorter than {@link AppConstants#LONG_RECORD_THRESHOLD_SECONDS}) */
	public static final int SHORT_RECORD_DP_PER_SECOND = 25;

	/** Waveform length, measured in screens count of device.
	 *  Used for long records (longer than {@link AppConstants#LONG_RECORD_THRESHOLD_SECONDS})   */
	public static final float WAVEFORM_WIDTH = 1.5f; //one and half of screen waveform width.

	/** Threshold in second which defines when record is considered as long or short.
	 *  For short and long records used a bit different visualisation algorithm. */
	public static final int LONG_RECORD_THRESHOLD_SECONDS = 20;

	/** Count of grid lines on visible part of Waveform (actually lines count visible on screen).
	 *  Used for long records visualisation algorithm. (longer than {@link AppConstants#LONG_RECORD_THRESHOLD_SECONDS} ) */
	public static final int GRID_LINES_COUNT = 10;

	//END-------------- Waveform visualisation constants ----------------------------------------

	public static final int TIME_FORMAT_24H = 11;
	public static final int TIME_FORMAT_12H = 12;

	// recording and playback
	public static final int PLAYBACK_SAMPLE_RATE = 44100;
	public static final int RECORD_SAMPLE_RATE_44100 = 44100;
	public static final int RECORD_SAMPLE_RATE_8000 = 8000;
	public static final int RECORD_SAMPLE_RATE_16000 = 16000;
	public static final int RECORD_SAMPLE_RATE_22050 = 22050;
	public static final int RECORD_SAMPLE_RATE_32000 = 32000;
	public static final int RECORD_SAMPLE_RATE_48000 = 48000;

	public static final int RECORD_ENCODING_BITRATE_12000 = 12000; //Bitrate for 3gp format
	public static final int RECORD_ENCODING_BITRATE_24000 = 24000;
	public static final int RECORD_ENCODING_BITRATE_48000 = 48000;
	public static final int RECORD_ENCODING_BITRATE_96000 = 96000;
	public static final int RECORD_ENCODING_BITRATE_128000 = 128000;
	public static final int RECORD_ENCODING_BITRATE_192000 = 192000;
	public static final int RECORD_ENCODING_BITRATE_256000 = 256000;
	public static final int RECORD_ENCODING_BITRATE_288000 = 288000;

	public static final int SORT_DATE = 1;
	public static final int SORT_NAME = 2;
	public static final int SORT_DURATION = 3;
	public static final int SORT_DATE_DESC = 4;
	public static final int SORT_NAME_DESC = 5;
	public static final int SORT_DURATION_DESC = 6;

//	public final static int RECORD_AUDIO_CHANNELS_COUNT = 2;
	public final static int RECORD_AUDIO_MONO = 1;
	public final static int RECORD_AUDIO_STEREO = 2;
	public final static int RECORD_MAX_DURATION = 14400000; // 240 min 4 hours

	public static final String DEFAULT_THEME_COLOR = THEME_BLUE_GREY;
	public static final String DEFAULT_RECORDING_FORMAT = FORMAT_M4A;
	public static final String DEFAULT_NAME_FORMAT = NAME_FORMAT_RECORD;
	public static final int DEFAULT_RECORD_SAMPLE_RATE = RECORD_SAMPLE_RATE_44100;
	public static final int DEFAULT_RECORD_ENCODING_BITRATE = RECORD_ENCODING_BITRATE_128000;
	public static final int DEFAULT_CHANNEL_COUNT = RECORD_AUDIO_STEREO;

	/** Time interval for Recording progress visualisation. */
	public final static int RECORDING_VISUALIZATION_INTERVAL = 13; //mills
	public final static int RECORDING_VISUALIZATION_INTERVAL_NEW = 20; //mills
	public final static int PLAYBACK_VISUALIZATION_INTERVAL = (int)(2.1* RECORDING_VISUALIZATION_INTERVAL); //mills

	public final static int RECORD_BYTES_PER_SECOND = RECORD_ENCODING_BITRATE_48000 /8; //bits per sec converted to bytes per sec.
	public final static int MIGRATE_PUBLIC_STORAGE_WARNING_COOLDOWN_MILLS = 12*60*60*1000; //12 hours

}
