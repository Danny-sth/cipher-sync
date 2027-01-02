import { Client, IMessage, StompSubscription } from '@stomp/stompjs';
import {
  DEFAULT_SETTINGS,
  ServerMessage,
  SyncResponse,
  ConnectionState
} from '../types';

export type MessageHandler = (message: ServerMessage) => void;
export type ConnectionHandler = (state: ConnectionState) => void;

interface PendingRequest {
  resolve: (response: SyncResponse) => void;
  reject: (error: Error) => void;
  timeout: number;
}

export interface StompClientOptions {
  /** Delay before stompjs auto-reconnects a dropped socket. */
  reconnectDelayMs: number;
  /** STOMP heartbeat interval, both directions. */
  heartbeatIntervalMs: number;
  /** How long requestSync waits for the server's response frame. */
  syncTimeoutMs: number;
  /** How long connect() waits before rejecting an unreachable server. */
  connectTimeoutMs: number;
}

const DEFAULT_OPTIONS: StompClientOptions = {
  reconnectDelayMs: DEFAULT_SETTINGS.reconnectDelayMs,
  heartbeatIntervalMs: DEFAULT_SETTINGS.heartbeatIntervalMs,
  syncTimeoutMs: DEFAULT_SETTINGS.syncTimeoutMs,
  connectTimeoutMs: 20000,
};

export class StompClient {
  private client: Client | null = null;
  private subscriptions: StompSubscription[] = [];
  private messageHandler: MessageHandler | null = null;
  private connectionHandler: ConnectionHandler | null = null;
  private pendingRequests: Map<string, PendingRequest> = new Map();
  private cancelPendingConnect: ((reason: string) => void) | null = null;
  private readonly options: StompClientOptions;

  private serverUrl: string = '';
  private token: string = '';
  private deviceId: string = '';

  constructor(options: Partial<StompClientOptions> = {}) {
    this.options = { ...DEFAULT_OPTIONS, ...options };
  }

  setMessageHandler(handler: MessageHandler): void {
    this.messageHandler = handler;
  }

  setConnectionHandler(handler: ConnectionHandler): void {
    this.connectionHandler = handler;
  }

  isActiveFor(serverUrl: string, token: string, deviceId: string): boolean {
    return (
      Boolean(this.client?.active) &&
      this.serverUrl === serverUrl &&
      this.token === token &&
      this.deviceId === deviceId
    );
  }

  async connect(serverUrl: string, token: string, deviceId: string): Promise<void> {
    // One live Client at a time. Without this, every connect() while the server was
    // unreachable leaked a previous Client whose reconnectDelay kept it retrying
    // forever — when the server came back, N sockets all subscribed and every
    // broadcast was processed N times.
    this.teardownClient('Reconnecting');

    try {
      const parsed = new URL(serverUrl);
      if (parsed.protocol !== 'ws:' && parsed.protocol !== 'wss:') {
        throw new Error(`Unsupported WebSocket protocol: ${parsed.protocol}`);
      }
    } catch (e) {
      return Promise.reject(e instanceof Error ? e : new Error(String(e)));
    }

    this.serverUrl = serverUrl;
    this.token = token;
    this.deviceId = deviceId;

    return new Promise((resolve, reject) => {
      this.connectionHandler?.('connecting');

      // connect() must SETTLE even when the server is down — an unsettled promise
      // left connectionState at 'connecting' forever and blocked all reconnects.
      // stompjs keeps auto-reconnecting in the background after this rejection;
      // onConnect still fires later and recovers the session.
      let settled = false;
      const connectTimer = window.setTimeout(() => {
        if (settled) return;
        settled = true;
        this.cancelPendingConnect = null;
        if (this.client === client && !client.connected) {
          this.connectionHandler?.('disconnected');
        }
        reject(new Error(`Connect timeout after ${this.options.connectTimeoutMs}ms`));
      }, this.options.connectTimeoutMs);

      this.cancelPendingConnect = (reason: string) => {
        if (settled) return;
        settled = true;
        window.clearTimeout(connectTimer);
        this.cancelPendingConnect = null;
        reject(new Error(reason));
      };

      const client = new Client({
        brokerURL: serverUrl,
        connectHeaders: {
          'X-Auth-Token': token,
          'X-Device-Id': deviceId,
        },

        webSocketFactory: () => {
          try {
            return new WebSocket(serverUrl);
          } catch (e) {
            const error = e instanceof Error ? e : new Error(String(e));
            console.error('[CipherSync] WebSocket creation failed:', error);
            if (this.client === client) {
              this.client = null;
              this.subscriptions = [];
              void client.deactivate({ force: true });
              this.connectionHandler?.('error');
              this.connectionHandler?.('disconnected');
              if (!settled) {
                settled = true;
                window.clearTimeout(connectTimer);
                this.cancelPendingConnect = null;
                reject(error);
              }
            }
            throw error;
          }
        },

        reconnectDelay: this.options.reconnectDelayMs,
        connectionTimeout: this.options.connectTimeoutMs,
        heartbeatIncoming: this.options.heartbeatIntervalMs,
        heartbeatOutgoing: this.options.heartbeatIntervalMs,
        // Drop half-open mobile sockets immediately when heartbeats stop arriving
        // instead of waiting for the OS TCP timeout.
        discardWebsocketOnCommFailure: true,

        onConnect: () => {
          if (this.client !== client) return;
          // Fires on the FIRST connect and on every silent stompjs auto-reconnect;
          // subscriptions died with the old socket, so they are re-created each time.
          this.subscriptions = [];
          this.setupSubscriptions(client, deviceId);
          this.connectionHandler?.('connected');
          if (!settled) {
            settled = true;
            window.clearTimeout(connectTimer);
            this.cancelPendingConnect = null;
            resolve();
          }
        },

        onStompError: (frame) => {
          if (this.client !== client) return;
          const message = frame.headers['message'] || 'STOMP connection error';
          console.error('[CipherSync] STOMP error:', frame.headers['message']);
          this.rejectPendingRequests(message);
          this.connectionHandler?.('error');
          if (!settled) {
            settled = true;
            window.clearTimeout(connectTimer);
            this.cancelPendingConnect = null;
            reject(new Error(message));
          }
        },

        onWebSocketError: (event) => {
          if (this.client !== client) return;
          console.error('[CipherSync] WebSocket error:', event);
          this.connectionHandler?.('error');
        },

        onDisconnect: () => {
          if (this.client !== client) return;
          this.subscriptions = [];
          this.rejectPendingRequests('Disconnected');
          this.connectionHandler?.('disconnected');
        },

        onWebSocketClose: () => {
          if (this.client !== client) return;
          this.subscriptions = [];
          this.rejectPendingRequests('Connection closed');
          this.connectionHandler?.('disconnected');
        },
      });

      this.client = client;
      client.activate();
    });
  }

