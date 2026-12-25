/**
 * The MCP bridge (local-mcp/) against a server that keeps blobs in memory and answers like
 * VaultMcpTools: get_blob, put_blob (with "stale version N"), list_blobs, delete_blob.
 * The server here is also the adversary: tests reach into its storage to do what a taken-over
 * server could do.
 */
import { createHash } from 'node:crypto';
import { mkdtempSync, readFileSync, writeFileSync, chmodSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { beforeEach, describe, expect, it } from 'vitest';
import { createVault, RefusedVersion } from '../local-mcp/vault.mjs';
import { ConfigError, loadConfig, openVersions } from '../local-mcp/config.mjs';
import { deriveKey, encryptPath, deletionProof, versionMac } from '../local-mcp/vault-crypto.mjs';

interface Stored { blob: Buffer; version?: number; versionMac?: string; mtime: number }
interface Vault {
  read(path: string): Promise<Buffer>;
  write(path: string, bytes: Buffer): Promise<string>;
  append(path: string, bytes: Buffer): Promise<{ path: string; size: number }>;
  edit(path: string, oldString: string, newString: string, replaceAll?: boolean): Promise<{ replaced: number }>;
  remove(path: string): Promise<string>;
  move(from: string, to: string): Promise<{ from: string; to: string }>;
  list(prefix?: string, since?: number): Promise<string[]>;
  folders(prefix?: string): Promise<{ folder: string; notes: number; other: number }[]>;
  search(query: string, prefix?: string): Promise<string[]>;
  probe(): Promise<{ total: number; opened: number }>;
}
type Versions = Map<string, { version: number; hash: string }>;

const key: Buffer = deriveKey('correct horse battery staple', Buffer.from('c2FsdHNhbHRzYWx0c2FsdA==', 'base64'));
const sha256 = (b: Buffer) => createHash('sha256').update(b).digest('hex');
const utf8 = (s: string) => Buffer.from(s, 'utf8');

class BlobServer {
  files = new Map<string, Stored>();
  deletions: { path: string; proof?: string; hash?: string }[] = [];
  puts = 0;
  private clock = 1;

  call = async (name: string, args: Record<string, unknown>): Promise<Record<string, unknown>> => {
    const path = args.path as string;
    switch (name) {
      case 'get_blob': {
        const f = this.files.get(path);
        if (!f) return { success: false, path, error: 'Blob not found: ' + path };
        return { success: true, path, blobBase64: f.blob.toString('base64'), version: f.version ?? null, versionMac: f.versionMac ?? null };
      }
      case 'put_blob': {
        this.puts++;
        const current = this.files.get(path);
        const version = args.version as number;
        if (current?.version && version <= current.version) return { success: false, path, error: `stale version ${current.version}` };
        this.files.set(path, { blob: Buffer.from(args.blobBase64 as string, 'base64'), version, versionMac: args.versionMac as string, mtime: this.clock++ });
        return { success: true, path };
      }
      case 'list_blobs':
        return { success: true, blobs: [...this.files].map(([p, f]) => ({ path: p, mtime: f.mtime })) };
      case 'delete_blob':
        this.files.delete(path);
        this.deletions.push({ path, proof: args.proof as string, hash: args.hash as string });
        return { success: true, path };
      default:
        throw new Error('unknown tool ' + name);
    }
  };
}

let server: BlobServer;
let versions: Versions;
let vault: Vault;

beforeEach(() => {
  server = new BlobServer();
  versions = new Map();
  vault = createVault({ key, call: server.call, versions });
});

describe('мост MCP: заметки', () => {
  it('записанное читается обратно, а на сервере лежит только шифр под шифрованным именем', async () => {
    await vault.write('Projects/Roadmap.md', utf8('ship it'));

    expect((await vault.read('Projects/Roadmap.md')).toString()).toBe('ship it');
    const [[path, stored]] = [...server.files];
    expect(path).toBe(encryptPath(key, 'Projects/Roadmap.md'));
    expect(path).not.toContain('Roadmap');
    expect(stored.blob.includes(utf8('ship it'))).toBe(false);
  });

  it('запись несёт штамп версии, подписанный ключом волта', async () => {
    await vault.write('note.md', utf8('v1'));

    const [[path, stored]] = [...server.files];
    expect(stored.versionMac).toBe(versionMac(key, path, sha256(stored.blob), stored.version));
  });

  it('когда другой писатель уже поднял версию, штамп ставится выше неё', async () => {
    await vault.write('note.md', utf8('v1'));
    const path = encryptPath(key, 'note.md');
    const ahead = Date.now() + 3_600_000; // устройство с часами впереди
    const blob = server.files.get(path)!.blob;
    server.files.set(path, { blob, version: ahead, versionMac: versionMac(key, path, sha256(blob), ahead), mtime: 5 });

    await vault.write('note.md', utf8('v2'));

    expect(server.files.get(path)!.version).toBe(ahead + 1);
    expect((await vault.read('note.md')).toString()).toBe('v2');
  });

  it('правка меняет только найденный фрагмент и не читает замену как шаблон', async () => {
    await vault.write('note.md', utf8('alpha beta gamma'));

    await vault.edit('note.md', 'beta', '$`');

    expect((await vault.read('note.md')).toString()).toBe('alpha $` gamma');
  });

  it('правка неуникального фрагмента отвергается, пока не сказано заменить все', async () => {
    await vault.write('note.md', utf8('a b a'));

    await expect(vault.edit('note.md', 'a', 'c')).rejects.toThrow('not unique (2 matches)');
    expect((await vault.edit('note.md', 'a', 'c', true)).replaced).toBe(2);
    expect((await vault.read('note.md')).toString()).toBe('c b c');
  });

  it('дописывание создаёт заметку, если её нет, и дописывает, если есть', async () => {
    await vault.append('log.md', utf8('one\n'));
    await vault.append('log.md', utf8('two\n'));

    expect((await vault.read('log.md')).toString()).toBe('one\ntwo\n');
  });

  it('удаление подписано ключом волта над тем содержимым, которое удаляется', async () => {
    await vault.write('note.md', utf8('bye'));
    const path = encryptPath(key, 'note.md');
    const hash = sha256(server.files.get(path)!.blob);

    await vault.remove('note.md');

    expect(server.deletions).toEqual([{ path, proof: deletionProof(key, path, hash), hash }]);
    await expect(vault.read('note.md')).rejects.toThrow('not found: note.md');
  });

  it('перенос меняет путь, а содержимое остаётся; старый путь удалён с подписью', async () => {
    const bytes = Buffer.from([0, 255, 10, 200]);
    await vault.write('Inbox/scan.pdf', bytes);
    const old = encryptPath(key, 'Inbox/scan.pdf');
    const hash = sha256(server.files.get(old)!.blob);

    expect(await vault.move('Inbox/scan.pdf', 'Работа/Скан 1.pdf')).toEqual({ from: 'Inbox/scan.pdf', to: 'Работа/Скан 1.pdf' });

    expect(await vault.list()).toEqual(['Работа/Скан 1.pdf']);
    expect(await vault.read('Работа/Скан 1.pdf')).toEqual(bytes);
    expect(server.deletions).toEqual([{ path: old, proof: deletionProof(key, old, hash), hash }]);
  });

  it('перенос туда и обратно: удалённый путь снова принимает заметку', async () => {
    await vault.write('a.md', utf8('text'));
    await vault.move('a.md', 'b.md');
    await vault.move('b.md', 'a.md');

    expect((await vault.read('a.md')).toString()).toBe('text');
    expect(await vault.list()).toEqual(['a.md']);
  });

  it('перенос, который испортил бы чужое, не делает ничего', async () => {
    await vault.write('a.md', utf8('a'));
    await vault.write('b.md', utf8('b'));

    await expect(vault.move('a.md', 'b.md')).rejects.toThrow('already is a file at b.md');
    await expect(vault.move('a.md', 'A.md')).rejects.toThrow('upper and lower case');
    await expect(vault.move('a.md', 'a.md')).rejects.toThrow('the same path');
    await expect(vault.move('a.md', 'Projects/')).rejects.toThrow('the whole new path');
    await expect(vault.move('no.md', 'c.md')).rejects.toThrow('not found: no.md');
    await expect(vault.move('a.md', '.obsidian/a.md')).rejects.toThrow('read-only');
    await expect(vault.move('.obsidian/app.json', 'c.json')).rejects.toThrow('read-only');

    expect(await vault.list()).toEqual(['a.md', 'b.md']);
    expect((await vault.read('b.md')).toString()).toBe('b');
    expect(server.deletions).toEqual([]);
  });

  it('заметка, которую во время переноса правят или не удаётся удалить, не теряется', async () => {
    await vault.write('a.md', utf8('before'));
    const other = createVault({ key, call: server.call, versions: new Map(versions) }) as Vault;
    let meddle = true;
    vault = createVault({ key, versions, call: async (name: string, args: Record<string, unknown>) => {
      const r = await server.call(name, args);
      if (name === 'put_blob' && meddle) { meddle = false; await other.write('a.md', utf8('after')); }
      return r;
    } });
    await expect(vault.move('a.md', 'b.md')).rejects.toThrow('was changed or deleted by another device');
    expect((await vault.read('a.md')).toString()).toBe('after');
    expect((await vault.read('b.md')).toString()).toBe('before');

    vault = createVault({ key, versions, call: async (name: string, args: Record<string, unknown>) =>
      name === 'delete_blob' ? { success: false, error: 'disk' } : server.call(name, args) });
    await expect(vault.move('a.md', 'c.md')).rejects.toThrow('c.md was written, but a.md is still there');
    expect((await vault.read('a.md')).toString()).toBe('after');
  });

  it('список отдаёт настоящие пути по префиксу, а с since — только изменённые, новые первыми', async () => {
    await vault.write('Daily/1.md', utf8('a'));
    await vault.write('Daily/2.md', utf8('b'));
    await vault.write('Work/3.md', utf8('c'));

    expect(await vault.list('Daily/')).toEqual(['Daily/1.md', 'Daily/2.md']);
    expect(await vault.list('', 1)).toEqual(['Work/3.md', 'Daily/2.md']);
  });

  it('обзор считает заметки в каждой папке вместе с вложенными', async () => {
    for (const path of ['Корень.md', 'Работа/1.md', 'Работа/БФ/2.md', 'Работа/БФ/схема.png']) await vault.write(path, utf8('a'));

    expect(await vault.folders()).toEqual([
      { folder: '/', notes: 3, other: 1 },
      { folder: 'Работа/', notes: 2, other: 1 },
      { folder: 'Работа/БФ/', notes: 1, other: 1 },
    ]);
    expect(await vault.folders('Работа/БФ/')).toContainEqual({ folder: 'Работа/БФ/', notes: 1, other: 1 });
    expect(await vault.folders('Нет/')).toEqual([]);
  });

  it('поиск находит по словам без учёта регистра, диакритики и письменности', async () => {
    await vault.write('People/Author.md', utf8('Now lives in São Paulo.\nLikes tea.'));
    await vault.write('Other.md', utf8('nothing here'));
    await vault.write('Города.md', utf8('Москва и Казань'));

    expect(await vault.search('where does he live: sao paulo')).toEqual(['People/Author.md: Now lives in São Paulo.']);
    expect(await vault.search('moskva')).toEqual(['Города.md: Москва и Казань']);
  });

  it('поиск находит номер версии, дату и слово из двух букв', async () => {
    await vault.write('Log.md', utf8('released 3.7.4 on 10.10.2026'));
    await vault.write('Other.md', utf8('chapter 3, page 7, line 4'));
    await vault.write('Работа.md', utf8('проект БФ'));
    expect(await vault.search('3.7.4')).toEqual(['Log.md: released 3.7.4 on 10.10.2026']);
    expect(await vault.search('10.10.2026')).toEqual(['Log.md: released 3.7.4 on 10.10.2026']);
    expect(await vault.search('БФ')).toEqual(['Работа.md: проект БФ']);
    await expect(vault.search(' ?! ')).rejects.toThrow('no word');
  });

  it('в папку настроек Obsidian мост не пишет и из неё не удаляет', async () => {
    await expect(vault.write('.obsidian/plugins/x/main.js', utf8('evil'))).rejects.toThrow('read-only through this bridge');
    await expect(vault.remove('.obsidian/app.json')).rejects.toThrow('read-only through this bridge');
    expect(server.puts).toBe(0);
  });

  it('путь наружу из волта отвергается, а имя с двумя точками внутри — нет', async () => {
    await expect(vault.read('../etc/passwd')).rejects.toThrow('invalid vault path');
    await expect(vault.read('/etc/passwd')).rejects.toThrow('invalid vault path');
    await vault.write('Notes/wait... what.md', utf8('ok'));
    expect((await vault.read('Notes/wait... what.md')).toString()).toBe('ok');
  });

  it('проверка ключа считает, сколько имён сервера он открывает', async () => {
    await vault.write('a.md', utf8('a'));
    await vault.write('b.md', utf8('b'));
    const stranger = createVault({ key: deriveKey('another passphrase', Buffer.from('c2FsdA==', 'base64')), call: server.call, versions: new Map() });

    expect(await vault.probe()).toEqual({ total: 2, opened: 2 });
    expect(await stranger.probe()).toEqual({ total: 2, opened: 0 });
  });
});

describe('мост MCP: сервер не может подсунуть старое или чужое', () => {
  it('старая версия заметки, выданная за текущую, отвергается', async () => {
    await vault.write('note.md', utf8('v1'));
    const path = encryptPath(key, 'note.md');
    const old = { ...server.files.get(path)! };
    await vault.write('note.md', utf8('v2'));

    server.files.set(path, old); // сервер откатывает заметку

    await expect(vault.read('note.md')).rejects.toThrow(RefusedVersion);
    await expect(vault.read('note.md')).rejects.toThrow('a rollback');
  });

  it('правка поверх отката не делается: старое содержимое не становится новой версией', async () => {
    await vault.write('note.md', utf8('v1'));
    const path = encryptPath(key, 'note.md');
    const old = { ...server.files.get(path)! };
    await vault.write('note.md', utf8('v2'));
    server.files.set(path, old);
    const puts = server.puts;

    await expect(vault.append('note.md', utf8('more'))).rejects.toThrow(RefusedVersion);
    expect(server.puts).toBe(puts);
  });

  it('содержимое с чужим штампом отвергается', async () => {
    await vault.write('note.md', utf8('v1'));
    const path = encryptPath(key, 'note.md');
    const stored = server.files.get(path)!;
    server.files.set(path, { ...stored, version: stored.version! + 10 }); // версия поднята, подпись прежняя

    await expect(vault.read('note.md')).rejects.toThrow('not made with the vault key');
  });

  it('содержимое без штампа отвергается там, где штамп уже был', async () => {
    await vault.write('note.md', utf8('v1'));
    const path = encryptPath(key, 'note.md');
    server.files.set(path, { blob: server.files.get(path)!.blob, mtime: 9 });

    await expect(vault.read('note.md')).rejects.toThrow('without a version stamp');
  });

  it('заметка, записанная до появления штампов, читается', async () => {
    await vault.write('old.md', utf8('legacy'));
    const path = encryptPath(key, 'old.md');
    server.files.set(path, { blob: server.files.get(path)!.blob, mtime: 9 });
    const fresh = createVault({ key, call: server.call, versions: new Map() });

    expect((await fresh.read('old.md')).toString()).toBe('legacy');
  });

  it('поиск пропускает отвергнутую заметку и говорит об этом', async () => {
    await vault.write('note.md', utf8('first version'));
    const path = encryptPath(key, 'note.md');
    const old = { ...server.files.get(path)! };
    await vault.write('note.md', utf8('second version'));
    server.files.set(path, old);

    expect(await vault.search('version')).toEqual(['(1 note(s) left out: the server returned a version this bridge refuses, e.g. note.md)']);
  });

  it('память о версиях переживает перезапуск моста и общая для нескольких мостов', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'cipher-sync-mcp-'));
    const first = createVault({ key, call: server.call, versions: openVersions(dir, 'https://example.test/mcp') });
    const second = createVault({ key, call: server.call, versions: openVersions(dir, 'https://example.test/mcp') });
    await first.write('a.md', utf8('a1'));
    const pathA = encryptPath(key, 'a.md');
    const oldA = { ...server.files.get(pathA)! };
    await second.write('b.md', utf8('b1')); // второй мост пишет в тот же файл памяти
    await first.write('a.md', utf8('a2'));
    server.files.set(pathA, oldA);

    const restarted = createVault({ key, call: server.call, versions: openVersions(dir, 'https://example.test/mcp') });

    await expect(restarted.read('a.md')).rejects.toThrow(RefusedVersion);
    expect((await restarted.read('b.md')).toString()).toBe('b1');
    // Другой сервер — другая память: там эта заметка ещё не встречалась.
    const elsewhere = createVault({ key, call: server.call, versions: openVersions(dir, 'https://other.test/mcp') });
    expect((await elsewhere.read('a.md')).toString()).toBe('a1');
  });
});

