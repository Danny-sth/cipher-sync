import { describe, expect, it } from 'vitest';
import { agentConfig, mcpUrl, missingForAgent } from '../src/agentConfig';
import { loadConfig } from '../local-mcp/config.mjs';

const settings = {
  serverUrl: 'wss://sync.example.com/ws',
  encryptionEnabled: true,
  encryptionPassphrase: 'a "quoted" pass\\phrase',
  encryptionSaltB64: 'c2FsdA==',
};

describe('the configuration for an AI agent', () => {
  it('derives the MCP address from the sync address', () => {
    expect(mcpUrl('wss://sync.example.com/ws')).toBe('https://sync.example.com/mcp');
    expect(mcpUrl('ws://127.0.0.1:8443/ws/')).toBe('http://127.0.0.1:8443/mcp');
    expect(mcpUrl('wss://example.com/notes/ws')).toBe('https://example.com/notes/mcp');
    expect(mcpUrl('wss://example.com')).toBe('https://example.com/mcp');
    expect(mcpUrl('')).toBeNull();
    expect(mcpUrl('https://example.com/ws')).toBeNull();
  });

  it('is what the bridge reads its settings from', () => {
    const { command, env } = JSON.parse(agentConfig(settings, 'mcp-token')).mcpServers.vault;
    expect(command).toBe('cipher-sync-mcp');
    expect(loadConfig(env, '/nonexistent')).toMatchObject({
      url: 'https://sync.example.com/mcp',
      token: 'mcp-token',
      passphrase: settings.encryptionPassphrase,
      salt: settings.encryptionSaltB64,
    });
  });

  it('is not offered until the server and the key are set', () => {
    expect(missingForAgent(settings)).toBeNull();
    expect(missingForAgent({ ...settings, serverUrl: '' })).toMatch(/server URL/);
    expect(missingForAgent({ ...settings, encryptionEnabled: false })).toMatch(/encryption/);
    expect(missingForAgent({ ...settings, encryptionSaltB64: '' })).toMatch(/salt/);
  });
});
