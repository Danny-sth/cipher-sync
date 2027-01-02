import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const { createdClients, MockStompClient } = vi.hoisted(() => {
  const clients: any[] = [];
  class MockClient {
    connected = false;
    active = false;
    config: any;
    deactivate = vi.fn(async () => {
      this.active = false;
      this.connected = false;
    });
    activate = vi.fn(() => {
      this.active = true;
    });
    publish = vi.fn();
    subscribe = vi.fn((_dest: string, _cb: (m: { body: string }) => void) => ({
      unsubscribe: vi.fn(),
    }));

    onConnect: () => void;
    onDisconnect: () => void;
    onStompError: (frame: { headers: Record<string, string> }) => void;
    onWebSocketError: (event: unknown) => void;
    onWebSocketClose: () => void;

    constructor(config: any) {
      this.config = config;
      this.onConnect = config.onConnect;
      this.onDisconnect = config.onDisconnect;
      this.onStompError = config.onStompError;
      this.onWebSocketError = config.onWebSocketError;
      this.onWebSocketClose = config.onWebSocketClose;
      clients.push(this);
    }
  }
  return { createdClients: clients, MockStompClient: MockClient };
});

vi.mock('@stomp/stompjs', () => ({
  Client: MockStompClient,
}));

import { StompClient } from '../src/sync/StompClient';
import { SyncManager } from '../src/sync/SyncManager';
import CipherSyncPlugin from '../src/main';
import { DEFAULT_SETTINGS, ConnectionState } from '../src/types';
import { FakeApp } from './harness/FakeApp';
import { InMemoryServer } from './harness/InMemoryServer';
import { TestDevice } from './harness/TestDevice';

