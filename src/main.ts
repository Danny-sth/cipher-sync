import { Plugin, TFile } from 'obsidian';
import { AgentAccess } from './agentAccess';
import { SyncApiClient } from './sync/SyncApiClient';
import { SyncManager } from './sync/SyncManager';
import { CipherSyncSettings, DEFAULT_SETTINGS } from './types';
import { resolveSettings, SECRET_KEYS, secretId, withoutSecrets, type Secrets } from './settings';
import { CipherSyncSettingTab } from './settingsTab';
import { BRAND } from './ui/brand';
import { BrandNotice } from './ui/notice';

/** Delay before the first connection attempt, so Obsidian finishes loading the vault first. */
const AUTO_CONNECT_DELAY_MS = 2000;
/** Delay after the app becomes visible before checking the connection. */
const VISIBILITY_RECONNECT_DELAY_MS = 500;
/** How often a dropped connection is retried while auto connect is on. */
const RECONNECT_CHECK_INTERVAL_MS = 30000;

export default class CipherSyncPlugin extends Plugin {
  settings: CipherSyncSettings = DEFAULT_SETTINGS;
  syncManager: SyncManager | null = null;
  agentAccess: AgentAccess | null = null;
  private statusBarItem: HTMLElement | null = null;
  private autoConnectTimer: number | null = null;
  private visibilityTimer: number | null = null;
  private unloaded = false;

  async onload(): Promise<void> {
    this.unloaded = false;
    await this.loadSettings();
    if (this.unloaded) return;
    this.addSettingTab(new CipherSyncSettingTab(this.app, this));

    this.statusBarItem = this.addStatusBarItem();
    this.updateStatusBar(false);

    this.addCommand({
      id: 'connect',
      name: 'Connect',
      callback: () => void this.connect(true),
    });
    this.addCommand({
      id: 'disconnect',
      name: 'Disconnect',
      callback: () => this.disconnect(),
    });
    this.addCommand({
      id: 'full-sync',
      name: 'Full sync',
      callback: () => void this.syncManager?.requestFullSync(),
    });
    this.addCommand({
      id: 'full-sync-apply-deletions',
      name: 'Full sync and apply deletions',
      callback: () => void this.syncManager?.requestFullSync(true),
    });
    this.addCommand({
      id: 'full-sync-accept-refused',
      name: 'Full sync and accept refused versions',
      callback: () => void this.syncManager?.requestFullSync(false, true),
    });

    this.syncManager = new SyncManager(this.app, this.settings);
    this.agentAccess = new AgentAccess(
      {
        settings: this.settings,
        cipher: () => this.syncManager?.sessionCipher ?? null,
        save: () => this.saveSettings(),
        warn: (message) => void new BrandNotice(BRAND, 'warning', message),
      },
      new SyncApiClient(this.settings)
    );
    this.syncManager.onConnectionChange = (connected) => {
      this.updateStatusBar(connected);
      if (!connected) return;
      this.agentAccess?.onConnected().catch((e) => console.error('[CipherSync] The server did not take the key for AI access:', e));
    };
    await this.syncManager.init();
    if (this.unloaded) {
      this.syncManager.destroy();
      return;
    }

    this.registerEvent(
      this.app.vault.on('create', (file) => {
        if (file instanceof TFile) this.syncManager?.queueFileChange(file);
      })
    );
    this.registerEvent(
      this.app.vault.on('modify', (file) => {
        if (file instanceof TFile) this.syncManager?.queueFileChange(file);
      })
    );
    this.registerEvent(
      this.app.vault.on('delete', (file) => {
        if (file instanceof TFile) this.syncManager?.queueFileDelete(file.path);
      })
    );
    this.registerEvent(
      this.app.vault.on('rename', (file, oldPath) => {
        if (file instanceof TFile) this.syncManager?.queueFileRename(file, oldPath);
      })
    );

    if (this.settings.autoConnect && this.settings.token) {
      this.autoConnectTimer = window.setTimeout(() => {
        this.autoConnectTimer = null;
        void this.connect();
      }, AUTO_CONNECT_DELAY_MS);
    }

    // Mobile operating systems suspend the socket in the background: catch up as soon
    // as the app is visible again.
    this.registerDomEvent(activeDocument, 'visibilitychange', () => this.handleVisibilityChange());

    this.registerInterval(
      window.setInterval(() => {
        if (this.settings.autoConnect && !this.syncManager?.isConnected()) {
          void this.connect();
        }
      }, RECONNECT_CHECK_INTERVAL_MS)
    );
  }

