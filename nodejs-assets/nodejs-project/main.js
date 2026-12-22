// WA Bridge worker (phone-as-server).
//
// Runs inside the Android app on embedded Node. The Kotlin side owns
// email/password sign-in and passes the Supabase session + settings to this
// process through a JSON config file in the app-private directory; the path
// to that file is argv[2]. Kotlin talks to this worker over localhost HTTP
// (127.0.0.1:47831, header x-bridge-token).
//
// Responsibilities:
//   - Step-0 runtime self-test (Node version, embedded/mobile marker,
//     TLS/WebSocket reachability, Baileys import) exposed via GET /status.
//   - One Baileys WhatsApp socket (QR or pairing-code linking, reconnect
//     with backoff, auth wipe on logout).
//   - Supabase scheduled-message worker: claim due rows for the signed-in
//     owner via RPC, send serially with pacing/cooldown/daily-cap, write
//     back sent/failed/retry state. Only the anon key + user session are
//     used; RLS keeps every query scoped to the owner.
//
// Privacy rule: message bodies, tokens, and full phone numbers are never
// logged (see lib/logger.js, which also scrubs anything passed to it).

import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import tls from 'node:tls';
import { createClient } from '@supabase/supabase-js';
import pino from 'pino';
import { logger, getLogs, setKnownSecrets, describeError, sanitize } from './lib/logger.js';
import { readConfigFile, DEFAULT_SETTINGS } from './lib/config.js';
import { DailyCounter } from './lib/state.js';
import {
  sleep,
  randomBetween,
  normalizeNumber,
  jidForDigits,
  numberFromJid,
  timingSafeEqualString,
} from './lib/util.js';

const HOST = '127.0.0.1';
const PORT = 47831;
const POLL_INTERVAL_MS = 30_000;
const COUNTS_CACHE_MS = 15_000;
const RECOVER_STUCK_EVERY_MS = 5 * 60_000;
const CLAIM_BATCH = 5;
const MAX_ATTEMPTS = 3;
const MAX_TEXT_CHARS = 4096;
const MAX_BODY_BYTES = 64 * 1024;
const SEND_TIMEOUT_MS = 60_000;
const RPC_TIMEOUT_MS = 15_000; // recover/claim/row-update must never hang the queue
// Single-account allowlist. Keep in sync with Prefs.ALLOWED_EMAIL (app)
// and sql/supabase_setup.sql (RLS/RPC + auth trigger).
const ALLOWED_EMAIL = 'abhi.technophile@gmail.com';
const isAllowedEmail = (email) =>
  typeof email === 'string' && email.trim().toLowerCase() === ALLOWED_EMAIL;

const configPath = process.argv[2] || null;

const S = {
  config: null, // validated config object, see lib/config.js
  configMtimeMs: null,
  lastConfigError: null,
  // WhatsApp connection state reported to Kotlin.
  state: 'starting', // starting|needs_qr|connecting|connected|offline|logged_out
  qr: null,
  pairingCode: null,
  linkedNumber: null,
  lastError: null,
  runtime: {
    node: process.version,
    mobile: process.versions.mobile ?? null,
    baileysImport: 'pending',
    tlsWs: 'pending',
  },
  baileys: null, // { makeWASocket, useMultiFileAuthState, DisconnectReason, Browsers }
  sock: null,
  socketSeq: 0, // incremented on every socket start/stop; stale events ignored
  socketStarting: false,
  pairingReady: false, // current socket has emitted connecting/qr
  reconnectAttempt: 0,
  reconnectTimer: null,
  supabase: null,
  sessionAllowed: false, // true only after getUser() email allowlist check
  supabaseIdentity: null, // `${url}|${anonKey}` of the current client
  lastConfigTokens: null, // tokens last applied from the config file
  realtimeChannel: null,
  realtimeResubscribeTimer: null,
  counter: null, // DailyCounter
  countsCache: { at: 0, value: { pending: 0, sent: 0, failed: 0 } },
  processing: false,
  processAgain: false,
  lastRecoverAt: 0,
  lastCapLogAt: 0,
  lastSessionReapplyAt: 0,
  lastSendAt: 0,
  recipientLastSentAt: new Map(), // digits -> ms epoch
  shuttingDown: false,
  server: null,
};

function settings() {
  return S.config?.settings ?? DEFAULT_SETTINGS;
}

function setLastError(message) {
  S.lastError = message ? sanitize(message) : null;
}

function codedError(code, message, extra = {}) {
  return Object.assign(new Error(message), { code, ...extra });
}

function withTimeout(promise, ms, code) {
  let timer;
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(codedError(code, `${code} after ${ms}ms`)), ms);
  });
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer));
}

// ---------------------------------------------------------------------------
// Step-0 self-test
// ---------------------------------------------------------------------------

async function testTlsWebSocket() {
  const url = 'wss://web.whatsapp.com/ws/chat';
  if (typeof WebSocket === 'undefined') {
    S.runtime.tlsWs = 'unavailable: no global WebSocket';
    logger.warn('self-test: global WebSocket unavailable in this Node build');
    return;
  }
  const wsResult = await new Promise((resolve) => {
    let settled = false;
    const done = (value) => {
      if (!settled) {
        settled = true;
        clearTimeout(timer);
        resolve(value);
      }
    };
    let ws;
    try {
      ws = new WebSocket(url);
    } catch {
      done('error');
      return;
    }
    const timer = setTimeout(() => {
      try { ws.close(); } catch { /* already closed */ }
      done('timeout');
    }, 8000);
    ws.onopen = () => {
      try { ws.close(); } catch { /* ignore */ }
      done('ok');
    };
    ws.onerror = () => done('error');
    ws.onclose = (event) => done(event.code === 1006 ? 'error' : 'ok');
  });

  if (wsResult === 'ok') {
    S.runtime.tlsWs = 'ok';
    logger.info('self-test: TLS WebSocket to web.whatsapp.com ok');
    return;
  }
  // WhatsApp may reject a bare WebSocket upgrade even when TLS and network
  // are fine, and Baileys brings its own ws client anyway. Fall back to a
  // plain TLS handshake so the status distinguishes "no TLS/network" (a
  // real embedded-Node problem) from "upgrade rejected" (harmless here).
  const tlsOk = await new Promise((resolve) => {
    let settled = false;
    const done = (value) => {
      if (!settled) {
        settled = true;
        resolve(value);
      }
    };
    let socket;
    try {
      socket = tls.connect(
        { host: 'web.whatsapp.com', port: 443, servername: 'web.whatsapp.com', timeout: 8000 },
        () => {
          socket.destroy();
          done(true);
        },
      );
    } catch {
      done(false);
      return;
    }
    socket.on('error', () => done(false));
    socket.on('timeout', () => {
      socket.destroy();
      done(false);
    });
  });
  S.runtime.tlsWs = tlsOk ? `ws-${wsResult}-tls-ok` : `ws-${wsResult}-tls-failed`;
  logger.warn(`self-test: WebSocket ${wsResult}, TLS handshake ${tlsOk ? 'ok' : 'failed'} (non-fatal)`);
}

