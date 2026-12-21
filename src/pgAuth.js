import { BufferJSON, initAuthCreds, makeCacheableSignalKeyStore, proto } from '@whiskeysockets/baileys'

const CREDS_KEY = 'creds'
const keyPrefix = type => `k:${type}:`

// pg gives us plain JSON objects; run them through Baileys' reviver so Buffers
// and Uint8Arrays are restored before libsignal sees them.
function revive(value) {
  return JSON.parse(JSON.stringify(value), BufferJSON.reviver)
}

function encode(value) {
  return JSON.stringify(value, BufferJSON.replacer)
}

/**
 * Custom Baileys auth state backed by one Postgres table.
 *
 *   auth(session text, key text, value jsonb, primary key (session, key))
 *
 * Returns the same shape as useMultiFileAuthState: { state, saveCreds }.
 * The returned key store is write-through cached by Baileys itself; the socket
 * then adds transaction capability on top of it.
 */
export async function usePgAuthState(session, pool, logger) {
  async function readRow(key) {
    const { rows } = await pool.query('select value from auth where session = $1 and key = $2', [session, key])
    return rows.length ? revive(rows[0].value) : null
  }

  async function writeRow(client, key, value) {
    await client.query(
      `insert into auth (session, key, value) values ($1, $2, $3::jsonb)
       on conflict (session, key) do update set value = excluded.value`,
      [session, key, encode(value)]
    )
  }

  async function deleteRow(client, key) {
    await client.query('delete from auth where session = $1 and key = $2', [session, key])
  }

  const stored = await readRow(CREDS_KEY)
  // Fill fields added by newer Baileys releases without discarding the paired identity.
  const defaults = stored ? initAuthCreds() : null
  const creds = stored
    ? { ...defaults, ...stored, accountSettings: { ...defaults.accountSettings, ...stored.accountSettings } }
    : defaults ?? initAuthCreds()

  const rawStore = {
    async get(type, ids) {
      if (!ids.length) return {}
      const prefix = keyPrefix(type)
      const { rows } = await pool.query(
        'select key, value from auth where session = $1 and key = any($2::text[])',
        [session, ids.map(id => `${prefix}${id}`)]
      )

      const result = {}
      for (const row of rows) {
        const id = row.key.slice(prefix.length)
        let value = revive(row.value)
        // Stored as a plain object; libsignal needs the protobuf message instance.
        if (type === 'app-state-sync-key' && value) {
          value = proto.Message.AppStateSyncKeyData.fromObject(value)
        }
        result[id] = value
      }
      return result
    },

    async set(data) {
      const client = await pool.connect()
      try {
        await client.query('begin')
        for (const type of Object.keys(data)) {
          const prefix = keyPrefix(type)
          for (const id of Object.keys(data[type])) {
            const value = data[type][id]
            if (value === null || value === undefined) {
              await deleteRow(client, `${prefix}${id}`)
            } else {
              await writeRow(client, `${prefix}${id}`, value)
            }
          }
        }
        await client.query('commit')
      } catch (err) {
        await client.query('rollback').catch(() => {})
        throw err
      } finally {
        client.release()
      }
    },

    async clear() {
      // Creds are intentionally kept: `clear()` is a Baileys store operation,
      // not an account logout. /logout uses clearSession() below.
      await pool.query('delete from auth where session = $1 and key <> $2', [session, CREDS_KEY])
    },

    async *list(type) {
      const prefix = keyPrefix(type)
      const { rows } = await pool.query(
        'select key, value from auth where session = $1 and key like $2 order by key',
        [session, `${prefix}%`]
      )
      for (const row of rows) {
        let value = revive(row.value)
        if (type === 'app-state-sync-key' && value) {
          value = proto.Message.AppStateSyncKeyData.fromObject(value)
        }
        yield [row.key.slice(prefix.length), value]
      }
    },

    async *listIds(type) {
      const prefix = keyPrefix(type)
      const { rows } = await pool.query(
        'select key from auth where session = $1 and key like $2 order by key',
        [session, `${prefix}%`]
      )
      for (const row of rows) yield row.key.slice(prefix.length)
    }
  }

  const keys = makeCacheableSignalKeyStore(rawStore, logger)

  return {
    state: { creds, keys },
    saveCreds: async () => {
      const client = await pool.connect()
      try {
        await writeRow(client, CREDS_KEY, creds)
      } finally {
        client.release()
      }
    }
  }
}

/** Wipe creds and every signal key for a session (used by /logout). */
export async function clearSession(session, pool) {
  await pool.query('delete from auth where session = $1', [session])
}
