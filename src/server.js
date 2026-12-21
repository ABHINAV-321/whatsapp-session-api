import 'dotenv/config'
import Fastify from 'fastify'
import helmet from '@fastify/helmet'
import { z } from 'zod'
import { config } from './config.js'
import { logger } from './logger.js'
import { acquireInstanceLock, pool } from './db.js'
import { registerSecurityHooks } from './auth.js'
import { SendQueue } from './queue.js'
import { WebhookDispatcher } from './webhook.js'
import { WhatsAppManager } from './wa.js'

const recipient = z.string().trim().regex(/^\d{7,15}$/, 'must be digits with country code, no + or spaces')

const sendSchema = z.object({
  to: recipient,
  text: z.string().trim().min(1).max(4096)
}).strict()

const mediaSchema = z.object({
  to: recipient,
  url: z.url().optional(),
  base64: z.string().min(1).optional(),
  text: z.string().max(1024).optional(),
  mediaType: z.enum(['image', 'video', 'document', 'audio']).default('image')
}).strict().refine(body => Boolean(body.url) !== Boolean(body.base64), {
  message: 'provide exactly one of url or base64'
})

function parseOrThrow(schema, value) {
  const result = schema.safeParse(value)
  if (!result.success) {
    const err = new Error('invalid request body')
    err.statusCode = 400
    throw err
  }
  return result.data
}

const app = Fastify({
  logger: false, // custom, redacted request logging below
  bodyLimit: config.bodyLimitBytes,
  trustProxy: config.trustProxy,
  disableRequestLogging: true,
  ignoreTrailingSlash: true
})

await app.register(helmet, {
  contentSecurityPolicy: false, // JSON API, no HTML
  crossOriginResourcePolicy: false // allow the QR PNG to be embedded by clients
})
registerSecurityHooks(app, config, logger)

app.addHook('onResponse', async (request, reply) => {
  logger.info({
    method: request.method,
    // Route pattern only — never log full URLs or query strings.
    path: request.routeOptions?.url ?? request.url.split('?')[0],
    statusCode: reply.statusCode,
    durationMs: Math.round(reply.elapsedTime),
    ip: request.ip,
    apiKeyId: request.apiKeyId ?? null
  }, 'request completed')
})

const queue = new SendQueue({
  minDelayMs: config.sendMinDelayMs,
  maxDelayMs: config.sendMaxDelayMs,
  cooldownMs: config.recipientCooldownMs,
  maxSize: config.sendQueueMax
})
const webhook = new WebhookDispatcher({ url: config.webhookUrl, secret: config.webhookSecret, logger })
const wa = new WhatsAppManager({ config, pool, queue, webhook, logger })

app.get('/health', async () => ({ ok: true }))

app.get('/status', async () => wa.status())

app.get('/qr', async (request, reply) => {
  const format = request.query?.format === 'png' ? 'png' : 'dataurl'
  const qr = await wa.getQr(format)
  if (!qr) return reply.code(404).send({ error: 'QR code is not available' })
  reply.header('Cache-Control', 'no-store')
  if (format === 'png') return reply.type('image/png').send(qr.buffer)
  return { dataUrl: qr.dataUrl, generatedAt: qr.generatedAt ? new Date(qr.generatedAt).toISOString() : null }
})

app.post('/send', async (request, reply) => {
  const body = parseOrThrow(sendSchema, request.body)
  const result = await wa.sendText(body.to, body.text)
  return reply.code(200).send({ ok: true, id: result.id })
})

app.post('/send-media', async (request, reply) => {
  const body = parseOrThrow(mediaSchema, request.body)
  const result = await wa.sendMedia({
    to: body.to,
    text: body.text,
    url: body.url,
    base64: body.base64,
    mediaType: body.mediaType
  })
  return reply.code(200).send({ ok: true, id: result.id })
})

app.post('/logout', async () => {
  await wa.logout()
  return { ok: true, state: 'awaiting_qr' }
})

app.setNotFoundHandler(async (_request, reply) => reply.code(404).send({ error: 'Not Found' }))

app.setErrorHandler((err, request, reply) => {
  // Full error, including stack, stays on the server only.
  logger.error({
    err,
    path: request.routeOptions?.url ?? request.url.split('?')[0],
    apiKeyId: request.apiKeyId ?? null
  }, 'request failed')

  let status = Number(err.statusCode)
  if (!Number.isInteger(status) || status < 400 || status > 599) status = 500
  if (err.code === 'FST_ERR_CTP_BODY_TOO_LARGE') status = 413

  const publicErrors = {
    400: 'Bad Request',
    401: 'Unauthorized',
    403: 'Forbidden',
    404: 'Not Found',
    413: 'Payload Too Large',
    429: 'Too Many Requests',
    500: 'Internal Server Error',
    502: 'Bad Gateway',
    503: 'Service Unavailable',
    504: 'Gateway Timeout'
  }
  reply.code(status).send({ error: publicErrors[status] ?? 'Internal Server Error' })
})

let releaseLock = null
let shuttingDown = false

async function shutdown(signal) {
  if (shuttingDown) return
  shuttingDown = true
  logger.info({ signal }, 'shutting down')
  const force = setTimeout(() => {
    logger.fatal('graceful shutdown timed out; forcing exit')
    process.exit(1)
  }, 12000)
  force.unref?.()
  try {
    await app.close()
    wa.stop()
    if (releaseLock) await releaseLock()
    await pool.end()
    clearTimeout(force)
    process.exit(0)
  } catch (err) {
    logger.error({ err }, 'error during shutdown')
    process.exit(1)
  }
}

process.on('SIGTERM', () => shutdown('SIGTERM'))
process.on('SIGINT', () => shutdown('SIGINT'))
process.on('unhandledRejection', reason => {
  logger.error({ err: reason }, 'unhandled rejection')
})
process.on('uncaughtException', err => {
  logger.fatal({ err }, 'uncaught exception')
  shutdown('uncaughtException')
})

try {
  releaseLock = await acquireInstanceLock(`wa-session:${config.sessionName}`)
  if (!releaseLock) {
    logger.fatal({ session: config.sessionName }, 'another instance already holds this session; exiting')
    process.exit(1)
  }
  logger.info({ session: config.sessionName, host: config.host, port: config.port }, 'api listening')
  await app.listen({ host: config.host, port: config.port })
  await wa.start()
} catch (err) {
  logger.fatal({ err }, 'startup failed')
  await shutdown('startup failure')
}
