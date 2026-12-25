import type { CipherSyncSettings } from './types';

/** The name of the MCP bridge's command, and the name the vault gets in an agent's configuration. */
const BRIDGE_COMMAND = 'cipher-sync-mcp';
const SERVER_NAME = 'vault';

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

type AgentSettings = Pick<CipherSyncSettings, 'serverUrl' | 'encryptionEnabled' | 'encryptionPassphrase' | 'encryptionSaltB64'>;

/** What the settings still lack before an agent can be connected, in words; null when nothing. */
export function missingForAgent(settings: AgentSettings): string | null {
  if (mcpUrl(settings.serverUrl) === null) return 'Enter the server URL first.';
  if (!settings.encryptionEnabled || !settings.encryptionPassphrase || !settings.encryptionSaltB64) {
    return 'Agents work with an encrypted vault: turn encryption on and set the passphrase and the salt first.';
  }
  return null;
}

/** Tells a connection key from anything else pasted in its place; the digit is the format's version. */
const KEY_PREFIX = 'cipher-sync-1.';

/**
 * Everything an agent needs to open the vault, as one line to paste. It is encoded, not encrypted:
 * whoever has it can read and change the whole vault. The bridge reads it in local-mcp/config.mjs.
 */
export function connectionKey(settings: AgentSettings, mcpToken: string): string {
  const bytes = new TextEncoder().encode(JSON.stringify({
    url: mcpUrl(settings.serverUrl),
    token: mcpToken,
    passphrase: settings.encryptionPassphrase,
    salt: settings.encryptionSaltB64,
  }));
  const base64 = btoa(Array.from(bytes, (byte) => String.fromCharCode(byte)).join(''));
  return KEY_PREFIX + base64.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

/** The entry for an agent's MCP configuration, in the format most agents share. */
export function agentConfig(settings: AgentSettings, mcpToken: string): string {
  const env = { VAULT_CONNECTION: connectionKey(settings, mcpToken) };
  return JSON.stringify({ mcpServers: { [SERVER_NAME]: { command: BRIDGE_COMMAND, env } } }, null, 2);
}
