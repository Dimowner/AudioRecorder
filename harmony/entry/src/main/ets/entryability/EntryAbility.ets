// SPDX-License-Identifier: Apache-2.0

import { UIAbility } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { RecorderController } from '../core/Session';
import { createController } from '../platform/NativeMedia';

export default class EntryAbility extends UIAbility {
  private controller?: RecorderController;

  onCreate(): void {
    this.controller = createController(this.context);
    this.controller.initialize();
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    const storage = new LocalStorage();
    storage.setOrCreate('recorderController', this.controller);
    windowStage.loadContent('pages/Index', storage, (err) => {
      if (err.code) {
        hilog.error(0, 'LocalRecorder', 'Could not load recorder screen (%{public}d)', err.code);
      }
    });
  }

  onForeground(): void {
    this.controller?.setForeground(true);
  }

  onBackground(): void {
    this.controller?.setForeground(false);
  }

  onWindowStageDestroy(): void {
    this.controller?.setPageVisible(false);
  }

  onDestroy(): void {
    this.controller?.setForeground(false);
  }
}
