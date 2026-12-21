import pg from 'pg'
import { config } from './config.js'
import { logger } from './logger.js'

const { Pool } = pg

// max: 5 keeps the footprint small on a 1 GB VM (one checked-out client is
// reserved permanently by the advisory lock, leaving four for auth writes).
export const pool = new Pool({
  connectionString: config.databaseUrl,
  max: 5,
  idleTimeoutMillis: 30000,
  connectionTimeoutMillis: 10000,
  statement_timeout: 15000,
  allowExitOnIdle: false,
  ssl: { rejectUnauthorized: true }
})

pool.on('error', err => {
  // An idle client error must never take the process down silently.
  logger.error({ err }, 'idle postgres client error')
})

/**
 * Hold a session-level advisory lock for the lifetime of this process.
 * The client is deliberately kept checked out of the pool.
 * Requires a SESSION pooler / direct connection, not Supabase's transaction pooler.
 * Returns a release function.
 */
export async function acquireInstanceLock(lockKey) {
  const client = await pool.connect()
  try {
    const { rows } = await client.query('select pg_try_advisory_lock(hashtext($1)) as acquired', [lockKey])
    if (!rows[0]?.acquired) {
      client.release()
      return null
    }
  } catch (err) {
    client.release()
    throw err
  }

  let released = false
  // Poolers may close idle connections. A lost lock must stop this instance so
  // that a second one cannot quietly become active too.
  const keepalive = setInterval(async () => {
    try {
      await client.query('select 1')
    } catch (err) {
      logger.fatal({ err }, 'lost the instance advisory lock connection; exiting')
      clearInterval(keepalive)
      process.exit(1)
    }
  }, 30000)
  keepalive.unref()

  return async function releaseInstanceLock() {
    if (released) return
    released = true
    clearInterval(keepalive)
    try {
      await client.query('select pg_advisory_unlock(hashtext($1))', [lockKey])
    } catch (err) {
      logger.warn({ err }, 'failed to release advisory lock (connection may be gone)')
    } finally {
      client.release()
    }
  }
}
