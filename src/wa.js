import { isIP } from 'node:net'
import QRCode from 'qrcode'
import {
  Browsers,
  DisconnectReason,
  fetchLatestBaileysVersion,
  makeWASocket
} from '@whiskeysockets/baileys'
import { clearSession, usePgAuthState } from './pgAuth.js'

const FALLBACK_VERSION = [2, 3000, 1058448691]

// These reasons will not heal by reconnecting with the same credentials.
const DO_NOT_RECONNECT = new Set([
  DisconnectReason.connectionReplaced, // session taken over by another device
  DisconnectReason.restartRequired,
  DisconnectReason.multideviceMismatch,
  DisconnectReason.forbidden
])

export class NotConnectedError extends Error {
  constructor(message = 'WhatsApp is not connected') {
    super(message)
    this.statusCode = 503
  }
}

export class InvalidRecipientError extends Error {
  constructor(message = 'invalid recipient number') {
    super(message)
    this.statusCode = 400
  }
}

export class RecipientNotFoundError extends Error {
  constructor() {
    super('recipient is not on WhatsApp')
    this.statusCode = 404
  }
}

export class InvalidMediaError extends Error {
  constructor(message = 'invalid media') {
    super(message)
    this.statusCode = 400
  }
}

function withTimeout(promise, ms, message) {
  let timer
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error(message)), ms)
    timer.unref?.()
  })
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer))
}

function isPrivateHost(hostname) {
  const host = hostname.toLowerCase().replace(/^\[|\]$/g, '')
  if (host === 'localhost' || host.endsWith('.localhost') || host.endsWith('.local') || host.endsWith('.internal')) return true
  const version = isIP(host)
  if (version === 4) {
    const parts = host.split('.').map(Number)
    const [a, b] = parts
    return a === 0 || a === 10 || a === 127 ||
      (a === 169 && b === 254) || (a === 172 && b >= 16 && b <= 31) ||
      (a === 192 && b === 168) || (a === 100 && b >= 64 && b <= 127) ||
      (a === 192 && b === 0) || (a === 198 && (b === 18 || b === 19)) || a >= 224
  }
  if (version === 6) {
    const h = host.split('%')[0].toLowerCase()
    return h === '::1' || h.startsWith('fe80') || h.startsWith('fc') || h.startsWith('fd') || h.startsWith('::ffff:')
  }
  return false
}

export class WhatsAppManager {
  constructor({ config, pool, queue, webhook, logger }) {
    this.config = config
    this.pool = pool
    this.queue = queue
    this.webhook = webhook
    this.logger = logger

    this.sock = null
    this.authRef = null
    this.generation = 0
    this.state = 'idle'
    this.qrString = null
    this.qrDataUrl = null
    this.qrGeneratedAt = null
    this.attempts = 0
    this.lastConnectedAt = null
    this.reconnectTimer = null
    this.shuttingDown = false
  }

  get isOpen() {
    return this.state === 'open' && Boolean(this.sock?.user?.id)
  }

  status() {
    return {
      state: this.state,
      connected: this.isOpen,
      number: this.sock?.user?.id ?? null,
      qrAvailable: Boolean(this.qrString),
      reconnectAttempts: this.attempts,
      lastConnectedAt: this.lastConnectedAt ? new Date(this.lastConnectedAt).toISOString() : null
    }
  }

  async start() {
    await this.#connect()
  }

  async #connect() {
    if (this.shuttingDown) return
    const generation = ++this.generation

    if (!this.authRef) {
      const { state, saveCreds } = await usePgAuthState(this.config.sessionName, this.pool, this.logger)
      this.authRef = { state, saveCreds }
    }
    const ref = this.authRef

    let version = FALLBACK_VERSION
    try {
      const latest = await fetchLatestBaileysVersion()
      if (latest?.version?.length === 3) version = latest.version
      else this.logger.warn({ error: latest?.error }, 'could not determine latest WhatsApp version; using fallback')
    } catch (err) {
      this.logger.warn({ err }, 'version lookup failed; using fallback version')
    }

    const sock = makeWASocket({
      version,
      auth: ref.state,
      logger: this.logger.child({ module: 'baileys' }, { level: this.config.logLevel === 'debug' ? 'debug' : 'warn' }),
      browser: Browsers.ubuntu('Chrome'),
      // Lower presence/chatter footprint on a low-memory VM.
      markOnlineOnConnect: false,
      syncFullHistory: false,
      shouldSyncHistoryMessage: () => false,
      generateHighQualityLinkPreview: false,
      keepAliveIntervalMs: 15000,
      connectTimeoutMs: 20000,
      defaultQueryTimeoutMs: 20000,
      retryRequestDelayMs: 250,
      getMessage: async () => undefined
    })
    this.sock = sock
    this.state = 'connecting'

