import type { VaultCipher } from './crypto/VaultCipher';
import type { AgentAccessAnswer, SyncApiClient } from './sync/SyncApiClient';
import type { CipherSyncSettings } from './types';

/** The name the vault gets in an agent's configuration. */
const SERVER_NAME = 'vault';

type AgentSettings = Pick<CipherSyncSettings, 'serverUrl' | 'encryptionEnabled' | 'encryptionPassphrase' | 'encryptionSaltB64'>;

/** The server's MCP endpoint, next to the WebSocket address the plugin syncs through. Null: not an address. */
export function mcpUrl(serverUrl: string): string | null {
  let url: URL;
  try {
    url = new URL(serverUrl);
  } catch {
    return null;
  }
  const scheme = { 'wss:': 'https:', 'ws:': 'http:' }[url.protocol];
  if (scheme === undefined) return null;
  return `${scheme}//${url.host}${url.pathname.replace(/\/(ws\/?)?$/, '')}/mcp`;
}

/** Whether what is sent there can be read on the way: true for anything but TLS or this very computer. */
function isReadableOnTheWay(serverUrl: string): boolean {
  const { protocol, hostname } = new URL(serverUrl);
  return protocol !== 'wss:' && !['localhost', '127.0.0.1', '[::1]'].includes(hostname);
}

/** What stands in the way of giving the server the key, in words; null when nothing. */
export function obstacle(settings: AgentSettings): string | null {
  if (mcpUrl(settings.serverUrl) === null) return 'Enter the server URL first.';
  if (!settings.encryptionEnabled || !settings.encryptionPassphrase || !settings.encryptionSaltB64) {
    return 'AI access works with an encrypted vault: turn encryption on and set the passphrase and the salt first.';
  }
  if (isReadableOnTheWay(settings.serverUrl)) {
    return 'The server URL begins with ws://, so the vault key could be read on its way. Use a wss:// address.';
  }
  return null;
}

/** Gives the server the vault key. The settings must have no {@link obstacle}. */
async function giveKey(api: SyncApiClient, cipher: VaultCipher, enable: boolean): Promise<AgentAccessAnswer> {
  const key = cipher.exportKey();
  try {
    return await api.openAgentAccess(key, enable);
  } finally {
    new Uint8Array(key).fill(0);
  }
}

/**
 * All an agent needs to connect, in one line: the address and, after `#`, the token. That part of an address is
 * never sent to a server, so a link that is opened by mistake gives the token to nobody.
 */
export function connectionLink(serverUrl: string, token: string): string {
  return `${mcpUrl(serverUrl) ?? ''}#token=${encodeURIComponent(token)}`;
}

/** The entry for an agent's MCP configuration, in the format most agents share. */
export function agentConfig(serverUrl: string, token: string): string {
  const server = { type: 'http', url: mcpUrl(serverUrl), headers: { Authorization: `Bearer ${token}` } };
  return JSON.stringify({ mcpServers: { [SERVER_NAME]: server } }, null, 2);
}

/** What {@link AgentAccess} needs from the plugin. */
interface Host {
  settings: CipherSyncSettings;
  /** The cipher this device syncs with; null while encryption is off or not set up. */
  cipher(): VaultCipher | null;
  save(): Promise<void>;
  /** Tells the user that something they should know about happened by itself. */
  warn(message: string): void;
}

const REFUSED: Readonly<Record<Extract<AgentAccessAnswer, { refused: string }>['refused'], string>> = {
  'wrong-key': 'The passphrase or the salt on this device is not the one the notes on the server are encrypted with.',
  'turned-off': 'AI access was turned off on another device.',
  'old-server': 'AI access needs a server of version 4.0.0 or newer. Update the server.',
};

/** AI access of this device: turns it on and off, and brings the server the key after a restart. */
export class AgentAccess {
  private inFlightConnect: Promise<void> | null = null;
  private epoch = 0;

  constructor(private readonly host: Host, private readonly api: SyncApiClient) {}

  /**
   * Turns access on, or asks for the token again while it is on.
   *
   * @returns the token agents connect with
   * @throws with a message for the user when access cannot be opened
   */
  async turnOn(): Promise<string> {
    this.epoch++;
    const { settings } = this.host;
    const cipher = this.host.cipher();
    const reason = obstacle(settings);
    if (reason !== null) throw new Error(reason);
    if (cipher === null) throw new Error('The encryption settings were changed just now. Restart the app first.');
    const answer = await giveKey(this.api, cipher, true);
    if ('refused' in answer) throw new Error(REFUSED[answer.refused]);
    await this.remember(true);
    return answer.token;
  }

  /** Makes the server forget the key. When it cannot be reached, access stays on, here and there. */
  async turnOff(): Promise<void> {
    this.epoch++;
    await this.api.closeAgentAccess();
    await this.remember(false);
  }

  /** The server may have been restarted since: it holds the key in memory only. */
  onConnected(): Promise<void> {
    if (this.inFlightConnect) return this.inFlightConnect;
    const task = this.pushKeyOnConnect().finally(() => {
      if (this.inFlightConnect === task) this.inFlightConnect = null;
    });
    this.inFlightConnect = task;
    return task;
  }

  private async pushKeyOnConnect(): Promise<void> {
    const epoch = this.epoch;
    const { settings } = this.host;
    const cipher = this.host.cipher();
    if (!settings.agentAccess || cipher === null || obstacle(settings) !== null) return;
    const answer = await giveKey(this.api, cipher, false);
    if (epoch !== this.epoch) return;
    if (!('refused' in answer)) return;
    if (answer.refused === 'turned-off') await this.remember(false);
    this.host.warn(REFUSED[answer.refused]);
  }

  private async remember(on: boolean): Promise<void> {
    this.host.settings.agentAccess = on;
    await this.host.save();
  }
}