describe('мост MCP: пакет', () => {
  it('версия пакета моста равна версии плагина: они выпускаются вместе', () => {
    const read = (file: string) => JSON.parse(readFileSync(join(__dirname, '..', file), 'utf8')) as { version: string };

    expect(read('local-mcp/package.json').version).toBe(read('manifest.json').version);
  });
});

describe('мост MCP: настройка', () => {
  const full = { VAULT_MCP_URL: 'https://vault.example/mcp', VAULT_MCP_TOKEN: 't', VAULT_PASSPHRASE: 'p', VAULT_SALT_B64: 'c2FsdA==' };
  const emptyHome = () => mkdtempSync(join(tmpdir(), 'cipher-sync-home-'));

  it('всё берётся из переменных окружения', () => {
    const config = loadConfig(full, emptyHome());

    expect(config).toMatchObject({ url: 'https://vault.example/mcp', token: 't', passphrase: 'p', salt: 'c2FsdA==', edgeToken: null });
  });

  it('чего не хватает — названо поимённо', () => {
    expect(() => loadConfig({ VAULT_MCP_URL: 'https://vault.example/mcp' }, emptyHome())).toThrow(ConfigError);
    expect(() => loadConfig({ VAULT_MCP_URL: 'https://vault.example/mcp' }, emptyHome())).toThrow(/VAULT_MCP_TOKEN[\s\S]*VAULT_PASSPHRASE and VAULT_SALT_B64[\s\S]*cipher-sync#getting-started/);
  });

  it('настройки читаются из файлов папки настроек', () => {
    const dir = emptyHome();
    writeFileSync(join(dir, 'mcp-url'), 'https://vault.example/mcp\n', { mode: 0o600 });
    writeFileSync(join(dir, 'mcp-token'), 'file-token\n', { mode: 0o600 });
    writeFileSync(join(dir, 'key.txt'), 'VAULT_PASSPHRASE=from file\nVAULT_SALT_B64=c2FsdA==\n', { mode: 0o600 });

    expect(loadConfig({ VAULT_CONFIG_DIR: dir }, emptyHome())).toMatchObject({ url: 'https://vault.example/mcp', token: 'file-token', passphrase: 'from file', salt: 'c2FsdA==' });
  });

  it('ключ подключения читается из файла, а значения из окружения важнее него', () => {
    const dir = emptyHome();
    const key = 'cipher-sync-1.' + Buffer.from(JSON.stringify({ url: 'https://key.example/mcp', token: 'k', passphrase: 'kp', salt: 'c2FsdA==' })).toString('base64url');
    writeFileSync(join(dir, 'connection'), key + '\n', { mode: 0o600 });

    expect(loadConfig({ VAULT_CONFIG_DIR: dir }, emptyHome())).toMatchObject({ url: 'https://key.example/mcp', token: 'k', passphrase: 'kp' });
    expect(loadConfig({ ...full, VAULT_CONFIG_DIR: dir }, emptyHome())).toMatchObject({ url: 'https://vault.example/mcp', token: 't', passphrase: 'p' });
  });

  it.skipIf(process.platform === 'win32')('файл с ключом, открытый другим пользователям, не принимается', () => {
    const dir = emptyHome();
    const file = join(dir, 'key.txt');
    writeFileSync(file, 'VAULT_PASSPHRASE=p\nVAULT_SALT_B64=c2FsdA==\n');
    chmodSync(file, 0o644);

    expect(() => loadConfig({ VAULT_CONFIG_DIR: dir, VAULT_MCP_URL: 'https://vault.example/mcp', VAULT_MCP_TOKEN: 't' }, emptyHome())).toThrow('chmod 600');
  });

  it('адрес, который не адрес, отвергается', () => {
    expect(() => loadConfig({ ...full, VAULT_MCP_URL: 'vault.example' }, emptyHome())).toThrow('is not an address');
  });
});
