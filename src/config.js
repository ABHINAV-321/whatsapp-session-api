// All configuration is read once at boot. Missing required values fail fast so
// PM2 restart loops surface a clear configuration error instead of a half-started app.

function str(name, fallback = '') {
  const value = process.env[name]
  return value === undefined || value === '' ? fallback : value.trim()
}

function int(name, fallback, min, max) {
  const raw = str(name, String(fallback))
  const value = Number(raw)
  if (!Number.isInteger(value) || value < min || value > max) {
    throw new Error(`${name} must be an integer between ${min} and ${max} (got ${JSON.stringify(raw)})`)
  }
  return value
}

function list(value) {
  return value.split(',').map(item => item.trim()).filter(Boolean)
}

const databaseUrl = str('DATABASE_URL')
if (!/^postgres(?:ql)?:\/\//i.test(databaseUrl)) {
  throw new Error('DATABASE_URL is required and must be a postgresql:// connection string')
}

const apiKeys = list(str('API_KEYS'))
if (apiKeys.length === 0) {
  throw new Error('API_KEYS is required: provide at least one comma-separated key')
}

const webhookUrl = str('WEBHOOK_URL')
const webhookSecret = str('WEBHOOK_SECRET')
if (webhookUrl && !webhookSecret) {
  throw new Error('WEBHOOK_SECRET is required when WEBHOOK_URL is set')
}
if (webhookUrl && !/^https:\/\//i.test(webhookUrl)) {
  throw new Error('WEBHOOK_URL must be an https:// URL')
}

const sessionName = str('SESSION_NAME', 'primary')
if (!/^[A-Za-z0-9._-]{1,64}$/.test(sessionName)) {
  throw new Error('SESSION_NAME may only contain letters, digits, dot, underscore and dash')
}

const sendMinDelayMs = int('SEND_MIN_DELAY_MS', 1200, 0, 30000)
const sendMaxDelayMs = int('SEND_MAX_DELAY_MS', 3000, 0, 60000)
if (sendMaxDelayMs < sendMinDelayMs) {
  throw new Error('SEND_MAX_DELAY_MS must be >= SEND_MIN_DELAY_MS')
}

export const config = Object.freeze({
  databaseUrl,
  apiKeys,
  port: int('PORT', 3000, 1, 65535),
  host: str('HOST', '127.0.0.1'),
  // Only trust X-Forwarded-* from the local reverse proxy (Caddy / cloudflared).
  trustProxy: str('TRUST_PROXY', '127.0.0.1'),
  sessionName,
  logLevel: str('LOG_LEVEL', 'info'),

  rateLimitMax: int('RATE_LIMIT_MAX', 30, 1, 10000),
  rateLimitWindowMs: int('RATE_LIMIT_WINDOW_MS', 60000, 1000, 3600000),
  recipientCooldownMs: int('RECIPIENT_COOLDOWN_MS', 10000, 0, 3600000),
  sendMinDelayMs,
  sendMaxDelayMs,
  sendQueueMax: int('SEND_QUEUE_MAX', 100, 1, 10000),
  bodyLimitBytes: int('BODY_LIMIT_BYTES', 262144, 1024, 10 * 1024 * 1024),

  webhookUrl,
  webhookSecret,
  allowedOrigins: list(str('ALLOWED_ORIGINS')),
  mediaAllowedHosts: list(str('MEDIA_ALLOWED_HOSTS')).map(h => h.toLowerCase())
})