async function importBaileys() {
  if (S.baileys) return S.baileys;
  try {
    const mod = await import('@whiskeysockets/baileys');
    const makeWASocket =
      mod.makeWASocket ??
      (typeof mod.default === 'function' ? mod.default : mod.default?.makeWASocket);
    const useMultiFileAuthState = mod.useMultiFileAuthState ?? mod.default?.useMultiFileAuthState;
    const DisconnectReason = mod.DisconnectReason ?? mod.default?.DisconnectReason ?? {};
    const Browsers = mod.Browsers ?? mod.default?.Browsers ?? null;
    if (typeof makeWASocket !== 'function' || typeof useMultiFileAuthState !== 'function') {
      throw new Error('baileys module is missing makeWASocket/useMultiFileAuthState');
    }
    S.baileys = { makeWASocket, useMultiFileAuthState, DisconnectReason, Browsers };
    S.runtime.baileysImport = 'ok';
    logger.info('self-test: baileys import ok');
    return S.baileys;
  } catch (err) {
    S.runtime.baileysImport = `error: ${describeError(err)}`;
    setLastError(`baileys import failed: ${describeError(err)}`);
    logger.error(`self-test: baileys import failed: ${describeError(err)}`);
    return null;
  }
}

// ---------------------------------------------------------------------------
// Config load / reload
// ---------------------------------------------------------------------------

function applySecrets() {
  if (!S.config) return;
  setKnownSecrets([
    S.config.bridgeToken,
    S.config.accessToken,
    S.config.refreshToken,
    S.config.supabaseAnonKey,
  ]);
}

// Load (or reload) the config file. Safe to call repeatedly; only real
// changes are applied. Returns true when a valid config is in effect.
async function reloadConfig(reason) {
  if (!configPath) {
    setLastError('no config path given (argv[2])');
    S.state = S.state === 'connected' ? S.state : 'offline';
    return false;
  }
  const result = readConfigFile(configPath);
  if (result.error) {
    if (result.error !== S.lastConfigError) {
      S.lastConfigError = result.error;
      setLastError(result.error);
      logger.warn(`config: ${result.error} (waiting for the app to write it)`);
    }
    if (!S.config) S.state = 'offline';
    return Boolean(S.config);
  }
  S.lastConfigError = null;
  const next = result.config;
  const prev = S.config;
  const firstLoad = !prev;
  S.config = next;
  S.configMtimeMs = result.mtimeMs;
  applySecrets();

  const settingsChanged =
    !prev || JSON.stringify(prev.settings) !== JSON.stringify(next.settings);
  if (settingsChanged) {
    const s = next.settings;
    logger.info(
      `config: settings delay=${s.delayMinSec}-${s.delayMaxSec}s dailyCap=${s.dailyCap || 'unlimited'} ` +
        `maxAgeHours=${s.maxAgeHours} cooldown=${s.perRecipientCooldownSec}s (${reason})`,
    );
  }

  const dataDirChanged = !prev || prev.dataDir !== next.dataDir;
  if (dataDirChanged) {
    try {
      fs.mkdirSync(next.dataDir, { recursive: true });
    } catch (err) {
      setLastError(`dataDir not writable: ${describeError(err)}`);
      logger.error(`config: cannot create dataDir: ${describeError(err)}`);
    }
    S.counter = new DailyCounter(next.dataDir);
  }

  const supabaseChanged =
    !prev ||
    prev.supabaseUrl !== next.supabaseUrl ||
    prev.supabaseAnonKey !== next.supabaseAnonKey ||
    prev.accessToken !== next.accessToken ||
    prev.refreshToken !== next.refreshToken;
  if (supabaseChanged) {
    // Not awaited: a slow/unreachable Supabase must not block config
    // reload or HTTP startup. ensureSupabase serializes its own runs and
    // wakes the queue when the session is ready.
    ensureSupabase().catch((err) =>
      logger.error(`supabase setup failed: ${describeError(err)}`),
    );
  }

  if (firstLoad) {
    logger.info('config: loaded, starting WhatsApp socket');
    await startSocket();
    triggerProcess('start');
  } else if (dataDirChanged) {
    // Auth state lives under dataDir; a new dataDir means a new socket.
    // The old auth directory is left untouched.
    logger.info('config: dataDir changed, restarting WhatsApp socket');
    stopSocket();
    S.qr = null;
    S.pairingCode = null;
    S.linkedNumber = null;
    await startSocket();
  }
  return true;
}

function watchConfig() {
  if (!configPath) return;
  fs.watchFile(configPath, { interval: 1000 }, (curr, prev) => {
    if (curr.mtimeMs !== prev.mtimeMs) {
      reloadConfig('file changed').catch((err) =>
        logger.error(`config reload failed: ${describeError(err)}`),
      );
    }
  });
}

// ---------------------------------------------------------------------------
// Supabase client, session, realtime
// ---------------------------------------------------------------------------

let supabaseSetupChain = Promise.resolve();
function ensureSupabase(forceReapply = false) {
  const run = supabaseSetupChain.then(() => ensureSupabaseInner(forceReapply));
  supabaseSetupChain = run.catch(() => {});
  return run;
}

