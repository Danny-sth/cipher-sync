/**
 * Minimal 'obsidian' module mock for the protocol test harness (vitest alias).
 * Only what the sync classes actually touch: TFile/TFolder for instanceof checks,
 * a no-op Notice, and a requestUrl that must never be reached (tests inject a
 * fake SyncApiClient; a call here means a seam was missed).
 */

export class TAbstractFile {
  path = '';
  name = '';
}

export class TFile extends TAbstractFile {
  stat: { mtime: number; size: number; ctime: number } = { mtime: 0, size: 0, ctime: 0 };
}

export class TFolder extends TAbstractFile {
  children: TAbstractFile[] = [];
}

export class Notice {
  constructor(_message?: string, _timeout?: number) {}
  setMessage(_message: string): void {}
  hide(): void {}
}

export class Plugin {
  app: any;
  constructor(app?: any) {
    this.app = app;
  }
  addSettingTab(_tab: unknown): void {}
  addStatusBarItem(): { setText: (text: string) => void; setAttribute: (k: string, v: string) => void } {
    return { setText() {}, setAttribute() {} };
  }
  addCommand(_command: unknown): void {}
  registerEvent(_event: unknown): void {}
  registerDomEvent(_target: unknown, _type: string, _cb: (...args: any[]) => void): void {}
  registerInterval(id: number): number {
    return id;
  }
  async loadData(): Promise<unknown> {
    return null;
  }
  async saveData(_data: unknown): Promise<void> {}
}

export class PluginSettingTab {
  app: any;
  plugin: any;
  constructor(app: any, plugin: any) {
    this.app = app;
    this.plugin = plugin;
  }
  update(): void {}
}

export class Modal {
  app: any;
  contentEl: any = { empty() {}, createEl() {}, win: { navigator: { clipboard: { writeText: async () => {} } } } };
  constructor(app: any) {
    this.app = app;
  }
  setTitle(_title: string): void {}
  open(): void {}
  close(): void {}
}

export class Setting {
  constructor(_el: any) {}
  setName(_name: string): this { return this; }
  setDesc(_desc: string): this { return this; }
  addText(_cb: (t: any) => void): this { return this; }
  addToggle(_cb: (t: any) => void): this { return this; }
  addButton(_cb: (b: any) => void): this { return this; }
}

// Type-only in the plugin sources; a runtime value is still exported so a stray
// value-position use fails loudly instead of crashing the module load.
export type App = any;
export type Menu = any;

export async function requestUrl(_req: unknown): Promise<never> {
  throw new Error('requestUrl must not be called in tests — inject a FakeApiClient');
}

export function normalizePath(p: string): string {
  return p;
}
