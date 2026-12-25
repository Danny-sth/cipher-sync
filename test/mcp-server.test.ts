/**
 * The bridge as an agent sees it: started as a program, spoken to over stdio. No sync server is
 * needed, the bridge connects to it on the first call.
 */
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';

interface Tool {
  name: string;
  title?: string;
  description?: string;
  annotations?: { readOnlyHint?: boolean; destructiveHint?: boolean };
  inputSchema: { properties: Record<string, { description?: string }> };
}

const home = mkdtempSync(join(tmpdir(), 'cipher-sync-mcp-home-'));
const bridge = spawn(process.execPath, ['local-mcp/index.mjs'], {
  env: {
    PATH: process.env.PATH, HOME: home, VAULT_STATE_DIR: home,
    VAULT_MCP_URL: 'http://127.0.0.1:9/mcp', VAULT_MCP_TOKEN: 't', VAULT_PASSPHRASE: 'p', VAULT_SALT_B64: 'c2FsdA==',
  },
  stdio: ['pipe', 'pipe', 'inherit'],
});
const waiting = new Map<number, (result: unknown) => void>();
createInterface({ input: bridge.stdout }).on('line', (line) => {
  const message = JSON.parse(line) as { id: number; result: unknown };
  waiting.get(message.id)?.(message.result);
});
let last = 0;
function send(message: object) { bridge.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...message }) + '\n'); }
function request<T>(method: string, params: object): Promise<T> {
  const id = ++last;
  return new Promise((resolve) => { waiting.set(id, resolve); send({ id, method, params }); });
}

describe('the bridge as an MCP server', () => {
  let instructions = '';
  let tools: Tool[] = [];

  beforeAll(async () => {
    const hello = await request<{ instructions: string }>('initialize', {
      protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'test', version: '1' },
    });
    instructions = hello.instructions;
    send({ method: 'notifications/initialized' });
    tools = (await request<{ tools: Tool[] }>('tools/list', {})).tools;
  }, 20_000);
  afterAll(() => { bridge.kill(); });

  it('tells the agent how to use the vault', () => {
    expect(instructions).toContain('vault_edit');
  });

  it('describes every tool and every argument', () => {
    expect(tools).toHaveLength(10);
    for (const tool of tools) {
      expect(tool.title, tool.name).toBeTruthy();
      expect(tool.description, tool.name).toBeTruthy();
      for (const [name, argument] of Object.entries(tool.inputSchema.properties)) {
        expect(argument.description, `${tool.name}.${name}`).toBeTruthy();
      }
    }
  });

  it('marks what only reads and what can lose text', () => {
    const named = (match: (t: Tool) => boolean | undefined) => tools.filter(match).map((t) => t.name).sort();
    expect(named((t) => t.annotations?.readOnlyHint)).toEqual(['vault_list', 'vault_read', 'vault_read_file', 'vault_search']);
    expect(named((t) => t.annotations?.destructiveHint)).toEqual(['vault_delete', 'vault_edit', 'vault_write', 'vault_write_file']);
  });

  it('answers a server it cannot reach with an error the agent can read', async () => {
    const answer = await request<{ isError?: boolean; content: { text: string }[] }>('tools/call', { name: 'vault_list', arguments: {} });
    expect(answer.isError).toBe(true);
    expect(answer.content[0].text).toBeTruthy();
  }, 20_000);
});
