import { beforeEach, describe, expect, it, vi } from 'vitest';

const requestUrl = vi.hoisted(() => vi.fn());
vi.mock('obsidian', async (orig) => ({ ...(await orig<typeof import('obsidian')>()), requestUrl }));

import { AgentAccess, agentConfig, connectionLink, mcpUrl, obstacle } from '../src/agentAccess';
import { VaultCipher } from '../src/crypto/VaultCipher';
import { deriveKey } from '../src/crypto/VaultCrypto';
import { SyncApiClient } from '../src/sync/SyncApiClient';
import { CipherSyncSettings, DEFAULT_SETTINGS } from '../src/types';

const salt = new Uint8Array([1, 2, 3, 4]);
const cipher = await VaultCipher.fromPassphrase('pass phrase', salt);
const keyHex = Buffer.from(await deriveKey('pass phrase', salt)).toString('hex');

let settings: CipherSyncSettings;
let saved: boolean[];
let warnings: string[];
/** What went to the server: the body is read at the time of the call, since the key is wiped after it. */
let sent: { method: string; url: string; body?: string }[];
let bodies: ArrayBuffer[];

function access(own: VaultCipher | null = cipher): AgentAccess {
  return new AgentAccess(
    {
      settings,
      cipher: () => own,
      save: async () => void saved.push(settings.agentAccess),
      warn: (message) => void warnings.push(message),
    },
    new SyncApiClient(settings)
  );
}

function serverAnswers(status: number, json?: unknown): void {
  requestUrl.mockImplementation(async (request: { method: string; url: string; body?: ArrayBuffer }) => {
    sent.push({ method: request.method, url: request.url, body: request.body && Buffer.from(request.body).toString('hex') });
    if (request.body) bodies.push(request.body);
    return { status, json };
  });
}

beforeEach(() => {
  settings = {
    ...DEFAULT_SETTINGS,
    serverUrl: 'wss://sync.example.com/ws',
    token: 'sync-token',
    encryptionPassphrase: 'pass phrase',
    encryptionSaltB64: 'AQIDBA==',
  };
  saved = [];
  warnings = [];
  sent = [];
  bodies = [];
  requestUrl.mockReset();
});