  private handleVisibilityChange(): void {
    if (this.visibilityTimer !== null) {
      window.clearTimeout(this.visibilityTimer);
      this.visibilityTimer = null;
    }
    if (activeDocument.visibilityState !== 'visible' || !this.settings.autoConnect) return;
    this.visibilityTimer = window.setTimeout(() => {
      this.visibilityTimer = null;
      if (!this.settings.autoConnect) return;
      if (this.syncManager?.isConnected()) {
        void this.syncManager.catchUpOnResume();
      } else {
        void this.connect();
      }
    }, VISIBILITY_RECONNECT_DELAY_MS);
  }

  private clearPendingTimers(): void {
    if (this.autoConnectTimer !== null) {
      window.clearTimeout(this.autoConnectTimer);
      this.autoConnectTimer = null;
    }
    if (this.visibilityTimer !== null) {
      window.clearTimeout(this.visibilityTimer);
      this.visibilityTimer = null;
    }
  }

  onunload(): void {
    this.unloaded = true;
    this.clearPendingTimers();
    this.syncManager?.destroy();
  }

  /** Connects to the server. `byUser` is true when the user asked for it, false when the plugin tries by itself. */
  async connect(byUser = false): Promise<void> {
    if (this.autoConnectTimer !== null) {
      window.clearTimeout(this.autoConnectTimer);
      this.autoConnectTimer = null;
    }
    if (!this.settings.token) {
      if (byUser) new BrandNotice(BRAND, 'warning', 'Set the server token in the plugin settings first.');
      return;
    }
    await this.syncManager?.connect(byUser);
  }

  disconnect(): void {
    this.clearPendingTimers();
    this.syncManager?.disconnect();
    this.updateStatusBar(false);
    new BrandNotice(BRAND, 'info', 'Disconnected.');
  }

  private updateStatusBar(connected: boolean): void {
    if (!this.statusBarItem) return;
    this.statusBarItem.setText(connected ? '🟢 Sync' : '🔴 Sync');
    this.statusBarItem.setAttribute('aria-label', connected ? 'Cipher Sync: connected' : 'Cipher Sync: disconnected');
  }

  async loadSettings(): Promise<void> {
    const stored = (await this.loadData()) as Partial<CipherSyncSettings> | null;
    const secrets: Partial<Secrets> = {};
    for (const key of SECRET_KEYS) secrets[key] = this.app.secretStorage.getSecret(secretId(key)) ?? undefined;
    const { settings, save } = resolveSettings(stored, secrets);
    this.settings = settings;
    if (save) {
      await this.saveSettings();
      if (stored?.deviceId && stored.deviceId !== settings.deviceId) {
        new BrandNotice(BRAND, 'info', `Device ID “${stored.deviceId}” was replaced with ${settings.deviceId}.`);
      }
    }
  }

  /** Secrets go to the keychain, the rest to data.json. */
  async saveSettings(): Promise<void> {
    for (const key of SECRET_KEYS) {
      const id = secretId(key);
      if (this.app.secretStorage.getSecret(id) !== (this.settings[key] || null)) {
        this.app.secretStorage.setSecret(id, this.settings[key]);
      }
    }
    await this.saveData(withoutSecrets(this.settings));
  }
}