    sock.ev.on('creds.update', () => {
      // A stale socket may still emit creds after a logout; never let it write
      // an old identity back into a freshly cleared session.
      if (this.authRef !== ref) return
      ref.saveCreds().catch(err => this.logger.error({ err }, 'failed to persist creds'))
    })

    sock.ev.on('connection.update', update => {
      this.#onConnectionUpdate(update, generation).catch(err => {
        this.logger.error({ err }, 'error handling connection.update')
      })
    })

    sock.ev.on('messages.upsert', ({ messages, type }) => {
      if (type !== 'notify' || !this.webhook.enabled) return
      for (const message of messages ?? []) {
        if (message.key?.fromMe || !message.message) continue
        const text = message.message.conversation ??
          message.message.extendedTextMessage?.text ??
          message.message.imageMessage?.caption ?? null
        this.webhook.send('message', {
          id: message.key?.id ?? null,
          from: message.key?.remoteJid ?? null,
          timestamp: Number(message.messageTimestamp ?? 0),
          text
        }).catch(() => {})
      }
    })
  }

  async #onConnectionUpdate(update, generation) {
    if (generation !== this.generation) return
    const { connection, qr, lastDisconnect } = update

    if (qr) {
      this.qrString = qr
      this.qrDataUrl = null
      this.qrGeneratedAt = Date.now()
      this.logger.info('new QR available at GET /qr')
    }

    if (connection === 'connecting') this.state = 'connecting'
    if (connection === 'open') {
      this.state = 'open'
      this.qrString = null
      this.qrDataUrl = null
      this.attempts = 0
      this.lastConnectedAt = Date.now()
      this.logger.info({ number: this.sock?.user?.id ?? null }, 'WhatsApp connected')
      return
    }
    if (connection !== 'close') return

    this.state = 'closed'
    this.sock = null

    const error = lastDisconnect?.error
    const statusCode = error?.output?.statusCode ?? error?.statusCode ?? lastDisconnect?.statusCode
    this.logger.warn({ statusCode, initiatedBy: lastDisconnect?.initiatedBy }, 'WhatsApp connection closed')

    if (statusCode === DisconnectReason.loggedOut) {
      // Device was unlinked (or logged out locally). Discard everything and
      // create a brand-new auth state so a fresh QR is generated.
      await this.#resetSession()
      this.#scheduleReconnect(this.generation)
      return
    }
    if (this.shuttingDown) return
    if (DO_NOT_RECONNECT.has(statusCode)) {
      this.state = 'stopped'
      this.logger.error({ statusCode }, 'session cannot be resumed; manual intervention required')
      return
    }
    this.#scheduleReconnect(generation)
  }

  async #resetSession() {
    // Invalidate listeners/creds writes from the old socket first, then wipe.
    this.authRef = null
    this.generation += 1
    this.sock = null
    this.qrString = null
    this.qrDataUrl = null
    this.qrGeneratedAt = null
    this.state = 'awaiting_qr'
    await clearSession(this.config.sessionName, this.pool)
  }

  #scheduleReconnect(generation) {
    if (this.reconnectTimer || this.shuttingDown) return
    this.attempts += 1
    const backoff = Math.min(60000, 2000 * 2 ** (this.attempts - 1))
    const delay = backoff + Math.floor(Math.random() * 1000)
    this.state = 'reconnecting'
    this.logger.info({ attempt: this.attempts, delayMs: delay }, 'scheduling reconnect')

    this.reconnectTimer = setTimeout(async () => {
      this.reconnectTimer = null
      if (this.shuttingDown || generation !== this.generation) return
      try {
        await this.#connect()
      } catch (err) {
        this.logger.error({ err }, 'reconnect failed')
        this.#scheduleReconnect(generation)
      }
    }, delay)
    this.reconnectTimer.unref?.()
  }

  async #resolveRecipient(sock, to) {
    const digits = String(to ?? '').trim()
    if (!/^\d{7,15}$/.test(digits)) throw new InvalidRecipientError()
    let result
    try {
      result = await sock.onWhatsApp(digits)
    } catch (err) {
      this.logger.error({ err }, 'onWhatsApp lookup failed')
      throw new NotConnectedError('recipient lookup failed')
    }
    if (!Array.isArray(result) || !result.some(entry => entry?.exists)) {
      throw new RecipientNotFoundError()
    }
    return result.find(entry => entry.exists).jid
  }

  #assertConnected() {
    const sock = this.sock
    if (!sock || !this.isOpen) throw new NotConnectedError()
    return sock
  }

  async sendText(to, text) {
    const sock = this.#assertConnected()
    const jid = await this.#resolveRecipient(sock, to)
    const result = await this.queue.enqueue(async () => {
      if (this.sock !== sock || !this.isOpen) throw new NotConnectedError('connection changed during send')
      return sock.sendMessage(jid, { text })
    }, { cooldownKey: jid })
    return { id: result?.key?.id ?? null, jid }
  }

  async sendMedia({ to, text: caption, url, base64, mediaType = 'image' }) {
    const sock = this.#assertConnected()
    const jid = await this.#resolveRecipient(sock, to)

    let content
    let mimetype
    if (base64) {
      const match = /^data:([^;,]+);base64,([A-Za-z0-9+/=\s]+)$/.exec(base64)
      if (!match) throw new InvalidMediaError('invalid base64 data URL')
      mimetype = match[1]
      content = Buffer.from(match[2].replace(/\s/g, ''), 'base64')
      if (!content.length || content.length > 8 * 1024 * 1024) throw new InvalidMediaError('invalid media size')
    } else if (url) {
      let parsed
      try {
        parsed = new URL(url)
      } catch {
        throw new InvalidMediaError('invalid media URL')
      }
      if (parsed.protocol !== 'https:') throw new InvalidMediaError('media URL must be https')
      if (this.config.mediaAllowedHosts.length &&
          !this.config.mediaAllowedHosts.includes(parsed.hostname.toLowerCase())) {
        throw new InvalidMediaError('media host is not allowed')
      }
      // Literal private/loopback hosts are blocked; DNS rebinding is out of
      // scope here, which is why MEDIA_ALLOWED_HOSTS is recommended.
      if (isPrivateHost(parsed.hostname)) throw new InvalidMediaError('media host is not public')
      let response
      try {
        response = await fetch(parsed, { signal: AbortSignal.timeout(10000), redirect: 'error' })
      } catch {
        throw new InvalidMediaError('media download failed')
      }
      if (!response.ok) throw new InvalidMediaError('media download failed')
      mimetype = response.headers.get('content-type')?.split(';')[0] ?? ''
      content = Buffer.from(await response.arrayBuffer())
      if (!content.length || content.length > 8 * 1024 * 1024) throw new InvalidMediaError('invalid media size')
    } else {
      throw new InvalidMediaError('url or base64 is required')
    }

    const message = {
      [mediaType]: content,
      ...(caption && mediaType !== 'audio' ? { caption } : {}),
      ...(mediaType === 'document' ? { fileName: `file.${mimetype.split('/')[1] ?? 'bin'}`, mimetype } : {})
    }

    const result = await this.queue.enqueue(async () => {
      if (this.sock !== sock || !this.isOpen) throw new NotConnectedError('connection changed during send')
      return sock.sendMessage(jid, message)
    }, { cooldownKey: jid })
    return { id: result?.key?.id ?? null, jid }
  }

  async getQr(format = 'dataurl') {
    if (!this.qrString) return null
    if (!this.qrDataUrl) {
      this.qrDataUrl = await QRCode.toDataURL(this.qrString, { errorCorrectionLevel: 'M', margin: 1, width: 512 })
    }
    if (format === 'png') {
      return {
        buffer: Buffer.from(this.qrDataUrl.slice(this.qrDataUrl.indexOf(',') + 1), 'base64'),
        generatedAt: this.qrGeneratedAt
      }
    }
    return { dataUrl: this.qrDataUrl, generatedAt: this.qrGeneratedAt }
  }

  async logout() {
    const sock = this.sock
    if (sock) {
      try {
        await withTimeout(sock.logout(), 5000, 'logout timed out')
      } catch (err) {
        this.logger.warn({ err }, 'sock.logout failed; clearing session anyway')
      }
    }
    await this.#resetSession()
    clearTimeout(this.reconnectTimer)
    this.reconnectTimer = null
    try {
      sock?.ev?.removeAllListeners()
    } catch {}
    await this.#connect()
    return { ok: true }
  }

  stop() {
    this.shuttingDown = true
    clearTimeout(this.reconnectTimer)
    this.reconnectTimer = null
    this.generation += 1
    const sock = this.sock
    this.sock = null
    this.state = 'closed'
    if (sock) {
      try {
        sock.ev.removeAllListeners()
        sock.end(new Error('server shutdown'))
      } catch (err) {
        this.logger.debug({ err }, 'error while ending socket')
      }
    }
    this.queue.close()
  }
}