async function ensureSupabaseInner(forceReapply = false) {
  const cfg = S.config;
  if (!cfg) return;
  const identity = `${cfg.supabaseUrl}|${cfg.supabaseAnonKey}`;

  if (S.supabase && S.supabaseIdentity === identity) {
    // Same project: only push a session when the config tokens actually
    // changed since we last applied them. supabase-js refreshes tokens in
    // memory on its own; re-applying the file's older tokens on a
    // settings-only rewrite would roll the session backwards.
    const tokens = `${cfg.accessToken}|${cfg.refreshToken}`;
    if (tokens !== S.lastConfigTokens || forceReapply) {
      S.lastConfigTokens = tokens;
      if (await applySession(cfg)) {
        subscribeRealtime();
        invalidateCounts();
        triggerProcess('session changed');
      } else {
        unsubscribeRealtime();
      }
    }
    return;
  }

  unsubscribeRealtime();
  const client = createClient(cfg.supabaseUrl, cfg.supabaseAnonKey, {
    auth: {
      persistSession: false, // Kotlin owns persistence via the config file
      autoRefreshToken: true,
      detectSessionInUrl: false,
    },
    realtime: { params: { eventsPerSecond: 10 } },
  });
  S.supabase = client;
  S.supabaseIdentity = identity;
  S.lastConfigTokens = `${cfg.accessToken}|${cfg.refreshToken}`;

  client.auth.onAuthStateChange((event, session) => {
    if (S.supabase !== client) return;
    if (event === 'TOKEN_REFRESHED' && session?.access_token) {
      if (!isAllowedEmail(session.user?.email)) {
        S.sessionAllowed = false;
        unsubscribeRealtime();
        setLastError('supabase account not allowlisted; sign in with the allowed account');
        logger.warn('supabase: refreshed session is not allowlisted, queue paused');
        client.auth.signOut().catch(() => {});
        return;
      }
      S.sessionAllowed = true;
      // Keep realtime authorized with the fresh token. The refreshed
      // tokens stay in memory only; the config file is Kotlin's to write.
      client.realtime?.setAuth?.(session.access_token)?.catch?.(() => {});
      logger.info('supabase: session token refreshed');
    } else if (event === 'SIGNED_OUT') {
      S.sessionAllowed = false;
      setLastError('supabase session signed out; sign in again in the app');
      logger.warn('supabase: signed out');
    }
  });

  if (await applySession(cfg)) {
    subscribeRealtime();
    invalidateCounts();
    triggerProcess('supabase ready');
  }
}

async function applySession(cfg) {
  if (!S.supabase) return false;
  S.sessionAllowed = false;
  // Fast reject from the config snapshot; the getUser() check below is
  // authoritative (config email could be stale or spoofed locally).
  if (cfg.userEmail && !isAllowedEmail(cfg.userEmail)) {
    setLastError('supabase account not allowlisted; sign in with the allowed account');
    logger.warn('supabase: config account not allowlisted, queue paused');
    await S.supabase.auth.signOut().catch(() => {});
    return false;
  }
  try {
    const { error } = await S.supabase.auth.setSession({
      access_token: cfg.accessToken,
      refresh_token: cfg.refreshToken,
    });
    if (error) throw error;
    const { data, error: userError } = await S.supabase.auth.getUser();
    if (userError) throw userError;
    if (!isAllowedEmail(data?.user?.email)) {
      setLastError('supabase account not allowlisted; sign in with the allowed account');
      logger.warn('supabase: session account not allowlisted, queue paused');
      await S.supabase.auth.signOut().catch(() => {});
      return false;
    }
    S.sessionAllowed = true;
    await S.supabase.realtime?.setAuth?.(cfg.accessToken)?.catch?.(() => {});
    logger.info('supabase: session applied');
    return true;
  } catch (err) {
    S.sessionAllowed = false;
    setLastError(`supabase session rejected: ${describeError(err)}`);
    logger.warn(`supabase: setSession failed: ${describeError(err)}`);
    return false;
  }
}

function unsubscribeRealtime() {
  if (S.realtimeResubscribeTimer) {
    clearTimeout(S.realtimeResubscribeTimer);
    S.realtimeResubscribeTimer = null;
  }
  if (S.realtimeChannel && S.supabase) {
    const channel = S.realtimeChannel;
    S.realtimeChannel = null;
    S.supabase.removeChannel(channel).catch(() => {});
  } else {
    S.realtimeChannel = null;
  }
}

function subscribeRealtime() {
  if (!S.supabase || S.shuttingDown) return;
  unsubscribeRealtime();
  const client = S.supabase;
  const channel = client
    .channel('wa-bridge-scheduled-messages')
    .on(
      'postgres_changes',
      { event: 'INSERT', schema: 'public', table: 'scheduled_messages' },
      () => {
        // The payload contains the message body: never log it, just wake
        // the queue. RLS scopes delivery to this owner's rows.
        triggerProcess('realtime insert');
      },
    )
    .subscribe((status) => {
      if (S.supabase !== client || S.realtimeChannel !== channel) return;
      if (status === 'SUBSCRIBED') {
        logger.info('supabase: realtime subscribed');
      } else if (status === 'CHANNEL_ERROR' || status === 'TIMED_OUT' || status === 'CLOSED') {
        logger.warn(`supabase: realtime ${status.toLowerCase()}, resubscribing in 15s (polling continues)`);
        if (S.realtimeResubscribeTimer) clearTimeout(S.realtimeResubscribeTimer);
        S.realtimeResubscribeTimer = setTimeout(() => {
          if (S.supabase === client && !S.shuttingDown) subscribeRealtime();
        }, 15_000);
      }
    });
  S.realtimeChannel = channel;
}

function invalidateCounts() {
  S.countsCache.at = 0;
}

async function getCounts() {
  const now = Date.now();
  if (now - S.countsCache.at < COUNTS_CACHE_MS) return S.countsCache.value;
  if (!S.supabase || !S.sessionAllowed) return S.countsCache.value;
  try {
    const statuses = ['pending', 'sent', 'failed'];
    const results = await Promise.all(
      statuses.map((status) =>
        S.supabase
          .from('scheduled_messages')
          .select('id', { count: 'exact', head: true })
          .eq('status', status),
      ),
    );
    const value = { pending: 0, sent: 0, failed: 0 };
    results.forEach((result, i) => {
      if (result.error) throw result.error;
      value[statuses[i]] = result.count ?? 0;
    });
    S.countsCache = { at: now, value };
    return value;
  } catch (err) {
    // Status must keep working while Supabase is unreachable: serve the
    // stale cache and try again on the next request after the cache age.
    logger.warn(`counts query failed: ${describeError(err)}`);
    S.countsCache.at = now - COUNTS_CACHE_MS + 5000; // retry in ~5s, not every poll
    return S.countsCache.value;
  }
}

