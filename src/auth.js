import { createHash, timingSafeEqual } from 'node:crypto'

const PUBLIC_PATHS = new Set(['/health'])

/** Short, non-reversible identifier used in logs and rate-limit buckets. */
export function keyId(key) {
  return createHash('sha256').update(key, 'utf8').digest('hex').slice(0, 16)
}

/**
 * Compare against every configured key with timingSafeEqual. Equal-length
 * buffers only; we do not stop early on a match to avoid leaking key position.
 */
export function verifyApiKey(provided, keyBuffers) {
  if (typeof provided !== 'string' || provided.length === 0 || provided.length > 512) return false
  const candidate = Buffer.from(provided, 'utf8')
  let matched = false
  for (const expected of keyBuffers) {
    if (candidate.length !== expected.length) continue
    if (timingSafeEqual(candidate, expected)) matched = true
  }
  return matched
}

class RateLimiter {
  constructor(max, windowMs) {
    this.max = max
    this.windowMs = windowMs
    this.buckets = new Map()
    const timer = setInterval(() => {
      const cutoff = Date.now() - this.windowMs
      for (const [key, hits] of this.buckets) {
        const fresh = hits.filter(t => t > cutoff)
        if (fresh.length) this.buckets.set(key, fresh)
        else this.buckets.delete(key)
      }
    }, Math.min(this.windowMs, 60000))
    timer.unref?.()
  }

  check(key) {
    const now = Date.now()
    const cutoff = now - this.windowMs
    const hits = (this.buckets.get(key) ?? []).filter(t => t > cutoff)
    if (hits.length >= this.max) {
      this.buckets.set(key, hits)
      return { allowed: false, retryAfterMs: Math.max(1, hits[0] + this.windowMs - now) }
    }
    hits.push(now)
    this.buckets.set(key, hits)
    return { allowed: true }
  }
}

/** Register CORS, authentication and rate-limit hooks. Order matters. */
export function registerSecurityHooks(app, config, logger) {
  const keyBuffers = config.apiKeys.map(key => Buffer.from(key, 'utf8'))
  const byKey = new RateLimiter(config.rateLimitMax, config.rateLimitWindowMs)
  const byIp = new RateLimiter(config.rateLimitMax, config.rateLimitWindowMs)
  const allowedOrigins = new Set(config.allowedOrigins)

  // CORS off by default. Preflights are answered without an API key (browsers
  // do not send credentials on OPTIONS) but only for allowlisted origins.
  app.addHook('onRequest', async (request, reply) => {
    if (request.method === 'OPTIONS') {
      const origin = request.headers.origin
      if (origin && (allowedOrigins.has(origin) || allowedOrigins.has('*'))) {
        reply.header('Access-Control-Allow-Origin', allowedOrigins.has('*') ? '*' : origin)
        reply.header('Access-Control-Allow-Headers', 'content-type, x-api-key')
        reply.header('Access-Control-Allow-Methods', 'GET, POST, OPTIONS')
        reply.header('Vary', 'Origin')
      }
      return reply.code(204).send()
    }

    const origin = request.headers.origin
    if (origin && allowedOrigins.size && (allowedOrigins.has(origin) || allowedOrigins.has('*'))) {
      reply.header('Access-Control-Allow-Origin', allowedOrigins.has('*') ? '*' : origin)
      reply.header('Vary', 'Origin')
    }
  })

  app.addHook('onRequest', async (request, reply) => {
    if (PUBLIC_PATHS.has(request.routeOptions?.url ?? request.url.split('?')[0])) return

    const presented = request.headers['x-api-key']
    if (!verifyApiKey(presented, keyBuffers)) {
      // Only a hash prefix is logged; the key itself never touches a log line.
      logger.warn({ ip: request.ip, keyId: typeof presented === 'string' ? keyId(presented) : 'none' }, 'rejected request: bad api key')
      return reply.code(401).send({ error: 'Unauthorized' })
    }
    request.apiKeyId = keyId(presented)

    const keyCheck = byKey.check(request.apiKeyId)
    const ipCheck = byIp.check(request.ip)
    const blocked = !keyCheck.allowed || !ipCheck.allowed
    if (blocked) {
      const retryAfterMs = Math.max(keyCheck.retryAfterMs ?? 0, ipCheck.retryAfterMs ?? 0)
      reply.header('Retry-After', String(Math.ceil(retryAfterMs / 1000)))
      logger.warn({ ip: request.ip, apiKeyId: request.apiKeyId }, 'rate limit exceeded')
      return reply.code(429).send({ error: 'Too Many Requests' })
    }
  })
}
