# Audio Recorder for HarmonyOS — unofficial port

An independent ArkTS/ArkUI Stage application in the AudioRecorder source tree. It follows the [Android V2](../app/src/main/java/com/dimowner/audiorecorder/v2/) workflow of making a recording, browsing recordings, playing them, and changing their names. It does not modify or depend on the Android build. Bundle ID: `org.localport.audiorecorder`.

## Use and privacy

1. Open the app and tap **Record**. Recording requires a microphone permission grant from the OS. If permission is denied, the app stays idle. If the permission flow takes the app out of the foreground, the start is cancelled; tap **Record** again after returning.
2. Look for the red **RECORDING** label and elapsed time. Tap **Stop recording** to finish. Hiding the page or backgrounding the ability cancels a pending start, stops playback, or attempts to finalize an active capture. Returning to the app never starts or resumes audio.
3. Use **Play** or **Stop playback** for a saved recording. **Rename** changes the filename while keeping the stable recording ID. **Delete** first opens a confirmation; only **Delete permanently** removes the file.

Recordings are AAC, mono, 48 kHz, 96 kb/s, in an M4A container. The app declares only the in-use microphone permission; it does not record system audio, start a background task, use the network, send telemetry, or obtain storage permissions. Files are kept in the app's private `filesDir/recordings` directory, not published to shared storage. Clearing app data or uninstalling removes these files. There is no export or backup feature in this port.

An unfinished capture starts as a hidden `.pending` file. The app does not list or play it. If startup is cancelled but the recorder reports that it has started or paused, the app issues stop then release without waiting for the start promise. If the recorder unexpectedly transitions to `error`, `stopped`, or `released` during startup, the app discards the pending file after releasing any still-open recorder, also without waiting for the start promise. An error callback prevents saving; the app checks the recorder's state on that callback in case its state-change notification has not yet arrived. The callback alone does not establish that recording has stopped. To save an active recording, stop and release must succeed and report the matching user-initiated state changes. An error or a missing acknowledgement (two seconds after the command returns) causes the capture to be discarded. The nonempty file is synced, closed and renamed in place only after successful finalization. No existing file is replaced.

A native `error`, unexpected `stopped`, or unexpected `released` transition during recorder stop cancels saving and lets cleanup proceed without waiting for stop to return. If saving has already failed, a normal `stopped` state also lets cleanup proceed. A recorder already in `error` immediately before release is not saved even if release succeeds and the error notification has not arrived. During release, only release success or a confirmed `released` state allows the file to close. For playback, hiding the page, stopping, or a playback failure releases an acquired player without waiting for source setup, prepare, or play to finish. A pending player creation is cancelled before it can open the file or play anything. A playback error callback alone does not establish that the player has released: the app closes the input only after the release succeeds or the player reports `released`.

The app tries to remove recognized abandoned pending files on the next cold start; it does not repair incomplete media. If cleanup fails, new audio sessions stay disabled until **Retry cleanup** succeeds. Retrying cleanup never saves the previously failed recording. The app does not poll native state: a property change without a notification or command result cannot wake a stalled operation. If creation or cleanup stalls indefinitely without reporting the state needed to continue, the app does not start a second session; close the app and reopen it to retry cleanup.

## Build an unsigned debug HAP

From `harmony/`, use the HarmonyOS 6.1.1/API 24 DevEco command-line tools and JDK 17. This app has no third-party HarmonyOS dependencies. PowerShell example (substitute paths for your own installation):

```powershell
$env:DEVECO_SDK_HOME = 'C:\path\to\command-line-tools'
$env:JAVA_HOME = 'C:\path\to\jdk-17'
$env:Path = "$env:DEVECO_SDK_HOME\bin;$env:JAVA_HOME\bin;$env:Path"
& "$env:DEVECO_SDK_HOME\bin\hvigorw.bat" assembleHap --mode module -p product=default -p module=entry@default -p buildMode=debug --no-daemon
```

Expected output: `entry/build/default/outputs/default/entry-default-unsigned.hap`. Sign using your own development profile before installing on a compatible test target. No signing material is tracked. Only HarmonyOS API 24 was used for the build; other SDKs and OpenHarmony are unverified.

## Verify without a microphone

With Node.js (tested with v24) and the same DevEco toolchain:

```powershell
node "$env:DEVECO_SDK_HOME\hvigor\hvigor\node_modules\typescript\lib\tsc.js" --strict --target ES2022 --module commonjs --outDir .test-output entry/src/main/ets/core/Archive.ts entry/src/main/ets/core/Session.ts
if ($LASTEXITCODE -eq 0) { node --test tests/recorder.test.cjs tests/native-media.test.cjs }
```

The tests run the same archive and session controller used by the UI, as well as the transpiled native adapter with a fake Media Kit that can deliver state or error callbacks while command promises are still pending. They cover cancellation during player creation, source initialization, preparation and play; recorder shutdown after unexpected terminal events; and cleanup retries. They verify that duplicated or late notifications cannot reopen, publish, or disrupt a new session, and that saving still requires both successful recorder calls and their user-initiated acknowledgements. Archive tests cover persisted rename/delete and collision protection. All fixtures are disposable and zero-filled; no microphone or audio decoder is used.

## Device acceptance checklist (not yet run)

Use a signed debug build on an authorized HarmonyOS API 24 test target. To test media without capturing people, use an isolated/muted virtual microphone feeding silence. If that is unavailable, run the permission-denial and UI checks only. Do not grant microphone access on a real device as part of this checklist unless the device and capture are explicitly authorized.

- Cold start and switch away/back without touching **Record**: no permission prompt, microphone indicator, or new file.
- Tap **Record**, deny permission, and verify the displayed error and an unchanged list. Grant in Settings, return, and verify the app remains idle until another tap. Repeat with rapid taps and with the app leaving the foreground during the permission/setup flow.
- With isolated silent input, record a few seconds. Verify the visible red status, timer and stop action. Stop and check a single new nonempty file appears; close and relaunch to confirm it persists.
- Record again with silent input, then press Home or lock the test target. Verify the OS microphone indicator disappears, and no audio session resumes when returning. A successfully finalized capture should appear once; a cancelled or failed capture must not appear.
- Play the saved silent clip; verify the playback status, stop it, then play to completion. Repeat and hide the app during playback. Renaming/deleting are disabled while playing. Test a malformed local development fixture separately: the app should show a playback error rather than fall back to a remote URL.
- Rename a recording with Unicode, then reopen the app to check persistence. Try a name containing `/`. Open a deletion prompt and cancel; confirm it is unchanged. Reopen the prompt and confirm permanent deletion; relaunch to verify the file stays gone.
- Force-close during a silent test capture, then reopen: the incomplete clip must not appear and recording must not resume. On a disposable low-space target, verify a write/finalization failure does not publish a partial clip.

## Scope and licensing

This first port has one fixed media profile and foreground-only capture/playback. It lacks Android's waveform, pause/resume, seek, bookmarks, trash/undo, sharing/import/export, background services, alternate sources/formats, broken-file recovery, and storage migration. No runtime behavior on physical hardware is asserted by the host tests or HAP build.

AudioRecorder (Android): Copyright 2019 Dmytro Ponomarenko and contributors; see the [upstream license notice](../README.md#license) and full [Apache License 2.0](../LICENCE). This sibling implementation is distributed under the same license and does not claim to be an official Dimowner release. The HAP includes attribution and a copy of the license under `resources/rawfile/licenses/`, but not the upstream logo or Android source.