  private setupSubscriptions(client: Client | null = this.client, deviceId: string = this.deviceId): void {
    if (!client || !client.connected) return;

    const broadcastSub = client.subscribe('/topic/sync', (message: IMessage) => {
      if (this.client !== client) return;
      try {
        const data = JSON.parse(message.body) as ServerMessage;

        if ('deviceId' in data && data.deviceId === deviceId) {
          return;
        }

        this.messageHandler?.(data);
      } catch (e) {
        console.error('[CipherSync] Failed to parse message:', e);
      }
    });
    this.subscriptions.push(broadcastSub);

    const syncSub = client.subscribe('/user/queue/sync', (message: IMessage) => {
      if (this.client !== client) return;
      console.debug('[CipherSync] Received sync response message');
      try {
        const data = JSON.parse(message.body) as SyncResponse;
        console.debug(`[CipherSync] Parsed: ${data.files?.length || 0} files, seq=${data.currentSeq}, requestId=${data.requestId}`);

        if (data.requestId && this.pendingRequests.has(data.requestId)) {
          const pending = this.pendingRequests.get(data.requestId)!;
          window.clearTimeout(pending.timeout);
          this.pendingRequests.delete(data.requestId);
          pending.resolve(data);
          console.debug(`[CipherSync] Resolved request ${data.requestId}`);
        } else {
          console.warn('[CipherSync] Received response with unknown requestId:', data.requestId);
        }
      } catch (e) {
        console.error('[CipherSync] Failed to parse sync response:', e);
      }
    });
    this.subscriptions.push(syncSub);

  }

  private rejectPendingRequests(reason: string): void {
    for (const [requestId, pending] of this.pendingRequests) {
      window.clearTimeout(pending.timeout);
      pending.reject(new Error(reason));
      console.debug(`[CipherSync] Cancelled pending request ${requestId}: ${reason}`);
    }
    this.pendingRequests.clear();
  }

  private teardownClient(reason: string): void {
    if (this.cancelPendingConnect) {
      const cancel = this.cancelPendingConnect;
      this.cancelPendingConnect = null;
      cancel(reason);
    }

    this.rejectPendingRequests(reason);

    const subs = this.subscriptions;
    this.subscriptions = [];
    if (this.client?.connected) {
      for (const sub of subs) {
        try {
          sub.unsubscribe();
        } catch (e) {
          console.debug('[CipherSync] Unsubscribe skipped:', e);
        }
      }
    }

    if (this.client) {
      const dying = this.client;
      this.client = null;
      // Neutralise the callbacks BEFORE deactivating: deactivate() is async, and a
      // client mid-handshake can still fire onConnect afterwards. On a plugin reload
      // that zombie resurrected the OLD SyncManager (closed IndexedDB) and spammed
      // "Database not initialized" / "unknown requestId" errors.
      dying.onConnect = () => {};
      dying.onDisconnect = () => {};
      dying.onStompError = () => {};
      dying.onWebSocketError = () => {};
      dying.onWebSocketClose = () => {};
      // Force-close instead of waiting for a DISCONNECT RECEIPT on a half-open mobile socket.
      void dying.deactivate({ force: true });
    }
  }

  disconnect(): void {
    this.teardownClient('Disconnected');
    this.connectionHandler?.('disconnected');
  }

  isConnected(): boolean {
    return this.client?.connected ?? false;
  }

  requestSync(lastSeq: number): Promise<SyncResponse> {
    return new Promise((resolve, reject) => {
      if (!this.isConnected()) {
        reject(new Error('Not connected'));
        return;
      }

      const requestId = crypto.randomUUID();

      const timeout = window.setTimeout(() => {
        this.pendingRequests.delete(requestId);
        reject(new Error('Sync request timeout'));
      }, this.options.syncTimeoutMs);

      this.pendingRequests.set(requestId, { resolve, reject, timeout });

      try {
        this.client!.publish({
          destination: '/app/sync.request',
          body: JSON.stringify({
            requestId,
            lastSeq,
            deviceId: this.deviceId,
          }),
        });
      } catch (e) {
        window.clearTimeout(timeout);
        this.pendingRequests.delete(requestId);
        reject(e instanceof Error ? e : new Error(String(e)));
        return;
      }

      console.debug(`[CipherSync] Sent sync request ${requestId} (lastSeq=${lastSeq})`);
    });
  }
}