function deferred<T = void>() {
  let resolve!: (value: T | PromiseLike<T>) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

beforeEach(() => {
  createdClients.length = 0;
  vi.useFakeTimers();
});

afterEach(() => {
  vi.useRealTimers();
  delete (globalThis as any).activeDocument;
});

describe('STOMP heartbeat alignment', () => {
  it('uses a single mobile-safe default <= 20000ms across DEFAULT_SETTINGS and StompClient', async () => {
    expect(DEFAULT_SETTINGS.heartbeatIntervalMs).toBe(15000);
    expect(DEFAULT_SETTINGS.heartbeatIntervalMs).toBeLessThanOrEqual(20000);

    const stomp = new StompClient();
    const connectPromise = stomp.connect('wss://sync.example.com/ws', 'tok', '11111111-2222-4333-8444-555555555555');

    const cfg = createdClients[0].config;
    expect(cfg.heartbeatIncoming).toBe(DEFAULT_SETTINGS.heartbeatIntervalMs);
    expect(cfg.heartbeatOutgoing).toBe(DEFAULT_SETTINGS.heartbeatIntervalMs);
    expect(cfg.reconnectDelay).toBe(DEFAULT_SETTINGS.reconnectDelayMs);
    expect(cfg.connectionTimeout).toBe(20000);
    expect(cfg.discardWebsocketOnCommFailure).toBe(true);
    const cancelled = expect(connectPromise).rejects.toThrow('Disconnected');
    stomp.disconnect();
    await cancelled;
  });
});

describe('StompClient lifecycle and error recovery', () => {
  it('rejects pending requestSync calls immediately on close, disconnect, and STOMP error', async () => {
    const stomp = new StompClient({ syncTimeoutMs: 60000 });
    const connectPromise = stomp.connect('wss://sync.example.com/ws', 'tok', 'dev-1');
    const client = createdClients[0];
    client.connected = true;
    client.onConnect();
    await connectPromise;

    const pClose = stomp.requestSync(1);
    client.onWebSocketClose();
    await expect(pClose).rejects.toThrow('Connection closed');

    const pDisc = stomp.requestSync(2);
    client.onDisconnect();
    await expect(pDisc).rejects.toThrow('Disconnected');

    const pErr = stomp.requestSync(3);
    client.onStompError({ headers: { message: 'boom' } });
    await expect(pErr).rejects.toThrow('boom');

    stomp.disconnect();
  });

  it('cleans up pending request when publish throws synchronously', async () => {
    const stomp = new StompClient({ syncTimeoutMs: 60000 });
    const connectPromise = stomp.connect('wss://sync.example.com/ws', 'tok', 'dev-1');
    const client = createdClients[0];
    client.connected = true;
    client.onConnect();
    await connectPromise;

    client.publish.mockImplementationOnce(() => {
      throw new Error('socket gone');
    });
    await expect(stomp.requestSync(10)).rejects.toThrow('socket gone');
    expect((stomp as any).pendingRequests.size).toBe(0);
    stomp.disconnect();
  });

  it('cancels previous pending connect and ignores stale callbacks when reconnecting', async () => {
    const states: ConnectionState[] = [];
    const stomp = new StompClient();
    stomp.setConnectionHandler((s) => states.push(s));

    const firstPromise = stomp.connect('wss://sync.example.com/ws', 'tok', 'dev-1');
    const firstClient = createdClients[0];
    expect(stomp.isActiveFor('wss://sync.example.com/ws', 'tok', 'dev-1')).toBe(true);
    expect(stomp.isActiveFor('wss://sync.example.com/ws', 'other', 'dev-1')).toBe(false);

    const secondPromise = stomp.connect('wss://sync.example.com/ws', 'tok', 'dev-1');
    const secondClient = createdClients[1];

    await expect(firstPromise).rejects.toThrow('Reconnecting');
    expect(firstClient.deactivate).toHaveBeenCalledWith({ force: true });

    // Late events from the replaced client must be ignored.
    firstClient.connected = true;
    firstClient.onConnect();
    firstClient.onWebSocketClose();
    expect(states).not.toContain('connected');
    expect(states).not.toContain('disconnected');

    secondClient.connected = true;
    secondClient.onConnect();
    await secondPromise;
    expect(states.at(-1)).toBe('connected');
    stomp.disconnect();
  });

  it('ignores stale subscription frames from a replaced client and rejects invalid URLs', async () => {
    const stomp = new StompClient();
    await expect(stomp.connect('https://sync.example.com/ws', 'tok', 'dev-1')).rejects.toThrow('Unsupported WebSocket protocol');
    expect(createdClients).toHaveLength(0);

    const got: unknown[] = [];
    stomp.setMessageHandler((m) => got.push(m));

    const firstHandlers: Record<string, (m: { body: string }) => void> = {};
    const firstPromise = stomp.connect('wss://sync.example.com/ws', 'tok', 'dev-1');
    const firstClient = createdClients[0];
    firstClient.subscribe.mockImplementation((dest: string, cb: (m: { body: string }) => void) => {
      firstHandlers[dest] = cb;
      return { unsubscribe: vi.fn() };
    });
    firstClient.connected = true;
    firstClient.onConnect();
    await firstPromise;

    const secondPromise = stomp.connect('wss://sync.example.com/ws', 'tok', 'dev-2');
    const secondClient = createdClients[1];
    secondClient.connected = true;
    secondClient.onConnect();
    await secondPromise;

    // A late broadcast on the dying socket must not leak into the new session.
    firstHandlers['/topic/sync']({
      body: JSON.stringify({ type: 'file_changed', path: 'a.md', hash: 'h', mtime: 1, size: 1, seq: 1, deviceId: 'dev-1' }),
    });
    expect(got).toHaveLength(0);
    stomp.disconnect();
  });

  it('does not throw if unsubscribe fails during disconnect', async () => {
    const stomp = new StompClient();
    const connectPromise = stomp.connect('wss://sync.example.com/ws', 'tok', 'dev-1');
    const client = createdClients[0];
    client.subscribe.mockImplementation(() => ({
      unsubscribe: () => {
        throw new Error('already closed');
      },
    }));
    client.connected = true;
    client.onConnect();
    await connectPromise;

    expect(() => stomp.disconnect()).not.toThrow();
    expect(client.deactivate).toHaveBeenCalledTimes(1);
  });

  it('transitions out of connecting when connect() times out', async () => {
    const states: ConnectionState[] = [];
    const stomp = new StompClient({ connectTimeoutMs: 5000 });
    stomp.setConnectionHandler((s) => states.push(s));

    const connectPromise = stomp.connect('wss://sync.example.com/ws', 'tok', 'dev-1');
    const assertion = expect(connectPromise).rejects.toThrow('Connect timeout after 5000ms');
    await vi.advanceTimersByTimeAsync(5000);
    await assertion;

    expect(states).toEqual(['connecting', 'disconnected']);
    stomp.disconnect();
  });
});

describe('CipherSyncPlugin visibilitychange and timer management', () => {
  it('coalesces visibilitychange timers without registerInterval and clears timers on hide, disconnect, and onunload', async () => {
    const app = new FakeApp() as any;
    app.vault.on = vi.fn(() => ({}));
    app.secretStorage = {
      getSecret: (id: string) => (id === 'cipher-sync-token' ? 'tok' : null),
      setSecret: vi.fn(),
    };
    const domHandlers: Record<string, Array<() => void>> = {};
    const doc = {
      visibilityState: 'visible',
      addEventListener: vi.fn((type: string, cb: () => void) => {
        (domHandlers[type] ??= []).push(cb);
      }),
      removeEventListener: vi.fn(),
    };
    (globalThis as any).activeDocument = doc;

    const plugin = new CipherSyncPlugin(app, {} as any);
    const registeredIntervals: number[] = [];
    plugin.registerInterval = vi.fn((id: number) => {
      registeredIntervals.push(id);
      return id;
    });
    plugin.registerDomEvent = vi.fn((target: any, type: string, cb: () => void) => {
      target.addEventListener(type, cb);
    });
    plugin.loadData = vi.fn(async () => ({
      deviceId: '11111111-2222-4333-8444-555555555555',
      serverUrl: 'wss://sync.example.com/ws',
      autoConnect: true,
      encryptionEnabled: false,
    }));
    plugin.saveData = vi.fn(async () => {});

    // Stub SyncManager init so onload does not touch IndexedDB.
    vi.spyOn(SyncManager.prototype, 'init').mockResolvedValue(undefined);
    await plugin.onload();

    // Only the genuine 30s reconnect setInterval may be passed to registerInterval.
    expect(registeredIntervals).toHaveLength(1);

    const catchUpSpy = vi.spyOn(plugin.syncManager!, 'catchUpOnResume').mockResolvedValue(undefined);
    const isConnectedSpy = vi.spyOn(plugin.syncManager!, 'isConnected').mockReturnValue(true);

    // Burst of visible events must coalesce into ONE timer and never call registerInterval.
    const fireVisibility = () => domHandlers['visibilitychange'].forEach((cb) => cb());
    fireVisibility();
    fireVisibility();
    fireVisibility();
    expect(registeredIntervals).toHaveLength(1);

    await vi.advanceTimersByTimeAsync(500);
    expect(catchUpSpy).toHaveBeenCalledTimes(1);

    // Switching back to hidden cancels the pending wake-up timer.
    fireVisibility();
    doc.visibilityState = 'hidden';
    fireVisibility();
    await vi.advanceTimersByTimeAsync(1000);
    expect(catchUpSpy).toHaveBeenCalledTimes(1);

    // disconnect() cancels pending visibility and auto-connect timers.
    doc.visibilityState = 'visible';
    isConnectedSpy.mockReturnValue(false);
    const connectSpy = vi.spyOn(plugin, 'connect').mockResolvedValue(undefined);
    fireVisibility();
    plugin.disconnect();
    await vi.advanceTimersByTimeAsync(5000);
    expect(connectSpy).not.toHaveBeenCalled();

    // onunload() cancels any pending visibility timer and destroys SyncManager.
    const destroySpy = vi.spyOn(plugin.syncManager!, 'destroy');
    fireVisibility();
    plugin.onunload();
    await vi.advanceTimersByTimeAsync(5000);
    expect(connectSpy).not.toHaveBeenCalled();
    expect(destroySpy).toHaveBeenCalledTimes(1);
  });
});

describe('SyncManager mobile reconnect, catch-up, and pending queue', () => {
  it('skips teardown on auto connect(false) when stompClient is already active for the same credentials', async () => {
    const server = new InMemoryServer();
    const dev = new TestDevice(server, '11111111-2222-4333-8444-555555555555');
    await dev.start();

    const connectSpy = vi.spyOn(dev.stomp, 'connect');
    const activeSpy = vi.spyOn(dev.stomp, 'isActiveFor').mockReturnValue(true);

    await dev.sm.connect(false);
    expect(activeSpy).toHaveBeenCalled();
    expect(connectSpy).not.toHaveBeenCalled();

    await dev.sm.connect(true);
    expect(connectSpy).toHaveBeenCalledTimes(1);
    dev.stop();
  });

  it('emits onConnectionChange once per transition including connected -> error -> disconnected', async () => {
    const server = new InMemoryServer();
    const dev = new TestDevice(server, '11111111-2222-4333-8444-555555555555');
    await dev.start();

    const events: boolean[] = [];
    dev.sm.onConnectionChange = (connected) => events.push(connected);
    const smAny = dev.sm as any;

    smAny.handleConnectionChange('connected');
    smAny.handleConnectionChange('connected');
    smAny.handleConnectionChange('error');
    smAny.handleConnectionChange('disconnected');
    smAny.handleConnectionChange('connected');

    expect(events).toEqual([true, false, true]);
    dev.stop();
  });

  it('queues catch-up if reconnect arrives mid-sync and runs it once the in-flight pass ends', async () => {
    const server = new InMemoryServer();
    const dev = new TestDevice(server, '11111111-2222-4333-8444-555555555555');
    await dev.start();
    dev.stomp.goOnline();

    const firstSync = deferred<any>();
    const firstSyncStarted = deferred<void>();
    const secondSyncStarted = deferred<void>();
    let syncCalls = 0;
    vi.spyOn(dev.stomp, 'requestSync').mockImplementation(() => {
      syncCalls++;
      if (syncCalls === 1) {
        firstSyncStarted.resolve();
        return firstSync.promise;
      }
      secondSyncStarted.resolve();
      return Promise.resolve({ type: 'sync_response', currentSeq: 0, files: [], tombstones: [] });
    });

    const p1 = dev.sm.requestIncrementalSync();
    await firstSyncStarted.promise;
    expect(syncCalls).toBe(1);

    const smAny = dev.sm as any;
    smAny.handleConnectionChange('error');
    smAny.handleConnectionChange('connected');

    firstSync.resolve({ type: 'sync_response', currentSeq: 0, files: [], tombstones: [] });
    await p1;
    await secondSyncStarted.promise;

    expect(syncCalls).toBe(2);
    dev.stop();
  });

  it('respects catchUpOnResume cooldown after reconnect and syncs after it expires', async () => {
    const server = new InMemoryServer();
    const dev = new TestDevice(server, '11111111-2222-4333-8444-555555555555');
    await dev.start();
    dev.stomp.goOnline();

    const syncSpy = vi.spyOn(dev.sm, 'requestIncrementalSync').mockResolvedValue(undefined);
    const pendingSpy = vi.spyOn(dev.sm as any, 'processPendingOperations').mockResolvedValue(undefined);
    (dev.sm as any).handleConnectionChange('connected');
    expect(syncSpy).toHaveBeenCalledTimes(1);

    await dev.sm.catchUpOnResume(1500);
    expect(syncSpy).toHaveBeenCalledTimes(1);

    await vi.advanceTimersByTimeAsync(1600);
    await dev.sm.catchUpOnResume(1500);
    expect(syncSpy).toHaveBeenCalledTimes(2);
    expect(pendingSpy).toHaveBeenCalled();
    dev.stop();
  });

  it('aborts connect() if disconnect() runs during async initCipher', async () => {
    const server = new InMemoryServer();
    const dev = new TestDevice(server, '11111111-2222-4333-8444-555555555555');
    await dev.start();

    const gate = deferred<void>();
    const smAny = dev.sm as any;
    smAny.cipherConfig = 'stale';
    vi.spyOn(smAny, 'initCipher').mockReturnValue(gate.promise);
    const connectSpy = vi.spyOn(dev.stomp, 'connect');

    const connectPromise = dev.sm.connect(true);
    dev.sm.disconnect();
    gate.resolve();
    await connectPromise;

    expect(connectSpy).not.toHaveBeenCalled();
    dev.stop();
  });

  it('keeps a pending upload queued when remoteWrites holds that path', async () => {
    const server = new InMemoryServer();
    const dev = new TestDevice(server, '11111111-2222-4333-8444-555555555555');
    await dev.start();
    dev.stomp.goOnline();

    dev.local.pending.set('upload:a.md', {
      id: 'upload:a.md',
      type: 'upload',
      path: 'a.md',
      timestamp: 1,
      retries: 0,
    });

    const smAny = dev.sm as any;
    smAny.beginRemote('a.md');
    await smAny.processPendingOperations();
    smAny.endRemote('a.md');

    expect(dev.local.pending.has('upload:a.md')).toBe(true);
    dev.stop();
  });

  it('coalesces concurrent processPendingOperations and does not burn retries after disconnect', async () => {
    const server = new InMemoryServer();
    const dev = new TestDevice(server, '11111111-2222-4333-8444-555555555555');
    await dev.start();
    await dev.writeLocal('a.md', 'alpha');
    dev.stomp.goOnline();

    dev.local.pending.set('upload:a.md', {
      id: 'upload:a.md',
      type: 'upload',
      path: 'a.md',
      timestamp: 1,
      retries: 0,
    });

    const gate = deferred<number>();
    const smAny = dev.sm as any;
    const uploadSpy = vi.spyOn(smAny.apiClient, 'upload').mockImplementation(async () => {
      await gate.promise;
      throw new Error('offline');
    });

    const p1 = smAny.processPendingOperations();
    const p2 = smAny.processPendingOperations();
    await Promise.resolve();
    await Promise.resolve();
    await Promise.resolve();

    // Simulate losing connection while upload is in flight.
    dev.stomp.disconnect();
    gate.resolve(0);
    await Promise.all([p1, p2]);

    expect(uploadSpy).toHaveBeenCalledTimes(1);
    expect(dev.local.pending.get('upload:a.md')?.retries).toBe(0);
    dev.stop();
  });
});