// ---------------------------------------------------------------------------
// WhatsApp socket lifecycle
// ---------------------------------------------------------------------------

function authDir() {
  return path.join(S.config.dataDir, 'auth');
}

function wipeAuthDir() {
  if (!S.config) return;
  try {
    fs.rmSync(authDir(), { recursive: true, force: true });
    fs.mkdirSync(authDir(), { recursive: true });
  } catch (err) {
    logger.warn(`could not wipe auth dir: ${describeError(err)}`);
  }
}

function scheduleReconnect(delayMs, reason) {
  if (S.shuttingDown || S.reconnectTimer) return;
  logger.info(`whatsapp: reconnecting in ${Math.round(delayMs / 1000)}s (${reason})`);
  S.reconnectTimer = setTimeout(() => {
    S.reconnectTimer = null;
    startSocket().catch((err) => logger.error(`socket start failed: ${describeError(err)}`));
  }, delayMs);
}

function backoffDelayMs() {
  // 2s, 4s, 8s, ... capped at 60s, with ±25% jitter.
  const base = Math.min(60_000, 2000 * 2 ** S.reconnectAttempt);
  S.reconnectAttempt += 1;
  return Math.round(base * randomBetween(0.75, 1.25));
}

// Detach the current socket without closing it (used by /logout, which
// still needs the live connection to send the logout). Handlers of the
// detached socket are invalidated via socketSeq.
function detachSocket() {
  S.socketSeq += 1;
  if (S.reconnectTimer) {
    clearTimeout(S.reconnectTimer);
    S.reconnectTimer = null;
  }
  const sock = S.sock;
  S.sock = null;
  S.pairingReady = false;
  if (sock) {
    try { sock.ev?.removeAllListeners?.(); } catch { /* ignore */ }
  }
  return sock;
}

function stopSocket() {
  const sock = detachSocket();
  if (sock) {
    try { sock.end?.(undefined); } catch { /* ignore */ }
    try { sock.ws?.close?.(); } catch { /* ignore */ }
  }
}

async function startSocket() {
  if (S.shuttingDown || S.sock || S.socketStarting || !S.config) return;
  S.socketStarting = true;
  try {
    const baileys = await importBaileys();
    if (!baileys) {
      S.state = 'offline';
      scheduleReconnect(30_000, 'baileys import retry');
      return;
    }
    if (S.shuttingDown || S.sock) return;

    fs.mkdirSync(authDir(), { recursive: true });
    const { state, saveCreds } = await baileys.useMultiFileAuthState(authDir());
    if (S.shuttingDown || S.sock) return;

    const seq = ++S.socketSeq;
    // Baileys' own logger is silenced: at higher levels it can print jids
    // and message content. This worker logs only its own sanitized lines.
    const sock = baileys.makeWASocket({
      auth: state,
      logger: pino({ level: 'silent' }),
      printQRInTerminal: false,
      // Pairing codes are most reliable with a desktop-Chrome browser
      // identity; the linked device shows as "Ubuntu (Chrome)".
      browser: baileys.Browsers?.ubuntu
        ? baileys.Browsers.ubuntu('Chrome')
        : ['Ubuntu', 'Chrome', '20.0.04'],
      syncFullHistory: false,
      markOnlineOnConnect: false,
      connectTimeoutMs: 60_000,
      defaultQueryTimeoutMs: 60_000,
      keepAliveIntervalMs: 25_000,
      retryRequestDelayMs: 250,
      getMessage: async () => undefined,
    });
    S.sock = sock;
    S.pairingReady = false;
    if (S.state !== 'connected') S.state = S.qr ? 'needs_qr' : 'connecting';

    const isCurrent = () => S.sock === sock && S.socketSeq === seq && !S.shuttingDown;

    sock.ev.on('creds.update', () => {
      saveCreds().catch((err) => logger.warn(`creds save failed: ${describeError(err)}`));
    });

    sock.ev.on('connection.update', (update) => {
      if (!isCurrent()) return;
      handleConnectionUpdate(sock, update).catch((err) =>
        logger.error(`connection update failed: ${describeError(err)}`),
      );
    });
  } catch (err) {
    setLastError(`whatsapp socket failed to start: ${describeError(err)}`);
    logger.error(`whatsapp: socket start failed: ${describeError(err)}`);
    S.state = 'offline';
    scheduleReconnect(backoffDelayMs(), 'socket start error');
  } finally {
    S.socketStarting = false;
  }
}

