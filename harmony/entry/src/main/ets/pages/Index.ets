// SPDX-License-Identifier: Apache-2.0

import { Recording } from '../core/Archive';
import { Phase, RecorderController, ViewState } from '../core/Session';

const BACKGROUND = '#111722';
const CARD = '#1D2635';
const PRIMARY = '#F5F8FF';
const SECONDARY = '#BBC8DD';
const CONTROL = '#31415D';
const ACTIVE = '#A52342';
const WARNING = '#FFD2D6';

@Entry
@Component
struct Index {
  @State private phase: Phase = 'idle';
  @State private visible: boolean = false;
  @State private message: string = '';
  @State private records: Recording[] = [];
  @State private playingId: string = '';
  @State private elapsed: string = '00:00';
  @State private editingId: string = '';
  @State private editMode: string = '';
  @State private draft: string = '';
  private controller?: RecorderController;
  private started: number = 0;
  private ticker?: number;

  aboutToAppear(): void {
    this.controller = this.getUIContext().getSharedLocalStorage()?.get<RecorderController>('recorderController');
    if (this.controller === undefined) {
      this.message = 'Unable to open the recorder. Close and reopen the app.';
      return;
    }
    this.controller.observe((state: ViewState) => {
      this.phase = state.phase;
      this.visible = state.visible;
      this.message = state.message;
      this.records = state.records;
      this.playingId = state.playingId;
      this.started = state.startTime;
      this.updateTicker();
      if (!state.visible) this.clearEdit();
    });
  }

  onPageShow(): void {
    this.controller?.setPageVisible(true);
  }

  onPageHide(): void {
    this.controller?.setPageVisible(false);
  }

  aboutToDisappear(): void {
    this.controller?.setPageVisible(false);
    this.controller?.observe();
    this.stopTicker();
  }

  private updateTicker(): void {
    if (this.phase !== 'recording') {
      this.stopTicker();
      this.elapsed = '00:00';
    } else if (this.ticker === undefined) {
      this.tick();
      this.ticker = setInterval(() => this.tick(), 250);
    }
  }

  private stopTicker(): void {
    if (this.ticker !== undefined) {
      clearInterval(this.ticker);
      this.ticker = undefined;
    }
  }

  private tick(): void {
    const seconds = Math.max(0, Math.floor((Date.now() - this.started) / 1000));
    this.elapsed = `${Math.floor(seconds / 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}`;
  }

  private clearEdit(): void {
    this.editMode = '';
    this.editingId = '';
    this.draft = '';
  }

  private status(): string {
    switch (this.phase) {
      case 'permission': return 'Waiting for microphone permission';
      case 'starting': return 'Starting microphone…';
      case 'recording': return '●  RECORDING';
      case 'playLoading': return 'Opening recording…';
      case 'playing': return 'Playing a recording';
      case 'closing': return 'Stopping and releasing audio…';
      case 'blocked': return 'Audio cleanup needed';
      default: return 'Ready to record';
    }
  }

  @Builder
  action(label: string, color: string, enabled: boolean, onTap: () => void) {
    Button(label, { type: ButtonType.Normal })
      .constraintSize({ minHeight: 48 })
      .borderRadius(10)
      .backgroundColor(color)
      .fontColor(PRIMARY)
      .fontSize(15)
      .enabled(enabled)
      .onClick(onTap)
  }

  @Builder
  header() {
    Column({ space: 12 }) {
      Text('Audio Recorder')
        .fontSize(30).fontColor(PRIMARY).fontWeight(FontWeight.Bold)
      Text('LOCAL PORT  ·  MICROPHONE ONLY')
        .fontSize(12).fontColor(SECONDARY).fontWeight(FontWeight.Medium)
      Column({ space: 12 }) {
        Text(this.status())
          .fontSize(20).fontWeight(FontWeight.Bold)
          .fontColor(this.phase === 'recording' ? WARNING : PRIMARY)
        if (this.phase === 'recording') {
          Text(this.elapsed).fontSize(42).fontColor(PRIMARY).fontWeight(FontWeight.Medium)
          this.action('Stop recording', ACTIVE, true, () => { this.controller?.stop(); })
        } else if (this.phase === 'permission' || this.phase === 'starting' || this.phase === 'playLoading') {
          this.action('Cancel', CONTROL, this.message !== 'Cancelling…', () => { this.controller?.stop(); })
        } else if (this.phase === 'playing') {
          this.action('Stop playback', CONTROL, true, () => { this.controller?.stop(); })
        } else if (this.phase === 'blocked') {
          this.action('Retry cleanup', CONTROL, true, () => { this.controller?.retryCleanup(); })
        } else if (this.phase === 'idle') {
          this.action('Record', ACTIVE, this.visible && this.editMode === '', () => { this.controller?.record(); })
        }
        Text('Recordings stay in this app. Leaving the foreground stops audio.')
          .fontSize(14).fontColor(SECONDARY)
      }.width('100%').padding(18).backgroundColor(CARD).borderRadius(18)
        .alignItems(HorizontalAlign.Start)
    }.width('100%').padding({ bottom: 12 }).alignItems(HorizontalAlign.Start)
  }