describe('AI access', () => {
  it('is off by default, and then a connect sends the server nothing', async () => {
    expect(DEFAULT_SETTINGS.agentAccess).toBe(false);
    await access().onConnected();
    expect(sent).toEqual([]);
  });

  it('gives the key when it is turned on, returns the token and wipes the copy of the key', async () => {
    serverAnswers(200, { token: 'mcp-token' });

    expect(await access().turnOn()).toBe('mcp-token');

    expect(sent).toEqual([{ method: 'PUT', url: 'https://sync.example.com/api/agent-access?enable=true', body: keyHex }]);
    expect(saved).toEqual([true]);
    expect(Buffer.from(bodies[0]).every((byte) => byte === 0)).toBe(true);
    // The copy was wiped, not the key the device syncs with.
    expect(Buffer.from(cipher.exportKey()).toString('hex')).toBe(keyHex);
  });

  it('brings the key again on a connect, without turning on what was turned off elsewhere', async () => {
    settings.agentAccess = true;
    serverAnswers(200, { token: 'mcp-token' });
    await access().onConnected();
    expect(sent).toEqual([{ method: 'PUT', url: 'https://sync.example.com/api/agent-access', body: keyHex }]);

    serverAnswers(409);
    await access().onConnected();
    expect(settings.agentAccess).toBe(false);
    expect(warnings).toEqual(['AI access was turned off on another device.']);
  });

  it('deduplicates concurrent onConnected calls during mobile reconnect flaps', async () => {
    settings.agentAccess = true;
    let release!: () => void;
    const gate = new Promise<void>((resolve) => { release = resolve; });
    requestUrl.mockImplementation(async (request: { method: string; url: string; body?: ArrayBuffer }) => {
      sent.push({ method: request.method, url: request.url, body: request.body && Buffer.from(request.body).toString('hex') });
      await gate;
      return { status: 409 };
    });

    const a = access();
    const p1 = a.onConnected();
    const p2 = a.onConnected();
    const p3 = a.onConnected();
    release();
    await Promise.all([p1, p2, p3]);

    expect(sent).toHaveLength(1);
    expect(warnings).toEqual(['AI access was turned off on another device.']);
    expect(settings.agentAccess).toBe(false);
  });

  it('ignores a stale 409 from onConnected after local turnOff or turnOn', async () => {
    settings.agentAccess = true;
    let releaseConnect!: () => void;
    const connectGate = new Promise<void>((resolve) => { releaseConnect = resolve; });
    requestUrl.mockImplementation(async (request: { method: string; url: string }) => {
      sent.push({ method: request.method, url: request.url });
      if (request.method === 'PUT' && !request.url.includes('enable=true')) {
        await connectGate;
        return { status: 409 };
      }
      return { status: 200, json: { token: 'mcp-token' } };
    });

    const a = access();
    const pendingConnect = a.onConnected();
    await a.turnOn();
    releaseConnect();
    await pendingConnect;

    expect(settings.agentAccess).toBe(true);
    expect(warnings).toEqual([]);
  });

  it.each([[403, 'passphrase or the salt'], [404, '4.0.0 or newer'], [500, 'answered 500']])('stays off when the server answers %i', async (status, told) => {
    serverAnswers(status);
    await expect(access().turnOn()).rejects.toThrow(told);
    expect(settings.agentAccess).toBe(false);
    expect(saved).toEqual([]);
  });

  it('is turned off only when the server confirms that it forgot the key', async () => {
    settings.agentAccess = true;
    serverAnswers(500);
    await expect(access().turnOff()).rejects.toThrow('500');
    expect(settings.agentAccess).toBe(true);

    serverAnswers(204);
    await access().turnOff();
    expect(sent.at(-1)).toMatchObject({ method: 'DELETE', url: 'https://sync.example.com/api/agent-access' });
    expect(settings.agentAccess).toBe(false);
  });

  it('never sends the key over a connection that can be read, nor without encryption', async () => {
    serverAnswers(200, { token: 'mcp-token' });
    for (const own of [{ serverUrl: 'ws://sync.example.com/ws' }, { serverUrl: 'ws://192.168.1.5:8443/ws' }, { serverUrl: '' }, { encryptionEnabled: false }, { encryptionSaltB64: '' }]) {
      const before = settings;
      settings = { ...settings, ...own, agentAccess: true };
      await expect(access().turnOn()).rejects.toThrow();
      await access().onConnected();
      settings = before;
    }
    await expect(access(null).turnOn()).rejects.toThrow('Restart');
    expect(sent).toEqual([]);
    expect(obstacle({ ...settings, serverUrl: 'ws://127.0.0.1:8443/ws' })).toBeNull();
  });
});

describe('the configuration for an AI agent', () => {
  it('derives the MCP address from the sync address', () => {
    expect(mcpUrl('wss://sync.example.com/ws')).toBe('https://sync.example.com/mcp');
    expect(mcpUrl('ws://127.0.0.1:8443/ws/')).toBe('http://127.0.0.1:8443/mcp');
    expect(mcpUrl('wss://example.com/notes/ws')).toBe('https://example.com/notes/mcp');
    expect(mcpUrl('wss://example.com')).toBe('https://example.com/mcp');
    expect(mcpUrl('')).toBeNull();
    expect(mcpUrl('https://example.com/ws')).toBeNull();
  });

  it('is one link with the address and the token', () => {
    const link = new URL(connectionLink('wss://example.com/notes/ws', 'a+b/c d='));
    expect(link.origin + link.pathname).toBe('https://example.com/notes/mcp');
    expect(decodeURIComponent(link.hash)).toBe('#token=a+b/c d=');
  });

  it('holds the address and the token, and nothing of the key', () => {
    expect(JSON.parse(agentConfig('wss://sync.example.com/ws', 'mcp-token'))).toEqual({
      mcpServers: { vault: { type: 'http', url: 'https://sync.example.com/mcp', headers: { Authorization: 'Bearer mcp-token' } } },
    });
  });
});