async function handleConnectionUpdate(sock, update) {
  const { connection, lastDisconnect, qr } = update;

  if (qr) {
    S.qr = qr;
    S.pairingReady = true;
    if (S.state !== 'connected') S.state = 'needs_qr';
    logger.info('whatsapp: QR code available for linking');
  }

  if (connection === 'connecting') {
    S.pairingReady = true;
    if (S.state !== 'connected') S.state = S.qr ? 'needs_qr' : 'connecting';
    return;
  }

  if (connection === 'open') {
    S.state = 'connected';
    S.qr = null;
    S.pairingCode = null;
    S.reconnectAttempt = 0;
    S.linkedNumber = numberFromJid(sock.user?.id) ?? S.linkedNumber;
    setLastError(null);
    logger.info('whatsapp: connected');
    triggerProcess('whatsapp connected');
    // Session-apply can race the socket opening (sessionAllowed still
    // false on the first cycle); retry shortly after so due rows are
    // claimed without waiting for the 30s poll.
    for (const delayMs of [3_000, 10_000]) {
      setTimeout(() => triggerProcess(`whatsapp connected +${delayMs / 1000}s`), delayMs).unref?.();
    }
    return;
  }

  if (connection !== 'close') return;

  const statusCode =
    lastDisconnect?.error?.output?.statusCode ?? lastDisconnect?.error?.statusCode ?? null;
  const reason = S.baileys?.DisconnectReason ?? {};
  S.qr = null;
  S.pairingCode = null;
  S.pairingReady = false;
  // Detach this socket; a fresh one is created by startSocket/reconnect.
  if (S.sock === sock) S.sock = null;
  try { sock.ev?.removeAllListeners?.(); } catch { /* ignore */ }

  const loggedOut = statusCode === (reason.loggedOut ?? 401) || statusCode === 401;
  const badSession =
    statusCode === (reason.badSession ?? 500) ||
    statusCode === (reason.multideviceMismatch ?? 411);

  if (loggedOut || badSession) {
    // Credentials are dead: wipe them and come back with a fresh socket
    // that will emit a QR / accept a pairing code.
    logger.warn(
      loggedOut
        ? 'whatsapp: logged out, wiping auth and waiting for re-link'
        : 'whatsapp: bad session, wiping auth and waiting for re-link',
    );
    wipeAuthDir();
    S.linkedNumber = null;
    S.state = 'needs_qr';
    S.reconnectAttempt = 0;
    setLastError(loggedOut ? 'whatsapp logged out; link again' : 'whatsapp session invalid; link again');
    scheduleReconnect(1000, 'fresh socket after auth wipe');
    return;
  }

  if (statusCode === (reason.restartRequired ?? 515)) {
    // Normal right after pairing: reconnect immediately with same creds.
    S.state = 'connecting';
    scheduleReconnect(1000, 'restart required');
    return;
  }

  if (statusCode === (reason.connectionReplaced ?? 440)) {
    S.state = 'offline';
    setLastError('whatsapp session replaced by another device');
    logger.warn('whatsapp: connection replaced by another session');
    S.reconnectAttempt = Math.max(S.reconnectAttempt, 5); // ~60s backoff, do not fight it
    scheduleReconnect(backoffDelayMs(), 'connection replaced');
    return;
  }

  if (statusCode === (reason.forbidden ?? 403)) {
    S.state = 'offline';
    setLastError('whatsapp forbidden (403); number may be restricted');
    logger.warn('whatsapp: forbidden (403)');
    S.reconnectAttempt = Math.max(S.reconnectAttempt, 5);
    scheduleReconnect(backoffDelayMs(), 'forbidden');
    return;
  }

  S.state = 'offline';
  setLastError(`whatsapp disconnected${statusCode ? ` (${statusCode})` : ''}`);
  logger.warn(`whatsapp: disconnected${statusCode ? ` (${statusCode})` : ''}`);
  scheduleReconnect(backoffDelayMs(), 'disconnected');
}

// ---------------------------------------------------------------------------
// Sending (serial, paced, capped)
// ---------------------------------------------------------------------------

let sendLockChain = Promise.resolve();
function withSendLock(fn) {
  const run = sendLockChain.then(fn, fn);
  sendLockChain = run.then(
    () => {},
    () => {},
  );
  return run;
}

function dailyCapReached() {
  const cap = settings().dailyCap;
  return cap > 0 && S.counter && S.counter.count() >= cap;
}

async function waitForPacing(digits) {
  const s = settings();
  const now = Date.now();
  let waitMs = 0;
  if (S.lastSendAt > 0 && s.delayMaxSec > 0) {
    const targetMs = randomBetween(s.delayMinSec, s.delayMaxSec) * 1000;
    waitMs = Math.max(waitMs, targetMs - (now - S.lastSendAt));
  }
  const lastForRecipient = S.recipientLastSentAt.get(digits) ?? 0;
  if (lastForRecipient > 0 && s.perRecipientCooldownSec > 0) {
    waitMs = Math.max(waitMs, s.perRecipientCooldownSec * 1000 - (now - lastForRecipient));
  }
  // Sleep in slices so a disconnect or shutdown interrupts the wait
  // instead of holding the send lock for the whole delay.
  let remaining = waitMs;
  while (remaining > 0) {
    if (S.shuttingDown) throw codedError('stopping', 'worker is stopping');
    if (S.state !== 'connected' || !S.sock) {
      throw codedError('not_connected', 'whatsapp is not connected');
    }
    const slice = Math.min(remaining, 1000);
    await sleep(slice);
    remaining -= slice;
  }
}

// Send one text. Caller must hold the send lock. Throws coded errors:
//   not_connected / stopping / daily_cap  -> caller releases the row
//   invalid_number / not_on_whatsapp / message_too_long (permanent)
//   anything else                         -> transient, retryable
async function performSend(digits, text) {
  if (S.state !== 'connected' || !S.sock) {
    throw codedError('not_connected', 'whatsapp is not connected');
  }
  if (dailyCapReached()) throw codedError('daily_cap', 'daily send cap reached');

  await waitForPacing(digits);

  if (S.state !== 'connected' || !S.sock) {
    throw codedError('not_connected', 'whatsapp is not connected');
  }
  if (dailyCapReached()) throw codedError('daily_cap', 'daily send cap reached');

  const sock = S.sock;
  let jid = jidForDigits(digits);
  let lookup;
  try {
    lookup = await withTimeout(sock.onWhatsApp(digits), SEND_TIMEOUT_MS, 'on_whatsapp_timeout');
  } catch (err) {
    if (err.code === 'on_whatsapp_timeout') throw err;
    throw codedError('on_whatsapp_failed', `number check failed: ${describeError(err)}`);
  }
  const entry = Array.isArray(lookup) ? lookup[0] : null;
  if (!entry?.exists) {
    throw codedError('not_on_whatsapp', 'number is not on WhatsApp', { permanent: true });
  }
  if (entry.jid) jid = entry.jid;

  let result;
  try {
    result = await withTimeout(sock.sendMessage(jid, { text }), SEND_TIMEOUT_MS, 'send_timeout');
  } catch (err) {
    if (err.code === 'send_timeout') {
      // The message may still have been delivered; the row will retry,
      // which can duplicate. last_error records this ambiguity.
      throw codedError('send_timeout_uncertain', 'send timed out; delivery uncertain');
    }
    throw codedError('send_failed', `send failed: ${describeError(err)}`);
  }

  const sentAt = Date.now();
  S.lastSendAt = sentAt;
  S.recipientLastSentAt.set(digits, sentAt);
  S.counter?.increment();
  invalidateCounts();
  return result?.key?.id ?? null;
}

