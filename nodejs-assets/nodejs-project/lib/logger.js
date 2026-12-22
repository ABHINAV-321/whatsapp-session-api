// Ring-buffer logger with sanitization.
//
// Hard rule for the whole worker: never log message bodies, auth tokens,
// the bridge token, or full phone numbers. Callers must not pass bodies at
// all; this module additionally scrubs known secrets, JWT-shaped strings,
// and long digit runs (phone numbers / jids) from anything it is given, so
// an accidental log line cannot leak them through GET /logs or stdout.

const MAX_ENTRIES = 200;
const MAX_MESSAGE_CHARS = 500;

const entries = [];
let knownSecrets = [];

export function setKnownSecrets(secrets) {
  knownSecrets = (secrets ?? []).filter(
    (s) => typeof s === 'string' && s.length >= 8,
  );
}

export function sanitize(value) {
  let text = typeof value === 'string' ? value : String(value ?? '');
  for (const secret of knownSecrets) {
    text = text.split(secret).join('[redacted]');
  }
  // JWT-shaped strings (Supabase access/refresh tokens, anon key).
  text = text.replace(
    /eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{4,}/g,
    '[redacted-jwt]',
  );
  // Long digit runs: phone numbers and WhatsApp jid local parts.
  text = text.replace(/\d{7,}/g, (run) => `${run.slice(0, 2)}***${run.slice(-2)}`);
  if (text.length > MAX_MESSAGE_CHARS) {
    text = `${text.slice(0, MAX_MESSAGE_CHARS)}…`;
  }
  return text;
}

function log(level, message) {
  const entry = {
    ts: new Date().toISOString(),
    level,
    msg: sanitize(message),
  };
  entries.push(entry);
  if (entries.length > MAX_ENTRIES) entries.splice(0, entries.length - MAX_ENTRIES);
  // stdout goes to the Android log capture; keep it one line per entry.
  const line = `[wa-bridge] ${entry.ts} ${level} ${entry.msg}`;
  if (level === 'error') console.error(line);
  else console.log(line);
  return entry;
}

export const logger = {
  info: (message) => log('info', message),
  warn: (message) => log('warn', message),
  error: (message) => log('error', message),
};

export function getLogs() {
  return entries.slice();
}

// Short, safe description of an error: message only, sanitized, no stack
// (stacks can embed file paths and, via some libraries, request payloads).
export function describeError(err) {
  if (!err) return 'unknown error';
  const raw = err instanceof Error ? err.message : String(err);
  return sanitize(raw || err.name || 'unknown error');
}
