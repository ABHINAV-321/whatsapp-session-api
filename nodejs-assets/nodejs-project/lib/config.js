// Config file handling.
//
// The Android (Kotlin) side owns sign-in. It writes a JSON config file into
// the app-private directory and passes its path as argv[2]:
//
// {
//   "supabaseUrl": "https://<ref>.supabase.co",
//   "supabaseAnonKey": "<anon key>",
//   "accessToken": "<supabase access token>",
//   "refreshToken": "<supabase refresh token>",
//   "bridgeToken": "<random token for the localhost HTTP API>",
//   "dataDir": "/data/data/<app>/files/wa-bridge",
//   "settings": {
//     "delayMinSec": 2,
//     "delayMaxSec": 6,
//     "dailyCap": 100,
//     "maxAgeHours": 24,
//     "perRecipientCooldownSec": 60
//   }
// }
//
// The worker only reads this file; it never writes tokens back into it.
// Kotlin may rewrite it at any time (new login, changed settings); main.js
// watches the mtime and reloads.

import fs from 'node:fs';
import path from 'node:path';

export const DEFAULT_SETTINGS = Object.freeze({
  delayMinSec: 2,
  delayMaxSec: 6,
  // 0 (or negative / missing handled by defaults) means "no daily cap"
  // only when explicitly set to 0 by the app; see sanitizeSettings.
  dailyCap: 100,
  maxAgeHours: 24,
  perRecipientCooldownSec: 60,
});

function clampNumber(value, fallback, min, max) {
  const n = typeof value === 'number' ? value : Number(value);
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, n));
}

export function sanitizeSettings(raw) {
  const s = raw && typeof raw === 'object' ? raw : {};
  const delayMinSec = clampNumber(s.delayMinSec, DEFAULT_SETTINGS.delayMinSec, 0, 3600);
  let delayMaxSec = clampNumber(s.delayMaxSec, DEFAULT_SETTINGS.delayMaxSec, 0, 3600);
  if (delayMaxSec < delayMinSec) delayMaxSec = delayMinSec;

  // dailyCap: missing/invalid -> default cap. Explicit 0 -> unlimited.
  let dailyCap = DEFAULT_SETTINGS.dailyCap;
  if (s.dailyCap !== undefined && s.dailyCap !== null && Number.isFinite(Number(s.dailyCap))) {
    dailyCap = Math.floor(Number(s.dailyCap));
    if (dailyCap < 0) dailyCap = 0;
    if (dailyCap > 100000) dailyCap = 100000;
  }

  return {
    delayMinSec,
    delayMaxSec,
    dailyCap,
    maxAgeHours: clampNumber(s.maxAgeHours, DEFAULT_SETTINGS.maxAgeHours, 1, 24 * 30),
    perRecipientCooldownSec: clampNumber(
      s.perRecipientCooldownSec,
      DEFAULT_SETTINGS.perRecipientCooldownSec,
      0,
      24 * 3600,
    ),
  };
}

function requireString(obj, key) {
  const value = obj?.[key];
  return typeof value === 'string' && value.trim().length > 0 ? value.trim() : null;
}

// Parse and validate raw config JSON. Returns { config } or { error }.
// Error strings never include config values (they contain tokens).
export function parseConfig(rawText) {
  let raw;
  try {
    raw = JSON.parse(rawText);
  } catch {
    return { error: 'config file is not valid JSON' };
  }
  if (!raw || typeof raw !== 'object') return { error: 'config file is not a JSON object' };

  const supabaseUrl = requireString(raw, 'supabaseUrl');
  const supabaseAnonKey = requireString(raw, 'supabaseAnonKey');
  const accessToken = requireString(raw, 'accessToken');
  const refreshToken = requireString(raw, 'refreshToken');
  const bridgeToken = requireString(raw, 'bridgeToken');
  const dataDir = requireString(raw, 'dataDir');
  // Optional in older config files; main.js verifies the real session
  // email via Supabase getUser() before claiming either way.
  const userEmail = (
    requireString(raw, 'userEmail') ||
    requireString(raw, 'email') ||
    requireString(raw.auth, 'email') ||
    ''
  ).toLowerCase();

  const missing = [];
  if (!supabaseUrl) missing.push('supabaseUrl');
  if (!supabaseAnonKey) missing.push('supabaseAnonKey');
  if (!accessToken) missing.push('accessToken');
  if (!refreshToken) missing.push('refreshToken');
  if (!bridgeToken) missing.push('bridgeToken');
  if (!dataDir) missing.push('dataDir');
  if (missing.length > 0) return { error: `config missing fields: ${missing.join(', ')}` };

  let parsedUrl;
  try {
    parsedUrl = new URL(supabaseUrl);
  } catch {
    return { error: 'config supabaseUrl is not a valid URL' };
  }
  if (parsedUrl.protocol !== 'https:' && parsedUrl.hostname !== 'localhost' && parsedUrl.hostname !== '127.0.0.1') {
    return { error: 'config supabaseUrl must use https' };
  }
  if (!path.isAbsolute(dataDir)) return { error: 'config dataDir must be an absolute path' };

  return {
    config: {
      supabaseUrl: supabaseUrl.replace(/\/+$/, ''),
      supabaseAnonKey,
      accessToken,
      refreshToken,
      bridgeToken,
      dataDir,
      userEmail,
      settings: sanitizeSettings(raw.settings),
    },
  };
}

export function readConfigFile(configPath) {
  let stat;
  try {
    stat = fs.statSync(configPath);
  } catch {
    return { error: 'config file not found', mtimeMs: null };
  }
  let text;
  try {
    text = fs.readFileSync(configPath, 'utf8');
  } catch {
    return { error: 'config file could not be read', mtimeMs: stat.mtimeMs };
  }
  const parsed = parseConfig(text);
  return { ...parsed, mtimeMs: stat.mtimeMs };
}
