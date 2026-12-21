export class CooldownError extends Error {
  constructor(retryAfterMs) {
    super('recipient is in cooldown')
    this.name = 'CooldownError'
    this.statusCode = 429
    this.retryAfterMs = retryAfterMs
  }
}

export class QueueFullError extends Error {
  constructor() {
    super('send queue is full')
    this.name = 'QueueFullError'
    this.statusCode = 503
  }
}

const sleep = ms => new Promise(resolve => {
  if (ms <= 0) return resolve()
  const timer = setTimeout(resolve, ms)
  timer.unref?.()
})

function withTimeout(promise, ms, message) {
  let timer
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error(message)), ms)
    timer.unref?.()
  })
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer))
}

/**
 * Serialises outgoing sends. Every job waits a random interval first so two
 * messages never leave back-to-back, and a per-recipient cooldown throttles
 * repeated sends to the same number.
 */
export class SendQueue {
  constructor({ minDelayMs, maxDelayMs, cooldownMs, maxSize, jobTimeoutMs = 30000 }) {
    this.minDelayMs = minDelayMs
    this.maxDelayMs = maxDelayMs
    this.cooldownMs = cooldownMs
    this.maxSize = maxSize
    this.jobTimeoutMs = jobTimeoutMs
    this.tail = Promise.resolve()
    this.pending = 0
    this.lastSent = new Map()
    this.closed = false

    // Bound memory even if a bot cycles through millions of recipients.
    this.sweeper = setInterval(() => {
      const cutoff = Date.now() - this.cooldownMs
      for (const [recipient, at] of this.lastSent) {
        if (at < cutoff) this.lastSent.delete(recipient)
      }
      if (this.lastSent.size > 10000) this.lastSent.clear()
    }, Math.max(30000, this.cooldownMs))
    this.sweeper.unref?.()
  }

  enqueue(task, { cooldownKey = null } = {}) {
    if (this.closed) return Promise.reject(new Error('queue is shutting down'))
    if (this.pending >= this.maxSize) return Promise.reject(new QueueFullError())

    this.pending += 1
    const run = this.tail.then(() => this.#run(task, cooldownKey)).finally(() => {
      this.pending -= 1
    })
    // Keep the chain alive after a rejection so one bad job cannot stall the queue.
    this.tail = run.catch(() => {})
    return run
  }

  async #run(task, cooldownKey) {
    // Jobs are serial, so checking here (not in the HTTP handler) makes the
    // cooldown authoritative even for concurrent requests to one recipient.
    if (cooldownKey && this.cooldownMs > 0) {
      const last = this.lastSent.get(cooldownKey)
      if (last) {
        const remaining = this.cooldownMs - (Date.now() - last)
        if (remaining > 0) throw new CooldownError(remaining)
      }
    }

    const jitter = this.maxDelayMs > this.minDelayMs
      ? Math.floor(Math.random() * (this.maxDelayMs - this.minDelayMs + 1))
      : 0
    await sleep(this.minDelayMs + jitter)

    const result = await withTimeout(task(), this.jobTimeoutMs, 'send timed out')
    if (cooldownKey && result !== false) this.lastSent.set(cooldownKey, Date.now())
    return result
  }

  close() {
    this.closed = true
    clearInterval(this.sweeper)
  }
}