// ---------------------------------------------------------------------------
// Supabase queue worker
// ---------------------------------------------------------------------------

async function updateRow(id, patch) {
  const { error } = await withTimeout(
    Promise.resolve(S.supabase.from('scheduled_messages').update(patch).eq('id', id)),
    RPC_TIMEOUT_MS,
    'row_update_timeout',
  );
  if (error) throw error;
}

async function updateRowWithRetry(id, patch) {
  try {
    await updateRow(id, patch);
    return true;
  } catch (firstErr) {
    await sleep(2000);
    try {
      await updateRow(id, patch);
      return true;
    } catch (secondErr) {
      logger.error(`row update failed after retry: ${describeError(secondErr ?? firstErr)}`);
      setLastError(`could not update message row: ${describeError(secondErr ?? firstErr)}`);
      return false;
    }
  }
}

// Return a claimed row to pending without treating it as a failure
// (daily cap hit mid-batch, disconnect, shutdown). Note the claim already
// incremented attempts; the trigger permits sending -> pending.
async function releaseRow(row, reason) {
  await updateRowWithRetry(row.id, { status: 'pending', last_error: reason }).catch(() => {});
}

// Process one claimed row. Returns 'sent' | 'failed' | 'retry' | 'released'
// | 'stop' (release this and the rest of the batch, stop the cycle).
async function processRow(row) {
  const digits = normalizeNumber(row.to_number);
  const body = typeof row.body === 'string' ? row.body : '';

  const permanentFail = async (code) => {
    await updateRowWithRetry(row.id, { status: 'failed', last_error: code });
    invalidateCounts();
    logger.warn(`message failed permanently: ${code}`);
    return 'failed';
  };

  if (!digits) return permanentFail('invalid_number');
  if (body.trim().length === 0) return permanentFail('empty_message');
  if (body.length > MAX_TEXT_CHARS) return permanentFail('message_too_long');

  try {
    await withSendLock(() => performSend(digits, body));
  } catch (err) {
    if (err.code === 'daily_cap' || err.code === 'not_connected' || err.code === 'stopping') {
      await releaseRow(row, err.code === 'daily_cap' ? null : `released: ${err.code}`);
      return 'stop';
    }
    const attempts = Number(row.attempts ?? 0); // already incremented by the claim RPC
    const exhausted = attempts >= MAX_ATTEMPTS;
    const nextStatus = err.permanent || exhausted ? 'failed' : 'pending';
    const lastError = sanitize(`${err.code ?? 'send_error'}: ${describeError(err)}`).slice(0, 500);
    await updateRowWithRetry(row.id, { status: nextStatus, last_error: lastError });
    invalidateCounts();
    logger.warn(
      `message ${nextStatus === 'failed' ? 'failed' : 'will retry'} ` +
        `(attempt ${attempts}/${MAX_ATTEMPTS}): ${err.code ?? 'send_error'}`,
    );
    return nextStatus === 'failed' ? 'failed' : 'retry';
  }

  const updated = await updateRowWithRetry(row.id, {
    status: 'sent',
    sent_at: new Date().toISOString(),
    last_error: null,
  });
  invalidateCounts();
  if (!updated) {
    // Message went out but the row still says "sending"; recover_stuck
    // will return it to pending after 10 minutes and it may resend.
    logger.error('message sent but row update failed; possible duplicate after stuck recovery');
  } else {
    logger.info(`message sent (today: ${S.counter?.count() ?? '?'})`);
  }
  return 'sent';
}

async function processOnce(reason) {
  logger.info(
    `queue: check (${reason}) state=${S.state} sessionAllowed=${S.sessionAllowed} ` +
      `supabase=${Boolean(S.supabase)} config=${Boolean(S.config)}`,
  );
  if (S.shuttingDown) {
    logger.info(`queue: skipped (${reason}), shutting down`);
    return;
  }
  if (!S.config || !S.supabase || !S.sessionAllowed) {
    logger.info(
      `queue: skipped (${reason}), ` +
        (!S.config
          ? 'no config yet'
          : !S.supabase
            ? 'supabase client not ready'
            : 'supabase session not applied/allowlisted yet'),
    );
    // A missed/raced session apply would otherwise pause the queue
    // silently forever. Re-apply once in a while (cooldown so a
    // genuinely rejected session does not loop); on success
    // ensureSupabase triggers a fresh cycle.
    if (S.config && S.supabase && !S.sessionAllowed) {
      const now = Date.now();
      if (now - S.lastSessionReapplyAt > 60_000) {
        S.lastSessionReapplyAt = now;
        logger.info('queue: re-applying supabase session');
        ensureSupabase(true).catch((err) =>
          logger.warn(`queue: session re-apply failed: ${describeError(err)}`),
        );
      }
    }
    return;
  }
  if (S.state !== 'connected' || !S.sock) {
    // Only claim when WhatsApp is connected; rows stay pending otherwise.
    logger.info(`queue: skipped (${reason}), whatsapp not connected (state=${S.state})`);
    return;
  }
  if (dailyCapReached()) {
    logger.info(`queue: skipped (${reason}), daily cap reached, leaving messages pending`);
    return;
  }

  if (Date.now() - S.lastRecoverAt > RECOVER_STUCK_EVERY_MS) {
    S.lastRecoverAt = Date.now();
    try {
      // Timeout is load-bearing: a hung RPC would otherwise keep
      // S.processing true forever and silently kill the queue.
      const { data, error } = await withTimeout(
        Promise.resolve(S.supabase.rpc('recover_stuck_messages', { stuck_minutes: 10 })),
        RPC_TIMEOUT_MS,
        'recover_stuck_timeout',
      );
      if (error) {
        S.lastRecoverAt = 0; // retry next cycle
        logger.warn(`queue: recover_stuck_messages failed: ${describeError(error)}`);
      } else {
        logger.info(`queue: recover_stuck_messages -> ${Number(data) || 0} recovered`);
        if (Number(data) > 0) invalidateCounts();
      }
    } catch (err) {
      S.lastRecoverAt = 0; // retry next cycle
      logger.warn(`queue: recover_stuck_messages error/timeout: ${describeError(err)}`);
    }
  }

  const cap = settings().dailyCap;
  const remainingToday = cap > 0 ? cap - (S.counter?.count() ?? 0) : CLAIM_BATCH;
  const batch = Math.max(0, Math.min(CLAIM_BATCH, remainingToday));
  if (batch === 0) {
    logger.info(`queue: skipped (${reason}), daily cap leaves no claim batch`);
    return;
  }

  let rows;
  try {
    // Timeout is load-bearing: a hung RPC would otherwise keep
    // S.processing true forever and silently kill the queue.
    const result = await withTimeout(
      Promise.resolve(
        S.supabase.rpc('claim_due_messages', {
          batch,
          max_age: `${settings().maxAgeHours} hours`,
        }),
      ),
      RPC_TIMEOUT_MS,
      'claim_due_timeout',
    );
    if (result.error) throw result.error;
    rows = result.data;
  } catch (err) {
    setLastError(`claim failed: ${describeError(err)}`);
    logger.error(`queue: claim_due_messages failed/timeout: ${describeError(err)}`);
    return;
  }
  const claimed = Array.isArray(rows) ? rows : [];
  logger.info(`queue: claim_due_messages -> ${claimed.length} due message(s) (${reason})`);
  if (claimed.length === 0) return;
  invalidateCounts();

  for (let i = 0; i < claimed.length; i += 1) {
    const outcome = await processRow(claimed[i]);
    if (outcome === 'stop' || S.shuttingDown) {
      for (let j = i + 1; j < claimed.length; j += 1) {
        await releaseRow(claimed[j], 'released: cycle stopped');
      }
      return;
    }
  }

  // A full batch suggests more may be due; loop once more. Pacing delays
  // already applied between sends keep this from bursting.
  if (claimed.length === batch && !dailyCapReached()) S.processAgain = true;
}

