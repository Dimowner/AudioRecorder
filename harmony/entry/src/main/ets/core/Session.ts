// SPDX-License-Identifier: Apache-2.0

import { Archive, Recording } from './Archive';

export type Phase = 'idle' | 'permission' | 'starting' | 'recording' | 'playLoading' | 'playing' |
  'closing' | 'blocked';
export type EndSignal = 'completed' | 'error';

export interface ViewState {
  phase: Phase;
  message: string;
  startTime: number;
  playingId: string;
  records: Recording[];
  visible: boolean;
}

// Construction is inert; the platform checks allowed() after asynchronous setup,
// especially immediately before issuing the native start()/play() command.
export interface MediaSession {
  start(allowed: () => boolean, onEnd: (signal: EndSignal) => void): Promise<void>;
  cancelStart(): void;
  close(save: boolean): Promise<boolean>;
}

export interface MediaPlatform {
  requestMicrophone(): Promise<boolean>;
  capture(id: string): MediaSession;
  playback(filename: string): MediaSession;
}

class Operation {
  session?: MediaSession;
  cancelled: boolean = false;
  failed: boolean = false;
  save: boolean = false;
  finishMessage: string = '';

  constructor(readonly recording: boolean) {}
}

export class RecorderController {
  private foreground: boolean = false;
  private pageVisible: boolean = false;
  private phase: Phase = 'idle';
  private message: string = '';
  private records: Recording[] = [];
  private startTime: number = 0;
  private playingId: string = '';
  private op?: Operation;
  private observer?: (value: ViewState) => void;

  constructor(private readonly archive: Archive, private readonly platform: MediaPlatform) {}

  observe(observer?: (value: ViewState) => void): void {
    this.observer = observer;
    this.publish();
  }

  initialize(): void {
    try {
      if (!this.archive.discardInterrupted()) {
        this.message = 'An unfinished recording could not be removed.';
      }
    } catch (_) {
      this.message = 'Could not open the recordings folder.';
    }
    this.refresh();
  }

  refresh(): void {
    try {
      this.records = this.archive.list();
    } catch (_) {
      this.records = [];
      this.message = 'Could not load recordings. Try Reload.';
    }
    this.publish();
  }

  setForeground(value: boolean): void {
    this.foreground = value;
    this.visibilityChanged();
  }

  setPageVisible(value: boolean): void {
    this.pageVisible = value;
    this.visibilityChanged();
  }

  async record(): Promise<void> {
    if (!this.visible() || this.phase !== 'idle') return;
    const op = new Operation(true);
    this.op = op;
    this.setPhase('permission', '');
    let allowed = false;
    let permissionMessage = 'Microphone access was not granted. Allow it in system settings and tap Record again.';
    try {
      allowed = await this.platform.requestMicrophone();
    } catch (_) {
      permissionMessage = 'Could not request microphone access. Try again.';
    }
    if (!this.canStart(op)) {
      this.reset('Recording was cancelled. Tap Record again when ready.');
      return;
    }
    if (!allowed) {
      this.reset(permissionMessage);
      return;
    }
    this.setPhase('starting', '');
    try {
      op.session = this.platform.capture(this.archive.nextId(Date.now()));
    } catch (_) {
      this.reset('Could not open the recordings folder.');
      return;
    }
    await this.start(op);
  }

  async play(id: string): Promise<void> {
    if (!this.visible() || this.phase !== 'idle') return;
    const op = new Operation(false);
    try {
      op.session = this.platform.playback(this.archive.locate(id));
    } catch (_) {
      this.message = 'Could not open that recording.';
      this.refresh();
      return;
    }
    this.op = op;
    this.playingId = id;
    this.setPhase('playLoading', '');
    await this.start(op);
  }

  async stop(): Promise<void> {
    await this.stopFor(false);
  }

  async retryCleanup(): Promise<void> {
    const op = this.op;
    if (op !== undefined && this.phase === 'blocked') {
      await this.finish(op);
    }
  }

