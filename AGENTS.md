# AGENTS.md

This file provides guidance to AI coding agents working with this repository.

## Build Commands

```bash
# Build
./gradlew build

# Unit tests (debug config flavor)
./gradlew testDebugConfigDebugUnitTest

# Instrumented tests (requires connected device/emulator)
./gradlew connectedDebugConfigDebugAndroidTest

# Coverage reports
./gradlew jacocoTestReport          # Unit test coverage → app/build/reports/jacoco/html/
./gradlew jacocoFullReport          # Combined coverage → app/build/reports/jacoco/htmlFull/
./gradlew jacocoTestCoverageVerification  # Enforce 5% line coverage minimum
```

**Build flavors:** `debugConfig` (debug, signed) and `releaseConfig` (minified/shrunk). Most tasks require the flavor in the task name (e.g., `testDebugConfigDebugUnitTest`).

## Architecture Overview

### Dual Codebase (V1 → V2 Migration in Progress)

The app contains two parallel implementations:
- **V2** (`app/src/main/java/.../v2/`) — active development target: Kotlin, Jetpack Compose, Hilt, Room, MVVM + Clean Architecture
- **V1** (`app/src/main/java/.../` root level) — legacy: Java, Views, manual DI via `Injector.java`, MVP pattern

The user can toggle between them via settings. `HomeActivity` is the V2 entry point; `MainActivity` is the V1 entry point.

**All new development should target the `v2/` package.**

### V2 Package Structure

```
v2/
├── app/          # UI layer — one subfolder per screen (home, records, settings, deleted, lostrecords, info, welcome)
│   └── components/   # Reusable Compose components
├── audio/        # Recording and playback logic + foreground services
├── data/         # Data layer — Room DB, data sources, file I/O, prefs
│   ├── room/     # AppDatabase, DAOs, entities
│   ├── model/    # Domain models (Record, SortOrder, etc.)
│   └── Mappers.kt
├── navigation/   # RecorderNavigationGraph.kt + Routes.kt
├── di/           # Hilt modules (AppModule, DatabaseModule, DataSourceModule) + qualifiers
└── theme/        # Compose theme (dark/dynamic color)
```

### Core Patterns

- **Language/UI:** Kotlin, Jetpack Compose, Material3
- **DI:** Hilt (`@HiltAndroidApp`, `@AndroidEntryPoint`, `@HiltViewModel`)
- **Database:** Room
- **Async:** Coroutines with `@IoDispatcher` / `@MainDispatcher` qualifiers
- **Navigation:** Navigation Compose
- **State management:** ViewModels expose immutable state data classes via `mutableStateOf()`. One-shot events use `SharedFlow`.

### Service-Based Audio Architecture

Recording and playback run as **foreground services** (`AudioRecordingService`, `AudioPlaybackService`). ViewModels bind via `ServiceConnection` and receive state via `StateFlow`/`SharedFlow`.

### Entry Points

- `HomeActivity` — V2 entry point
- `MainActivity` — V1 legacy entry point

### Key Non-Obvious Behaviors