function triggerProcess(reason) {
  if (S.shuttingDown) return;
  if (S.processing) {
    S.processAgain = true;
    logger.info(`queue: trigger (${reason}) queued behind running cycle`);
    return;
  }
  S.processing = true;
  (async () => {
    let nextReason = reason;
    do {
      S.processAgain = false;
      try {
        await processOnce(nextReason);
      } catch (err) {
        setLastError(`queue worker error: ${describeError(err)}`);
        logger.error(`queue: worker error: ${describeError(err)}`);
      }
      logger.info(`queue: cycle finished (${nextReason})`);
      nextReason = 'follow-up';
    } while (S.processAgain && !S.shuttingDown);
  })().finally(() => {
    S.processing = false;
  });
}

// ---------------------------------------------------------------------------
// HTTP API (localhost only, x-bridge-token on every endpoint)
// ---------------------------------------------------------------------------

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'content-type': 'application/json; charset=utf-8',
    'content-length': Buffer.byteLength(body),
    'cache-control': 'no-store',
  });
  res.end(body);
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_BODY_BYTES) {
        reject(codedError('body_too_large', 'request body too large', { httpStatus: 413 }));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (chunks.length === 0) return resolve({});
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
      } catch {
        reject(codedError('invalid_json', 'request body is not valid JSON', { httpStatus: 400 }));
      }
    });
    req.on('error', reject);
  });
}

async function handleStatus(res) {
  const counts = await getCounts();
  sendJson(res, 200, {
    state: S.state,
    qr: S.qr,
    pairingCode: S.pairingCode,
    linkedNumber: S.linkedNumber,
    counts,
    runtime: { ...S.runtime },
    lastError: S.lastError,
    sentToday: S.counter?.count() ?? 0,
    dailyCap: settings().dailyCap,
  });
}

async function handlePair(req, res) {
  const body = await readJsonBody(req);
  const digits = normalizeNumber(body?.phone);
  if (!digits) {
    throw codedError('invalid_number', 'phone must be an international number', { httpStatus: 400 });
  }
  if (S.state === 'connected') {
    throw codedError('already_connected', 'whatsapp is already linked', { httpStatus: 409 });
  }
  if (!S.sock) await startSocket();
  const socketDeadline = Date.now() + 10_000;
  while (!S.sock && S.socketStarting && Date.now() < socketDeadline) {
    await sleep(250);
  }
  if (!S.sock) {
    throw codedError('socket_unavailable', 'whatsapp socket is not running yet', { httpStatus: 503 });
  }
  if (S.sock.authState?.creds?.registered) {
    throw codedError(
      'already_registered',
      'this device is already registered; wait for reconnect or log out first',
      { httpStatus: 409 },
    );
  }
  // requestPairingCode needs the socket to be connecting; wait briefly
  // for the first connecting/qr event after a fresh start.
  const deadline = Date.now() + 15_000;
  while (!S.pairingReady && Date.now() < deadline && S.sock) {
    await sleep(250);
  }
  if (!S.sock) {
    throw codedError('socket_unavailable', 'whatsapp socket closed while pairing', { httpStatus: 503 });
  }
  let code;
  try {
    code = await withTimeout(S.sock.requestPairingCode(digits), 30_000, 'pairing_timeout');
  } catch (err) {
    S.pairingCode = null;
    throw codedError('pairing_failed', `pairing code request failed: ${describeError(err)}`, {
      httpStatus: 502,
    });
  }
  S.pairingCode = String(code);
  S.state = 'needs_qr';
  logger.info('whatsapp: pairing code issued');
  sendJson(res, 200, { ok: true, pairingCode: S.pairingCode });
}

async function handleLogout(res) {
  // Detach (without closing) first so the resulting close event does not
  // race this handler, while the connection stays up for sock.logout().
  const sock = detachSocket();
  if (sock) {
    try {
      await withTimeout(Promise.resolve(sock.logout()), 5000, 'logout_timeout');
    } catch (err) {
      logger.warn(`whatsapp: logout call failed (wiping auth anyway): ${describeError(err)}`);
    }
    try { sock.end?.(undefined); } catch { /* ignore */ }
    try { sock.ws?.close?.(); } catch { /* ignore */ }
  }
  wipeAuthDir();
  S.qr = null;
  S.pairingCode = null;
  S.linkedNumber = null;
  S.state = 'needs_qr';
  S.reconnectAttempt = 0;
  setLastError(null);
  logger.info('whatsapp: logged out, auth wiped, starting fresh socket');
  await startSocket();
  sendJson(res, 200, { ok: true, state: S.state });
}