  rename(id: string, name: string): boolean {
    if (!this.visible() || this.phase !== 'idle') return false;
    try {
      this.archive.rename(id, name);
      this.message = 'Recording renamed.';
    } catch (error) {
      this.message = error instanceof Error && error.message.startsWith('Use 1–60') ? error.message :
        'Could not rename that recording.';
      this.refresh();
      return false;
    }
    this.refresh();
    return true;
  }

  deleteConfirmed(id: string): void {
    if (!this.visible() || this.phase !== 'idle') return;
    try {
      this.archive.delete(id);
      this.message = 'Recording deleted.';
    } catch (_) {
      this.message = 'Could not delete that recording.';
    }
    this.refresh();
  }

  private async start(op: Operation): Promise<void> {
    const session = op.session;
    if (session === undefined) return;
    try {
      await session.start(() => this.canStart(op), signal => this.onEnd(op, signal));
    } catch (_) {
      if (!op.cancelled) op.failed = true;
    }
    if (!this.canStart(op)) {
      op.finishMessage = op.failed ? (op.recording ? 'Could not start recording.' : 'Could not play that recording.') :
        (op.recording ? 'Recording start cancelled.' : 'Playback ended.');
      await this.finish(op);
      return;
    }
    this.startTime = Date.now();
    this.setPhase(op.recording ? 'recording' : 'playing', '');
  }

  private onEnd(op: Operation, signal: EndSignal): void {
    if (this.op !== op || this.phase === 'closing' || this.phase === 'blocked') return;
    op.failed = signal === 'error';
    if (this.phase === 'starting' || this.phase === 'playLoading') {
      op.cancelled = true;
      op.session?.cancelStart();
    } else {
      op.finishMessage = signal === 'completed' ? 'Playback finished.' :
        (op.recording ? 'Recording was interrupted and not saved.' : 'Playback was interrupted.');
      this.finish(op).catch(() => {});
    }
  }

  private async stopFor(hidden: boolean): Promise<void> {
    const op = this.op;
    if (op === undefined) return;
    if (this.phase === 'permission' || this.phase === 'starting' || this.phase === 'playLoading') {
      op.cancelled = true;
      op.session?.cancelStart();
      this.message = 'Cancelling…';
      this.publish();
    } else if (this.phase === 'recording' || this.phase === 'playing') {
      op.save = this.phase === 'recording';
      op.finishMessage = op.save ? (hidden ? 'Recording saved when the app left the foreground.' : 'Recording saved.') :
        'Playback stopped.';
      await this.finish(op);
    }
  }

  private async finish(op: Operation): Promise<void> {
    const session = op.session;
    if (session === undefined) return;
    this.setPhase('closing', '');
    try {
      const saved = await session.close(op.save);
      this.reset(op.save && !saved ? 'Recording could not be saved.' : op.finishMessage);
      if (saved) this.refresh();
    } catch (_) {
      this.setPhase('blocked', 'Cleanup incomplete. No new recording can start. Retry cleanup or close the app.');
    }
  }

  private canStart(op: Operation): boolean {
    return this.op === op && this.visible() && !op.cancelled && !op.failed;
  }

  private visible(): boolean {
    return this.foreground && this.pageVisible;
  }

  private visibilityChanged(): void {
    if (!this.visible()) this.stopFor(true).catch(() => {});
    this.publish();
  }

  private reset(message: string): void {
    this.op = undefined;
    this.startTime = 0;
    this.playingId = '';
    this.setPhase('idle', message);
  }

  private setPhase(phase: Phase, message: string): void {
    this.phase = phase;
    this.message = message;
    this.publish();
  }

  private publish(): void {
    const value: ViewState = {
      phase: this.phase, message: this.message, startTime: this.startTime,
      playingId: this.playingId, records: this.records, visible: this.visible()
    };
    this.observer?.(value);
  }
}