- **Broken record recovery:** `BrokenRecordRestorer.kt` detects/repairs WAV/M4A/3GP files interrupted by crash or reboot. `RecordsDataSource.restoreBrokenRecord` then does what a normal stop does for the file: it writes the title/author tags and stores the size the file has *after* tagging. A crash also leaves the recording's id in `PrefsV2.recordedRecordId`, which makes the storage migration and `RecordsPublisher` defer that file as if it were still being written, so `HomeViewModel.restoreBrokenRecord` clears it, but only after decoding has been requested (decoding holds the file from then on) and only while the id is still that record's. Dismissing the dialog keeps the id: that is what makes the dialog come back at the next start.
- **App-start jobs:** optional work the app does on its own at every start or resume runs through `StartupJobGuard` (`v2/startup/`), so it cannot crash the app at every start: catching `Exception` does not stop an `OutOfMemoryError`, a native crash or an ANR. `AppStartJobs` runs the tag scratch cleanup, trash maintenance, folder grants and the lost-records check one after the other from `ARApplication`, and `RecordsPublisher.publishPendingAsync` guards itself. The guard writes a note before each job (pid and process start, synced, in `noBackupFilesDir/startup-jobs`) and clears it when the job returns or throws an `Exception`, which it logs; an `Error` from the job's own code is added to the note, which stays. At the next start a note with an `Error` is a strike if `ProcessExitClassifier` says the process crashed; a low-memory kill, a swipe, a force-stop or an update is not. A note without one is no strike, whatever ended the process: a crash elsewhere at app start, a native crash or an ANR while a job ran is not the job's doing (no guarded job runs media code in the app's process), and blaming it would turn the job off for nothing; for publishing that would leave new recordings in private storage for the rest of the version. From API 30 it reads `ActivityManager.getHistoricalProcessExitReasons`; below, only Java crashes count, noted by `ProcessCrashRecord`'s uncaught exception handler, which `ARApplication` installs in front of the handler installed before it and hands each crash on to; the handler only appends, and `AppStartJobs` trims the record to the latest crashes at every start, whether or not a note was left. A job with 2 strikes in one `versionCode` is skipped, reported once (`startup_job_disabled`), until the next update clears the strikes; a run that goes well in between takes none back, and a skipped job holds up no other. New work of this kind gets a `StartupJob` and goes through the guard. The legacy database import is not guarded: it stores its attempt time before it starts and retries weekly.
- **Waveform data:** See the dedicated [Waveform Visualization](#waveform-visualization) section below.
- **Bluetooth mic:** `AudioManagerHelper` monitors Bluetooth state reactively; `HomeViewModel` manages source selection.
- **Storage location prompt:** an install updated from a version without the storage location setting keeps its recordings in the app folder until `HomeActivity` asks where to keep them (`isStorageLocationPromptDue`, `StorageLocationPrompt.kt`). Cancel and Apply are answers and end the prompt for good; Back is not one: it closes the prompt until the app is opened again, and a tap outside does nothing. `HomeActivity` is `singleTask`, so an opening from the launcher (through `MainActivity`), a shortcut or a notification reaches an existing instance as `onNewIntent`, which shows the prompt again; so does a task restored after the process was killed. A rotation and a return from the permission dialog or the folder picker do not. On API 29 and older the Recordings folder needs `WRITE_EXTERNAL_STORAGE`, which Home asks for on its own once per install (`PrefsV2.isSharedStoragePermissionRequested`), not on every launch. After a refusal, recordings go to the app folder and Settings shows why, with an "Allow access" button that asks again.
- **When the storage move starts:** while recordings wait to be moved (`PrefsV2.isRecordsStorageMigrated` is false), `HomeActivity` checks on every resume, but starts `RecordsStorageMigrationService` on its own at most once per process: `RecordsStorageMigrationGate` closes as soon as any run starts, so a record that keeps failing costs one run per app start, not one per resume. The check (`RecordsStorageMigrationStarter`) resolves the destination, which writes a probe file or asks the folder's provider, so it runs on the IO dispatcher, one at a time; the service is started back on the main thread, only while Home is at least started. A start with a reason bypasses the gate: the location chosen in the prompt or in Settings, a folder picked, the storage permission granted, shared storage working again after a fallback, Settings' "Try again". Call `RecordsStorageMigrationService.startService(context)` for those, which is such a start by default (`isAutomatic = true` is Home's own start only); arriving during a run, it makes the run start over once it ends, while an automatic one changes nothing. Whatever else must hold automatic moves back (a paused move) belongs in `RecordsStorageMigrationGate.isAutomaticStartAllowed`.
- **Trash:** Moving a record to the trash sets its `isMovedToRecycle` flag **and** renames its file to `.trash-<name>` (`RecordsTrash`, `TrashedFileName.kt`); the row's `path` follows the file. The leading dot takes the file out of MediaStore, so other apps stop listing a recording the user deleted. The flag is the truth and the rename is best-effort: a file that cannot be renamed (record in use, folder out of reach) is hidden later by `TrashMaintenance`, which `ARApplication` runs at app start and which also deletes records trashed more than 60 days ago. Never rename a file onto an existing name — `File.renameTo` replaces it silently.
- **Shared storage file names:** from API 30, `Music/AudioRecorder` and `Recordings/AudioRecorder` take audio types only. Any other name fails `createNewFile` with EPERM: `.3gp` (video), V1 trash `.m4a.del`, a name without an extension. `RecordsDestination.Directory.dirFor` (`isAcceptedInAudioCollection`) sends those to `Documents/AudioRecorder`, and the storage move tries that folder once more when the audio folder refuses a name anyway. Both folders refuse `" * : < > ? \ |` and control characters, while private storage takes them, so a move into shared storage names the copy with `sharedStorageSafeName`; the record's `name` is not changed. V2's rename does the same wherever the record is: `RecordsDataSource.renameRecord` names the file `recordFileBaseName(newName)` (also `/` → `_`) and keeps the typed name in the row, so the file name and `name` can differ. Compare a new name with the file through `recordFileBaseName`, as the Home and Records "unchanged" and "name taken" checks do; a name that differs only in those characters keeps the file and changes the row only. Records named before this, in private storage, can still have such characters in their file names, and a move gives them the safe name.
- **Recordings the app no longer owns:** from API 30 the app opens files in shared storage it created itself, and others only with `READ_EXTERNAL_STORAGE` (`READ_MEDIA_AUDIO` from 33, `sharedAudioReadPermission`), which it does not ask for up front. A file whose MediaStore row was made again by someone else (a rescan leaves it without an owner, another app copying it over owns it) is still there for `File.exists`, but opening it fails with `EACCES` and ExoPlayer with `ERROR_CODE_IO_NO_PERMISSION`. On a Pixel on Android 11, renaming a recording in Files by Google makes Files its owner (`com.google.android.apps.nbu.files`); on Android 12 (Samsung) a rename in the documents UI keeps the owner. `HomeViewModel.handlePlayClick` checks that the file opens (`FileDataSource.isRecordFileReadDenied`) and, when it does not, Home and Records ask for the permission (`RecordReadAccessRequest`) and play once it is granted; with it held already, or when it would not open the file, they say the recording cannot be opened. The permission covers file types, not files (`isOpenedBySharedAudioReadPermission`): from API 33 `READ_MEDIA_AUDIO` opens audio only, so not a `.3gp` in `Documents/AudioRecorder`, which is a video file to MediaProvider; on 30–32 `READ_EXTERNAL_STORAGE` opens audio, video and images, and no file without a media type. A refusal offers the app's page in system settings only when the system refused without showing its dialog: the app had asked before (`PrefsV2.isSharedAudioReadPermissionRequested`) and `shouldShowRequestPermissionRationale` was false before and after the request; it is false before the first request too, and after a refusal for good made in the dialog just shown, which is the user's own answer. These plays never reach the player, so `HomeViewModel` counts them in `playback_start_failed` itself, with reason `read_permission_needed` or `read_access_denied` (the player had counted them as `player_init` with `ERROR_CODE_IO_NO_PERMISSION`), and the answer to the request in `record_read_permission` (`granted`, `refused`, `refused_for_good`).
- **Lost records:** two checks. Each time the Records screen opens it looks only at the records it has loaded (`RecordsViewModel.initState`, through `FileDataSource.findMissingRecordFiles`); looking at the whole library on every visit costs too much. The records older than that are covered by `LostRecordsCheck`, which `ARApplication` runs at app start, after the trash maintenance, at most once a week (`PrefsV2.lastLostRecordsCheckTime`), and not before the legacy database import into Room is done (`isDatabaseMigratedToRoom`); a walk that fails or is cancelled is not stored as done: it walks the library with `RecordsDataSource.getLostRecordIds()` and keeps what it found in memory until the Records screen offers it in the same dialog and clears it. `getLostRecordIds()` re-reads each suspect row before reporting it, because the storage migration (copy → re-point row → delete source) can move a record while the walk is running; without the re-read a migration would show recordings that are fine as "lost", and "Delete all" there deletes their rows. Once the user dismisses the lost-records dialog (Records or Home), those records are not offered again until the next app start (`LostRecordsCheck.dismiss`/`notDismissed`, memory only), so it does not reappear on every visit. The exception is playback: `HomeViewModel.handlePlayClick` checks the file first and, when it is gone, shows the dialog even for a dismissed record instead of starting a player that would fail silently; the Records screen renders that Home dialog too. "Review" hands the ids to the Lost records screen through `LostRecordsCheck.review`/`idsToReview`, not the route (a lost SD card can mean hundreds); after process death that is empty and `LostRecordsViewModel` walks the library instead. Either way the screen re-checks those records' files and trash flags before listing them, since ids from the app-start walk can be hours old. A recording in a picked folder is lost only when that is known (`RecordDocuments.presence`, behind `exists`/`missing` and the storage migration): its folder answers without it, or the folder is gone for good — the app holds no grant on it, or it does not answer while its storage volume is mounted (deleted, or renamed outside the app, which look the same). Everything else that does not answer is out of reach, never lost: an SD card that is out (its volume is not mounted), a provider that fails, and the folder in use whatever the reason, since Settings warns about that one and picking it again brings its recordings back. Out of reach counts as present, the storage migration fails it rather than skipping it, and Play shows a "folder cannot be reached" snackbar (`HomeScreenState.showRecordFolderUnreachable`) instead of the lost dialog. Because no grant means lost, a storage move never gives up the grant on a folder a record still points into (`RecordsStorageMover.releaseUnusedFolderAccess`): a record still waiting to be moved would become lost, and one in a folder renamed outside the app could not come back once it is renamed back. Grants no record needs any more are given up at the end of a storage move and at app start (`FolderAccessMaintenance`, for records deleted since), and a grant taken in the last few minutes is always kept: Settings takes a picked folder's grant before it switches the storage location to it. The V1 UI lists the same records, so `LocalRepositoryRoomImpl` asks V2's `FileDataSource.findMissingRecordFiles` too (through `FileDataSourceEntryPoint`), never `File.exists`: a `content://` path has no `File`, and V1's Lost records screen deletes the rows of whatever it lists.
- **Storage move failures:** a record whose move fails is retried by the next runs and then left where it is ("parked"), so a record that always fails cannot restart the storage move, with its notification and toast, every time the app opens. `RecordsStorageMover.moveDetailed` names the stage a failed move stopped at (`MoveStage`), and `StorageMoveRun` counts it in `MoveFailureLedger` (`noBackupFilesDir/records-move-failures`, written once per page and synced). A record whose move failed in 3 different runs is parked: several failures in one run count once, and deferred, no space (the free-space check, or an `ENOSPC` thrown while creating or copying into a picked folder, whose free space cannot be asked for) and a source folder out of reach (`unreachable_folder`, an SD card that is out) never count. The mover leaves a parked record untouched (`Outcome.PARKED`, for `RecordsPublisher` too, which then publishes the records after it), and it still plays where it is. A run whose only leftovers are parked records marks the move done (`markRecordsStorageMigrated(…, hasRecordsLeftBehind = true)`), so `isRecordsStorageMigrated` now means "every record that can be moved has been"; that done reads as not done under another `versionCode`, so an update tries them again. The ledger forgets everything under a new `versionCode`, for a run towards another location (`beginRun` with another `moveDestinationKey`), and on Settings' "Try again" (`StorageMoveStatusSource.retry`), which also clears the flag before Settings starts the service, through `PrefsV2.requestRecordsStorageMoveRetry`: like a location change, that supersedes a run already under way, so a run that counted the parked records before the retry cannot mark the move done. Settings shows how many were left behind under the storage location (`StorageMoveStatus`). The toast after a run appears only when a record failed for the first time or was just parked, except the no-space one, which shows after every run that ran out of space. Analytics: `storage_move_record_failed` once per record, stage and app version, `storage_move_record_parked`, and `failed_stage_top`/`parked_count` on `storage_migration_failed`; the error text comes from `describeMoveError`, which keeps file names and paths out, and the extension from `moveFileExtension`.
- **Preferences:** `PrefsV2` wraps SharedPreferences with Flow-based reactive updates. `Prefs` and `PrefsV2` share the same SharedPreferences file.

## Waveform Visualization

The waveform UI has two distinct lifecycles: a **live** waveform that scrolls during active recording, and a **static** waveform rendered from a persisted amplitude array for finished records. Both V1 and V2 follow the same conceptual pipeline but with different recorder/UI stacks. The post-recording decoder is **shared** between V1 and V2.

### Live waveform (during recording)

The live waveform deliberately keeps in memory **only the slice currently visible on screen**. Older amplitudes that have scrolled off the left edge are dropped — they are not part of any persistent buffer. The full waveform of the finished file is reconstructed afterwards by decoding the audio (see next section).

**V2 — `v2/audio/`**

- `MediaRecorderBase.kt` polls `mediaRecorder.getMaxAmplitude()` from a scheduled `recordingTimeUpdateRunnable`, accumulating samples into `IntArrayList amplitudesBuffer`. The timer emits `RecorderEvent.OnRecordingProgress(durationMills, amplitude)` every `AppConstants.RECORDING_VISUALIZATION_INTERVAL_NEW` (~10ms).
- `AudioRecordingService.kt` keeps a fixed-size sliding window in `LinkedList<Int> recordingAmplitudes`. The size cap is computed from screen width by `calculateRecordingAmplitudeBufferSize()` (`AudioRecordingService.kt:781`) so the buffer holds exactly the half-screen-worth of samples that are visible on the right side of the scrubber. On every new sample, `handleRecordingProgress()` appends to the tail; once the cap is exceeded it calls `recordingAmplitudes.removeFirst()` — this is the "delete what's no longer visible" behavior. Samples are also scaled by ~1.2× for visual amplification.
- The service publishes `RecordingServiceState.amplitudes: IntArray` plus `totalSampleCount` / `waveformDataOffset` (absolute timeline position) via `StateFlow`. `HomeViewModel` collects this and feeds the Compose state.
- Rendering: `v2/app/components/WaveformComposeView.kt` uses `Canvas.drawLines()` to draw the visible amplitudes around a centered scrubber. Grid spacing comes from `AppConstantsV2.RECORDING_GRID_STEP` (2000ms). Layout math: `pxPerMill = screenWidth × DEFAULT_WIDTH_SCALE / SHORT_RECORD`.

**V1 — root-level package**

- `AudioRecorder.java` schedules `recorder.getMaxAmplitude()` polls every `AppConstants.RECORDING_VISUALIZATION_INTERVAL` (13ms) and invokes `onRecordProgress(durationMills, amplitude)` on its callback.
- `MainActivity` forwards each tick to `RecordingWaveformView.addRecordAmp(amp, mills)` (`app/widget/RecordingWaveformView.kt:96`). The view owns the sliding window directly: `MutableList<Int> recordingData` is trimmed via `if (recordingData.size > pxToSample(viewWidthPx / 2)) recordingData.removeAt(0)`. Same principle as V2 — the buffer length is tied to the visible viewport in pixels.
- Rendering is canvas-based (`onDraw` → `drawGrid` + `drawRecordingWaveform`), accumulating segments into `FloatArray drawLinesArray`.

### Static waveform (after recording stops)

When recording finishes the **entire** audio file is decoded once to extract a downsampled amplitude array, which is persisted alongside the record. The UI then reads that array to draw the full-duration waveform of any saved recording.

**Decoding pipeline (shared by V1 and V2):**

1. `audio/AudioWaveformVisualization.kt` is a thin Kotlin wrapper around `audio/AudioDecoder.java`.
2. `AudioDecoder` uses Android's `MediaExtractor` + `MediaCodec` to stream PCM frames from the recorded file (works for WAV, M4A, 3GP, etc.). For each frame it reads 16-bit shorts, takes the per-frame max across channels, applies a sqrt gain curve, and appends one integer to `IntArrayList gains`. Frame size is derived from `sampleRate / dpPerSec` (`calculateSamplesPerFrame()`), so the output is **already a UI-sized, simplified amplitude array** — not the raw PCM.
3. `DecodeService` orchestrates the work as a foreground service. Decoding is **skipped for very long recordings** (longer than `AppConstants.DECODE_DURATION` = 2 hours, see `DecodeService.kt:251`) — those records never get a persisted `amps` array and fall back to a non-waveform UI.

**V2 storage and display:**

- `DecodeService.startNotificationV2()` is invoked from `AudioRecordingService` when recording stops. After decode, it writes the amplitude array into the Room entity via `recordsDataSource.updateRecord(record.copy(amps = data, isWaveformProcessed = true))`. The amplitudes live on `v2/data/room/Record.amps: IntArray`.
- For display, `v2/app/info/widget/WaveformWidget.kt` (and `WaveformStaticWidget`) reads `Record.amps` and resamples it to the canvas width: `samplePerPx = durationSample / canvasWidth`, then for each pixel picks `amps[(index * samplePerPx).toInt()]` and normalizes against `AppConstantsV2.WAVEFORM_AMPLITUDE_MAX_VALUE` (32767f).

**V1 storage and display:**

- `DecodeService` updates the legacy SQLite-backed `LocalRepository`. The V1 entity `Record.java` has its own `int[] amps` field that mirrors the V2 schema conceptually (the V1→V2 Room migration carries this field across — see `041131f` and surrounding migration commits).
- For display, `app/widget/WaveformViewNew.kt` (the newer V1 view) and the older `WaveformView.java` consume the stored `amps` via `setWaveform(frameGains)`. They adjust `pxPerSecond` based on duration (`ARApplication.getDpPerSecond`) and draw one line per sample. `SimpleWaveformView.java` is a stripped-down variant used in list rows.

### Short-record width scaling

The waveform's total drawn width is **not constant** — it depends on the record's duration relative to a "short record" threshold. The intent: a long record stretches across a fixed number of screens (`DEFAULT_WIDTH_SCALE`, currently `1.5` — i.e., the waveform spans 1.5 screen widths and the user scrolls/scrubs through it), while a short record uses a **proportionally smaller width** so its samples don't get visually stretched. This applies to both the live recording view (as duration grows) and the static post-recording view.

**Constants:**
- `AppConstantsV2.SHORT_RECORD = 18000L` (18s, V2) and `WaveformViewNew.SHORT_RECORD = 18000` (V1 newer view) — duration threshold above which the waveform reaches its maximum width.
- `AppConstantsV2.DEFAULT_WIDTH_SCALE = 1.5f` — describes how many screen widths the full waveform takes when the record is long enough. `1.0` would mean exactly one screen width; `1.5` means 1.5 screens.
- `AppConstants.LONG_RECORD_THRESHOLD_SECONDS = 20` and `AppConstants.SHORT_RECORD_DP_PER_SECOND = 25` — the older V1 equivalents used by `ARApplication.getDpPerSecond()` and the legacy `WaveformView.java`.

**The rule (V2 + V1 `WaveformViewNew`):**

```
widthScale = if (durationMills >= SHORT_RECORD) DEFAULT_WIDTH_SCALE
             else durationMills * (DEFAULT_WIDTH_SCALE / SHORT_RECORD)
```

So a 9s record renders at `widthScale = 0.75` (about three-quarters of one screen); an 18s+ record renders at the full `1.5` screens. **Short records are not scaled down to `DEFAULT_WIDTH_SCALE`** — they sit at a smaller scale that grows linearly with duration. This keeps short recordings dense and readable instead of being smeared across 1.5 screens of mostly empty waveform.

- V2 live recording: computed every tick in `AudioRecordingService.handleRecordingProgress()` (`AudioRecordingService.kt:302`) and published as `RecordingServiceState.widthScale`. `WaveformComposeView` uses it for layout math.
- V1 newer view: `WaveformViewNew.calculateScale()` (`WaveformViewNew.kt:234`) implements the same branch.
- V1 legacy view (`WaveformView.java`): uses an older but conceptually equivalent rule via `ARApplication.getDpPerSecond(durationSec)` (`ARApplication.kt:234`). For `durationSec > LONG_RECORD_THRESHOLD_SECONDS` (20s), it computes `dpPerSec = WAVEFORM_WIDTH × screenWidthDp / durationSec` so the whole record fits 1.5 screens; otherwise it uses the fixed `SHORT_RECORD_DP_PER_SECOND` (25 dp/s), which gives short records a natural, un-stretched density. The threshold (20s) and short-record formula differ from the newer code (18s, linear interpolation), but the intent is identical.

When working on waveform layout, **never hardcode width assumptions** — always derive from `widthScale` / `dpPerSec` so short and long records behave correctly.

### Practical notes

- The live recording buffer and the persisted `amps` array are **independent**. Live samples are sized for the viewport (~hundreds of ints); persisted `amps` is sized to dpPerSec across the whole file (typically a few hundred to a few thousand ints regardless of audio length).
- Buffer-sizing math in `AudioRecordingService.calculateRecordingAmplitudeBufferSize()` mirrors the rendering math in `WaveformComposeView`. If you change one, change both.
- `AudioWaveformVisualization` and `AudioDecoder` are **shared** legacy code that V2 still depends on — they live at the root level, not under `v2/`. Treat them as part of the V2 contract until a V2-native replacement exists.
- V1 has two parallel short-record thresholds: `LONG_RECORD_THRESHOLD_SECONDS = 20` (used by the old `WaveformView.java` + `ARApplication.getDpPerSecond`) and the newer `WaveformViewNew.SHORT_RECORD = 18000` (matches V2). Make sure you're touching the right one for the view you're modifying.

## Testing

- Unit tests: `app/src/test/` — use **MockK** (not Mockito) and **Robolectric**
- Instrumented tests: `app/src/androidTest/`
- JaCoCo excludes generated code, Hilt classes, Activities, and Compose components from coverage

## Key Dependencies

| Purpose | Library |
|---|---|
| DI | Hilt 2.59 |
| UI | Jetpack Compose BOM 2026.02, Material3 |
| Navigation | Navigation Compose 2.9 |
| Database | Room 2.8 |
| Playback | android.media.MediaPlayer |
| Audio metadata | jaudiotagger 3.0, mp4parser 1.9 |
| Async | Coroutines 1.10 |
| Logging | Timber 5.0 |
| Test mocking | MockK 1.14 |