  @Builder
  recordingRow(record: Recording) {
    Column({ space: 10 }) {
      Text(record.name)
        .fontSize(17).fontWeight(FontWeight.Medium).fontColor(PRIMARY)
        .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
      Text(`${new Date(record.createdAt).toLocaleString()}  ·  ${(record.size / 1024).toFixed(1)} KiB`)
        .fontSize(13).fontColor(SECONDARY)
      if (this.playingId === record.id) {
        Text(this.phase === 'playing' ? 'Playing this recording' : 'Playback in progress')
          .fontSize(14).fontColor(PRIMARY)
      }
      if (this.editingId === record.id && this.editMode === 'rename') {
        TextInput({ text: this.draft, placeholder: 'Recording name' })
          .fontColor(PRIMARY).backgroundColor(BACKGROUND).placeholderColor(SECONDARY)
          .accessibilityText('Recording name').maxLength(60)
          .onChange((value: string) => { this.draft = value; })
        Flex({ wrap: FlexWrap.Wrap }) {
          this.action('Save name', CONTROL, this.visible, () => {
            if (this.controller?.rename(record.id, this.draft)) this.clearEdit();
          })
          this.action('Cancel', CARD, true, () => { this.clearEdit(); })
        }
      } else if (this.editingId === record.id && this.editMode === 'delete') {
        Text('Permanently delete this recording? This cannot be undone.')
          .fontSize(14).fontColor(WARNING)
        Flex({ wrap: FlexWrap.Wrap }) {
          this.action('Cancel', CONTROL, true, () => { this.clearEdit(); })
          this.action('Delete permanently', ACTIVE, this.visible, () => {
            this.controller?.deleteConfirmed(record.id);
            this.clearEdit();
          })
        }
      } else {
        Flex({ wrap: FlexWrap.Wrap }) {
          this.action('Play', CONTROL, this.visible && this.phase === 'idle' && this.editMode === '', () => {
            this.controller?.play(record.id);
          })
          this.action('Rename', CARD, this.visible && this.phase === 'idle' && this.editMode === '', () => {
            this.editingId = record.id;
            this.draft = record.name;
            this.editMode = 'rename';
          })
          this.action('Delete', CARD, this.visible && this.phase === 'idle' && this.editMode === '', () => {
            this.editingId = record.id;
            this.editMode = 'delete';
          })
        }
      }
    }.width('100%').padding(16).backgroundColor(CARD).borderRadius(14).alignItems(HorizontalAlign.Start)
  }

  build() {
    Column({ space: 8 }) {
      this.header()
      if (this.message !== '') {
        Text(this.message).fontSize(14).fontColor(SECONDARY).width('100%')
      }
      Row({ space: 8 }) {
        Text(`Recordings (${this.records.length})`)
          .fontSize(19).fontColor(PRIMARY).fontWeight(FontWeight.Bold).layoutWeight(1)
        this.action('Reload', CONTROL, this.visible && this.phase === 'idle' && this.editMode === '', () => {
          this.controller?.refresh();
        })
      }.width('100%')
      if (this.records.length === 0) {
        Text('No saved recordings. Tap Record to make one.')
          .fontSize(15).fontColor(SECONDARY).width('100%').padding({ top: 12 })
      } else {
        List({ space: 10 }) {
          ForEach(this.records, (record: Recording) => {
            ListItem() { this.recordingRow(record) }
          }, (record: Recording) => `${record.id}:${record.name}`)
        }.width('100%').layoutWeight(1)
      }
    }.width('100%').height('100%').padding(16).backgroundColor(BACKGROUND).alignItems(HorizontalAlign.Start)
  }
}
