// SPDX-License-Identifier: Apache-2.0

export interface Recording {
  id: string;
  name: string;
  createdAt: number;
  size: number;
}

export interface ArchiveFiles {
  entries(): string[];
  fileSize(name: string): number;
  exists(name: string): boolean;
  move(from: string, to: string): void;
  remove(name: string): void;
}

const SAVED = /^(\d{13}-\d{6})__(.+)\.m4a$/;
const PENDING = /^\.\d{13}-\d{6}\.pending$/;

export class Archive {
  private serial: number = 0;

  constructor(private readonly files: ArchiveFiles) {}

  list(): Recording[] {
    const records: Recording[] = [];
    for (const file of this.files.entries()) {
      const match = SAVED.exec(file);
      if (match === null || !validName(match[2])) {
        continue;
      }
      const size = this.files.fileSize(file);
      if (size > 0) {
        records.push({ id: match[1], name: match[2], createdAt: Number(match[1].slice(0, 13)), size });
      }
    }
    return records.sort((a, b) => b.id.localeCompare(a.id));
  }

  discardInterrupted(): boolean {
    let allRemoved = true;
    for (const file of this.files.entries()) {
      if (PENDING.test(file)) {
        try {
          this.files.remove(file);
        } catch (_) {
          allRemoved = false;
        }
      }
    }
    return allRemoved;
  }

  nextId(now: number): string {
    const prefix = now.toString().padStart(13, '0');
    const occupied = this.files.entries();
    // Synchronous allocation by the only writer. Do not rely on wall-clock uniqueness.
    for (let n = 0; n < 1000000; n++) {
      const id = `${prefix}-${(this.serial++ % 1000000).toString().padStart(6, '0')}`;
      if (!occupied.some(file => file.startsWith(`${id}__`) || file === this.pending(id))) {
        return id;
      }
    }
    throw new Error('No recording file name available.');
  }

  pending(id: string): string {
    if (!/^\d{13}-\d{6}$/.test(id)) {
      throw new Error('Invalid recording ID.');
    }
    return `.${id}.pending`;
  }

  finish(id: string, keep: boolean): void {
    const from = this.pending(id);
    if (!keep) {
      if (this.files.exists(from)) {
        this.files.remove(from);
      }
      return;
    }
    if (this.files.fileSize(from) <= 0) {
      throw new Error('Recording file is empty.');
    }
    const date = new Date(Number(id.slice(0, 13))).toISOString().slice(0, 19).replace('T', ' ').replace(/:/g, '-');
    const suffix = id.slice(14);
    this.moveIfVacant(from, `${id}__Recording ${date} UTC (${suffix}).m4a`);
  }

  locate(id: string): string {
    return this.filename(this.find(id));
  }

  rename(id: string, input: string): void {
    const name = input.trim();
    if (!validName(name)) {
      throw new Error('Use 1–60 characters without path separators, controls or a trailing period.');
    }
    const current = this.find(id);
    if (current.name !== name) {
      this.moveIfVacant(this.filename(current), `${id}__${name}.m4a`);
    }
  }

  delete(id: string): void {
    this.files.remove(this.locate(id));
  }

  private find(id: string): Recording {
    const record = this.list().find(item => item.id === id);
    if (record === undefined) {
      throw new Error('Recording is no longer available.');
    }
    return record;
  }

  private filename(record: Recording): string {
    return `${record.id}__${record.name}.m4a`;
  }

  private moveIfVacant(from: string, to: string): void {
    if (this.files.exists(to)) {
      throw new Error('Destination already exists.');
    }
    this.files.move(from, to);
  }
}

function validName(name: string): boolean {
  return name.length > 0 && name.length <= 60 && name.trim() === name && !name.endsWith('.') &&
    !/[\\/:*?"<>|\x00-\x1f\x7f-\x9f\u061c\u200e\u200f\u2028-\u202e\u2066-\u2069]/.test(name);
}
