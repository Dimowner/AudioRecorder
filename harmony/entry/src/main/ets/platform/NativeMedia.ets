// SPDX-License-Identifier: Apache-2.0

import { abilityAccessCtrl, common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { fileIo as fs } from '@kit.CoreFileKit';
import { media } from '@kit.MediaKit';
import { Archive, ArchiveFiles } from '../core/Archive';
import { EndSignal, MediaPlatform, MediaSession, RecorderController } from '../core/Session';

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
  private finalized: boolean = false;

  constructor(id: string, files: PrivateFiles, archive: Archive) {
    this.id = id;
    this.files = files;
    this.archive = archive;
  }

  async start(allowed: () => boolean, onEnd: (signal: EndSignal) => void): Promise<void> {
    if (!allowed()) return;
    this.output = fs.openSync(this.files.path(this.archive.pending(this.id)), fs.OpenMode.CREATE | fs.OpenMode.READ_WRITE);
    const recorder = await media.createAVRecorder();
    this.recorder = recorder;
    if (!allowed()) return;
    recorder.on('error', () => onEnd('error'));
    recorder.on('stateChange', (state: media.AVRecorderState) => {
      if (state === 'error' || state === 'paused' || state === 'stopped' || state === 'released') onEnd('error');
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

  cancelStart(): void {
    // The controller invalidates allowed() synchronously. Let an already issued
    // native call finish before releasing the recorder it might still use.
  }

  async close(save: boolean): Promise<boolean> {
    const recorder = this.recorder;
    if (recorder !== undefined) {
      if (recorder.state === 'started') {
        try {
          await recorder.stop();
          this.finalized = save;
        } catch (_) {
          // Still release the microphone. A failed stop never publishes this file.
        }
      }
      if (recorder.state !== 'released') await recorder.release();
      this.recorder = undefined;
    }
    if (this.output !== undefined) {
      if (this.finalized) fs.fsyncSync(this.output.fd);
      fs.closeSync(this.output);
      this.output = undefined;
    }
    if (this.finalized && this.files.fileSize(this.archive.pending(this.id)) <= 0) {
      this.finalized = false;
    }
    this.archive.finish(this.id, this.finalized);
    return this.finalized;
  }
}

class Playback implements MediaSession {
  private readonly path: string;
  private player?: media.AVPlayer;
  private input?: fs.File;
  private settleSource?: (ready: boolean) => void;

  constructor(path: string) {
    this.path = path;
  }

  async start(allowed: () => boolean, onEnd: (signal: EndSignal) => void): Promise<void> {
    if (!allowed()) return;
    const player = await media.createAVPlayer();
    this.player = player;
    if (!allowed()) return;
    this.input = fs.openSync(this.path, fs.OpenMode.READ_ONLY);
    const size = fs.statSync(this.input.fd).size;
    player.on('error', () => onEnd('error'));
    player.on('stateChange', (state: media.AVPlayerState) => {
      if (state === 'initialized') this.settleSource?.(true);
      if (state === 'completed') onEnd('completed');
      if (state === 'error' || state === 'paused' || state === 'stopped' || state === 'released') onEnd('error');
    });
    const ready = await this.initializeSource(player, this.input.fd, size);
    if (!allowed()) return;
    if (!ready) throw new Error('Local audio source did not initialize.');
    await player.prepare();
    if (allowed()) await player.play();
  }

  cancelStart(): void {
    this.settleSource?.(false);
  }

  async close(_save: boolean): Promise<boolean> {
    if (this.player !== undefined) {
      if (this.player.state !== 'released') await this.player.release();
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
        this.settleSource(false);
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
