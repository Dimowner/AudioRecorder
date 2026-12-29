// SPDX-License-Identifier: Apache-2.0

import { abilityAccessCtrl, common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { fileIo as fs } from '@kit.CoreFileKit';
import { media } from '@kit.MediaKit';
import { Archive, ArchiveFiles } from '../core/Archive';
import { MediaSignal, MediaPlatform, MediaSession, RecorderController } from '../core/Session';

const TERMINAL_EVENT_TIMEOUT_MS: number = 2000;

class PrivateFiles implements ArchiveFiles {
  private readonly root: string;

  constructor(root: string) {
    this.root = root;
  }

  path(name: string): string {
    return `${this.root}/${name}`;
  }

  entries(): string[] {
    if (!this.existsPath(this.root)) {
      fs.mkdirSync(this.root);
    }
    return fs.listFileSync(this.root);
  }

  exists(name: string): boolean {
    return this.existsPath(this.path(name));
  }

  fileSize(name: string): number {
    const stat = fs.statSync(this.path(name));
    return stat.isFile() ? stat.size : 0;
  }

  move(from: string, to: string): void {
    fs.renameSync(this.path(from), this.path(to));
  }

  remove(name: string): void {
    fs.unlinkSync(this.path(name));
  }

  private existsPath(path: string): boolean {
    try {
      return fs.accessSync(path);
    } catch (error) {
      if ((error as BusinessError).code === 13900002) return false;
      throw new Error('Could not check the local file.');
    }
  }
}

class Capture implements MediaSession {
  private readonly id: string;
  private readonly files: PrivateFiles;
  private readonly archive: Archive;
  private recorder?: media.AVRecorder;
  private output?: fs.File;
  private report?: (signal: MediaSignal) => void;
  private sawStarted: boolean = false;
  private sawAbortState: boolean = false;
  private sawReleased: boolean = false;
  private stopIssued: boolean = false;
  private releaseIssued: boolean = false;
  private userStopped: boolean = false;
  private userReleased: boolean = false;
  private failed: boolean = false;
  private terminalEvent?: (state: media.AVRecorderState) => void;
  private interruptCommand?: (state: media.AVRecorderState, abnormal: boolean) => void;

  constructor(id: string, files: PrivateFiles, archive: Archive) {
    this.id = id;
    this.files = files;
    this.archive = archive;
  }

  async start(allowed: () => boolean, onSignal: (signal: MediaSignal) => void): Promise<void> {
    if (!allowed()) return;
    this.output = fs.openSync(this.files.path(this.archive.pending(this.id)), fs.OpenMode.CREATE | fs.OpenMode.READ_WRITE);
    const recorder = await media.createAVRecorder();
    this.recorder = recorder;
    if (!allowed()) return;
    this.report = onSignal;
    recorder.on('error', () => this.nativeErrorEvent());
    recorder.on('stateChange', (state: media.AVRecorderState, reason: media.StateChangeReason) => {
      this.nativeState(state, reason === media.StateChangeReason.USER);
    });
    const profile: media.AVRecorderProfile = {
      audioBitrate: 96000,
      audioChannels: 1,
      audioCodec: media.CodecMimeType.AUDIO_AAC,
      audioSampleRate: 48000,
      fileFormat: media.ContainerFormatType.CFT_MPEG_4A
    };
    const config: media.AVRecorderConfig = {
      audioSourceType: media.AudioSourceType.AUDIO_SOURCE_TYPE_MIC,
      profile: profile,
      url: `fd://${this.output.fd}`
    };
    await recorder.prepare(config);
    if (allowed()) await recorder.start();
  }

  cancelStart(): boolean {
    // The property can already reflect a completed transition while its event is queued.
    const state = this.recorder?.state;
    if (state === 'error' || state === 'stopped' || state === 'released') {
      this.nativeAbortState(state);
    }
    return state === 'started' || state === 'paused';
  }

  async close(canSave: () => boolean): Promise<boolean> {
    let stopped = false;
    let released = false;
    const recorder = this.recorder;
    if (recorder !== undefined) {
      const state = recorder.state;
      if (!this.stopIssued && !this.sawAbortState &&
        (state === 'started' || state === 'paused' || (state === 'prepared' && this.sawStarted))) {
        this.stopIssued = true;
        try {
          const confirmed = await this.runCommand(() => recorder.stop());
          if (confirmed && canSave() && !this.failed) stopped = await this.waitForTerminal('stopped');
        } catch (_) {
          this.nativeError();
        }
      }
      // release() can succeed from error and replace that state before its
      // notification arrives. Preserve the observable fault for the save gate.
      const beforeRelease = recorder.state;
      if (beforeRelease === 'error' && !this.failed) this.nativeError();
      if (!this.sawReleased && beforeRelease !== 'released') {
        this.releaseIssued = true;
        const confirmed = await this.runCommand(() => recorder.release(), () => !stopped || !canSave() || this.failed);
        if (confirmed && stopped && canSave() && !this.failed) released = await this.waitForTerminal('released');
      }
      this.recorder = undefined;
    }
    const keep = stopped && released && canSave() && !this.failed &&
      this.files.fileSize(this.archive.pending(this.id)) > 0;
    if (this.output !== undefined) {
      if (keep) fs.fsyncSync(this.output.fd);
      fs.closeSync(this.output);
      this.output = undefined;
    }
    const publish = keep && canSave() && !this.failed;
    this.archive.finish(this.id, publish);
    this.report = undefined;
    return publish;
  }

  private nativeState(state: media.AVRecorderState, user: boolean): void {
    if (state === 'started') {
      this.sawStarted = true;
      if (!user) this.nativeError();
      this.report?.('started');
    } else if (state === 'stopped' && user && this.stopIssued) {
      this.userStopped = true;
      this.terminalEvent?.('stopped');
      this.interruptCommand?.('stopped', false);
    } else if (state === 'released' && user && this.releaseIssued) {
      this.sawReleased = true;
      this.userReleased = true;
      this.terminalEvent?.('released');
      this.interruptCommand?.('released', false);
    } else if (state === 'error' || state === 'stopped' || state === 'released') {
      this.nativeAbortState(state);
    } else if (state === 'paused') {
      // A paused recorder can still be stopped; it must not wait for start().
      this.sawStarted = true;
      this.nativeError();
      this.report?.('started');
    }
  }

  private nativeAbortState(state: media.AVRecorderState): void {
    this.sawAbortState = true;
    if (state === 'released') this.sawReleased = true;
    // A terminal state is sufficient for discard-only cleanup, not saving.
    this.nativeError('terminated');
    this.interruptCommand?.(state, true);
  }

  private nativeErrorEvent(): void {
    const state = this.recorder?.state;
    if (state === undefined) return;
    // The SDK may update state before delivering its stateChange callback.
    // The raw error vetoes saving regardless, but does not prove termination.
    if (state === 'error' || state === 'stopped' || state === 'released') {
      this.nativeAbortState(state);
      return;
    }
    this.nativeError();
    if (state === 'started' || state === 'paused') {
      this.sawStarted = true;
      this.report?.('started');
    }
  }

  private nativeError(signal: MediaSignal = 'error'): void {
    this.failed = true;
    this.terminalEvent?.('error');
    this.report?.(signal);
    if (this.sawReleased) this.interruptCommand?.('released', false);
    else if (this.userStopped) this.interruptCommand?.('stopped', false);
  }

  private async runCommand(command: () => Promise<void>, releaseCanDiscard?: () => boolean): Promise<boolean> {
    // An abnormal terminal state (or USER stopped plus failure) can preempt a
    // hung stop for discard only.
    // While releasing, only an observed release permits early close, and only
    // if saving is already vetoed. A matching USER event alone cannot save.
    const interrupted = new Promise<boolean>((resolve) => {
      this.interruptCommand = (state: media.AVRecorderState, abnormal: boolean) => {
        const discard = releaseCanDiscard === undefined ? abnormal || (state === 'stopped' && this.failed) :
          state === 'released' && releaseCanDiscard();
        if (discard) resolve(false);
      };
    });
    try {
      return await Promise.race([command().then(() => true), interrupted]);
    } finally {
      this.interruptCommand = undefined;
    }
  }

  private async waitForTerminal(expected: media.AVRecorderState): Promise<boolean> {
    // A resolved command is not enough: a system interruption can also end a
    // recording. Require the matching USER event, with a bounded wait to discard.
    if (this.failed) return false;
    if (expected === 'stopped' ? this.userStopped : this.userReleased) return true;
    return new Promise<boolean>((resolve) => {
      const timeout = setTimeout(() => this.terminalEvent?.('error'), TERMINAL_EVENT_TIMEOUT_MS);
      this.terminalEvent = (state: media.AVRecorderState) => {
        if (state !== expected && state !== 'error') return;
        clearTimeout(timeout);
        this.terminalEvent = undefined;
        resolve(state === expected);
      };
    });
  }
}

class Playback implements MediaSession {
  private readonly path: string;
  private player?: media.AVPlayer;
  private input?: fs.File;
  private settleSource?: (ready: boolean) => void;
  private sawReleased: boolean = false;
  private notifyReleased?: () => void;

  constructor(path: string) {
    this.path = path;
  }

  async start(allowed: () => boolean, onSignal: (signal: MediaSignal) => void): Promise<void> {
    if (!allowed()) return;
    const player = await media.createAVPlayer();
    this.player = player;
    if (!allowed()) return;
    this.input = fs.openSync(this.path, fs.OpenMode.READ_ONLY);
    const size = fs.statSync(this.input.fd).size;
    player.on('error', () => onSignal('error'));
    player.on('stateChange', (state: media.AVPlayerState) => {
      if (state === 'initialized') this.settleSource?.(true);
      if (state === 'playing') onSignal('started');
      if (state === 'completed') onSignal('completed');
      if (state === 'released') {
        this.sawReleased = true;
        this.notifyReleased?.();
      }
      if (state === 'error' || state === 'paused' || state === 'stopped' || state === 'released') onSignal('terminated');
    });
    const ready = await this.initializeSource(player, this.input.fd, size);
    if (!allowed()) return;
    if (!ready) throw new Error('Local audio source did not initialize.');
    await player.prepare();
    if (allowed()) await player.play();
  }

  cancelStart(): boolean {
    this.settleSource?.(false);
    // AVPlayer.release() is valid in every state except 'released'. If
    // creation is pending there is no handle yet; start() checks the gate on return.
    return this.player !== undefined;
  }

  async close(_canSave: () => boolean): Promise<boolean> {
    this.settleSource?.(false);
    const player = this.player;
    if (player !== undefined) {
      if (!this.sawReleased && player.state !== 'released') {
        const released = new Promise<void>((resolve) => { this.notifyReleased = () => resolve(); });
        try {
          await Promise.race([player.release(), released]);
        } finally {
          this.notifyReleased = undefined;
        }
      }
      this.player = undefined;
    }
    if (this.input !== undefined) {
      fs.closeSync(this.input);
      this.input = undefined;
    }
    return false;
  }

  private initializeSource(player: media.AVPlayer, fd: number, length: number): Promise<boolean> {
    return new Promise<boolean>((resolve) => {
      const timeout = setTimeout(() => this.settleSource?.(false), 8000);
      this.settleSource = (ready: boolean) => {
        clearTimeout(timeout);
        this.settleSource = undefined;
        resolve(ready);
      };
      try {
        player.fdSrc = { fd: fd, offset: 0, length: length };
      } catch (_) {
        this.settleSource?.(false);
      }
    });
  }
}

class NativePlatform implements MediaPlatform {
  private readonly context: common.UIAbilityContext;
  private readonly files: PrivateFiles;
  private readonly archive: Archive;

  constructor(context: common.UIAbilityContext, files: PrivateFiles, archive: Archive) {
    this.context = context;
    this.files = files;
    this.archive = archive;
  }

  async requestMicrophone(): Promise<boolean> {
    const manager = abilityAccessCtrl.createAtManager();
    const result = await manager.requestPermissionsFromUser(this.context, ['ohos.permission.MICROPHONE']);
    return result.permissions.length === 1 && result.permissions[0] === 'ohos.permission.MICROPHONE' &&
      result.authResults.length === 1 && result.authResults[0] === abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
  }

  capture(id: string): MediaSession {
    return new Capture(id, this.files, this.archive);
  }

  playback(filename: string): MediaSession {
    return new Playback(this.files.path(filename));
  }
}

export function createController(context: common.UIAbilityContext): RecorderController {
  const files = new PrivateFiles(`${context.filesDir}/recordings`);
  const archive = new Archive(files);
  return new RecorderController(archive, new NativePlatform(context, files, archive));
}
