// Small shared helpers. No logging of message bodies or tokens anywhere here.

export function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, Math.max(0, ms)));
}

export function randomBetween(min, max) {
  if (max <= min) return min;
  return min + Math.random() * (max - min);
}

// Normalize a user-entered phone number to international digits only.
// Accepts "+91 98765 43210", "0091-98765-43210", "(+1) 555 010 2030".
// Returns null when the result cannot be an international number
// (E.164 allows 7-15 digits and never starts with 0).
export function normalizeNumber(input) {
  if (input === null || input === undefined) return null;
  let digits = String(input).replace(/\D/g, '');
  if (digits.startsWith('00')) digits = digits.slice(2);
  if (digits.length < 7 || digits.length > 15) return null;
  if (digits.startsWith('0')) return null;
  return digits;
}

export function jidForDigits(digits) {
  return `${digits}@s.whatsapp.net`;
}

// Extract the bare number from a Baileys jid / user id, e.g.
// "919876543210:12@s.whatsapp.net" -> "919876543210".
export function numberFromJid(jid) {
  if (!jid || typeof jid !== 'string') return null;
  const local = jid.split('@')[0].split(':')[0];
  return /^\d{7,15}$/.test(local) ? local : null;
}

// Local calendar date key (device timezone) for the daily send cap.
export function todayKey(date = new Date()) {
  const y = date.getFullYear();
  const m = String(date.getMonth() + 1).padStart(2, '0');
  const d = String(date.getDate()).padStart(2, '0');
  return `${y}-${m}-${d}`;
}

// Constant-time string comparison for the bridge token. Length mismatch
// still runs a comparison over the expected value to avoid trivial timing
// signals; the endpoint is localhost-only, this is defence in depth.
export function timingSafeEqualString(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length === 0 || b.length === 0) return false;
  let diff = a.length ^ b.length;
  const len = Math.max(a.length, b.length);
  for (let i = 0; i < len; i += 1) {
    diff |= (a.charCodeAt(i % a.length) || 0) ^ (b.charCodeAt(i % b.length) || 0);
  }
  return diff === 0 && a.length === b.length;
}
