import { createHmac } from 'node:crypto'

/**
 * Best-effort outgoing webhook. Failures are logged but never affect message
 * sending or the HTTP response.
 *
 * Signature: x-webhook-signature = 'sha256=' + HMAC_SHA256(secret, `${timestamp}.${rawBody}`)
 * The timestamp is also sent as x-webhook-timestamp so receivers can reject
 * old deliveries.
 */
export class WebhookDispatcher {
  constructor({ url, secret, logger }) {
    this.url = url
    this.secret = secret
    this.logger = logger
  }

  get enabled() {
    return Boolean(this.url)
  }

  async send(event, data) {
    if (!this.url) return
    const timestamp = String(Date.now())
    const body = JSON.stringify({ event, timestamp: Number(timestamp), data })
    const signature = createHmac('sha256', this.secret).update(`${timestamp}.${body}`).digest('hex')

    try {
      const response = await fetch(this.url, {
        method: 'POST',
        headers: {
          'content-type': 'application/json',
          'x-webhook-event': event,
          'x-webhook-timestamp': timestamp,
          'x-webhook-signature': `sha256=${signature}`,
          'user-agent': 'whatsapp-session-api/1.0'
        },
        body,
        signal: AbortSignal.timeout(5000)
      })
      if (!response.ok) {
        this.logger.warn({ status: response.status, event }, 'webhook returned non-2xx')
      }
    } catch (err) {
      this.logger.warn({ err, event }, 'webhook delivery failed')
    }
  }
}