async function handleSendTest(req, res) {
  const body = await readJsonBody(req);
  const digits = normalizeNumber(body?.number);
  const text = typeof body?.text === 'string' ? body.text : '';
  if (!digits) {
    throw codedError('invalid_number', 'number must be an international number', { httpStatus: 400 });
  }
  if (text.trim().length === 0) {
    throw codedError('empty_message', 'text is required', { httpStatus: 400 });
  }
  if (text.length > MAX_TEXT_CHARS) {
    throw codedError('message_too_long', `text exceeds ${MAX_TEXT_CHARS} characters`, { httpStatus: 400 });
  }
  if (S.state !== 'connected' || !S.sock) {
    throw codedError('not_connected', 'whatsapp is not connected', { httpStatus: 409 });
  }
  // Direct send bypasses the queue but goes through the same pacing,
  // cooldown, daily-cap, and on-WhatsApp checks, and counts for today.
  let messageId;
  try {
    messageId = await withSendLock(() => performSend(digits, text));
  } catch (err) {
    const httpStatus =
      err.code === 'daily_cap' ? 429 : err.code === 'not_connected' ? 409 : err.permanent ? 422 : 502;
    throw codedError(err.code ?? 'send_failed', describeError(err), { httpStatus });
  }
  logger.info('send-test: message sent');
  sendJson(res, 200, { ok: true, messageId, sentToday: S.counter?.count() ?? 0 });
}

async function handleRequest(req, res) {
  const url = new URL(req.url ?? '/', `http://${HOST}:${PORT}`);
  const route = `${req.method} ${url.pathname}`;

  if (!S.config?.bridgeToken) {
    sendJson(res, 503, { error: 'worker_not_configured', state: S.state, lastError: S.lastError });
    return;
  }
  if (!timingSafeEqualString(req.headers['x-bridge-token'], S.config.bridgeToken)) {
    sendJson(res, 401, { error: 'unauthorized' });
    return;
  }

  switch (route) {
    case 'GET /status':
      await handleStatus(res);
      return;
    case 'GET /logs':
      sendJson(res, 200, { logs: getLogs() });
      return;
    case 'POST /pair':
      await handlePair(req, res);
      return;
    case 'POST /logout':
      await handleLogout(res);
      return;
    case 'POST /send-test':
      await handleSendTest(req, res);
      return;
    case 'POST /process-now':
      await readJsonBody(req).catch(() => ({}));
      triggerProcess('process-now');
      sendJson(res, 202, { ok: true, state: S.state });
      return;
    case 'POST /stop':
      await readJsonBody(req).catch(() => ({}));
      sendJson(res, 200, { ok: true });
      logger.info('stop requested by app');
      setTimeout(() => shutdown('stop endpoint'), 150);
      return;
    default: {
      const knownPaths = ['/status', '/logs', '/pair', '/logout', '/send-test', '/process-now', '/stop'];
      if (knownPaths.includes(url.pathname)) {
        sendJson(res, 405, { error: 'method_not_allowed' });
      } else {
        sendJson(res, 404, { error: 'not_found' });
      }
    }
  }
}

function startHttpServer() {
  const server = http.createServer((req, res) => {
    handleRequest(req, res).catch((err) => {
      const status = err.httpStatus ?? 500;
      if (status >= 500) logger.error(`http: ${req.method} ${req.url} failed: ${describeError(err)}`);
      if (!res.headersSent) {
        sendJson(res, status, { error: err.code ?? 'internal_error', message: sanitize(describeError(err)) });
      } else {
        res.end();
      }
    });
  });
  server.on('error', (err) => {
    // EADDRINUSE almost always means another worker instance is running.
    logger.error(`http: server error: ${describeError(err)}`);
    setLastError(`http server error: ${describeError(err)}`);
    if (err.code === 'EADDRINUSE') {
      logger.error('http: port already in use; another worker instance is likely running, exiting');
      process.exit(1);
    }
  });
  server.listen(PORT, HOST, () => {
    logger.info(`http: listening on ${HOST}:${PORT}`);
  });
  S.server = server;
  return server;
}

// ---------------------------------------------------------------------------
// Shutdown / boot
// ---------------------------------------------------------------------------

async function shutdown(reason) {
  if (S.shuttingDown) return;
  S.shuttingDown = true;
  logger.info(`shutting down (${reason})`);
  if (configPath) fs.unwatchFile(configPath);
  unsubscribeRealtime();
  stopSocket();
  if (S.server) {
    await Promise.race([
      new Promise((resolve) => S.server.close(resolve)),
      sleep(2000),
    ]).catch(() => {});
  }
  process.exit(0);
}

async function main() {
  logger.info(
    `starting: node=${process.version} mobile=${process.versions.mobile ?? 'none'} ` +
      `platform=${process.platform} arch=${process.arch}`,
  );

  process.on('unhandledRejection', (err) => {
    logger.error(`unhandled rejection: ${describeError(err)}`);
  });
  process.on('SIGTERM', () => shutdown('SIGTERM'));
  process.on('SIGINT', () => shutdown('SIGINT'));

  // HTTP first so Kotlin can poll /status during startup (it answers 503
  // worker_not_configured until the config loads), then load the config,
  // which starts the WhatsApp socket and Supabase session.
  startHttpServer();
  await reloadConfig('startup');
  watchConfig();

  // Self-test runs in the background; failures are non-fatal and reported
  // through /status.runtime.
  testTlsWebSocket().catch((err) => {
    S.runtime.tlsWs = `error: ${describeError(err)}`;
  });
  importBaileys().then((baileys) => {
    if (baileys && S.config && !S.sock) {
      startSocket().catch((err) => logger.error(`socket start failed: ${describeError(err)}`));
    }
  });

  setInterval(() => triggerProcess('poll'), POLL_INTERVAL_MS);
  // If the config file was missing/invalid at boot, keep retrying until
  // Kotlin writes it (watchFile normally catches this first).
  setInterval(() => {
    if (!S.config) {
      reloadConfig('retry').catch((err) =>
        logger.error(`config retry failed: ${describeError(err)}`),
      );
    }
  }, 5000);
}

main().catch((err) => {
  logger.error(`fatal startup error: ${describeError(err)}`);
  process.exit(1);
});
