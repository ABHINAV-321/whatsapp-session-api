import pino from 'pino'
import { config } from './config.js'

// Redaction is a second line of defence: handlers never intentionally log keys,
// but this also covers an accidental `log.info(request)` somewhere later.
export const logger = pino({
  level: config.logLevel,
  redact: {
    paths: [
      'req.headers["x-api-key"]',
      'req.headers["authorization"]',
      'apiKey',
      'apiKeyPlain',
      '*.password',
      '*.secret'
    ],
    censor: '[REDACTED]'
  }
})
