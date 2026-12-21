# WhatsApp Session API

A small, single-account WhatsApp HTTP API built with Node.js 20+, Fastify and
[@whiskeysockets/baileys](https://baileys.wiki). Auth state lives in Postgres
(Supabase) instead of files, so the service survives restarts and VM rebuilds.

> Use this only with a WhatsApp account you own/are authorised to automate.
> Bulk or unsolicited messaging can get the number banned. The rate limits and
> jitter in this project reduce but do not eliminate that risk.

## What's inside

| File | Purpose |
| --- | --- |
| `src/server.js` | Fastify routes, error handling, graceful shutdown |
| `src/wa.js` | Socket lifecycle, reconnect policy, send queue, recipient lookup, webhook |
| `src/pgAuth.js` | `usePgAuthState()` — creds + signal keys in one `auth` table |
| `src/auth.js` | API-key auth (`timingSafeEqual`), rate limits, CORS allowlist |
| `src/queue.js` | Serial send queue, jitter, per-recipient cooldown |
| `src/db.js` | Postgres pool + single-instance advisory lock |
| `src/webhook.js` | HMAC-signed incoming-message webhook |
| `sql/schema.sql` | Table + RLS (no public policies) |
| `Caddyfile`, `cloudflared-config.example.yml` | HTTPS options |
| `ecosystem.config.cjs` | PM2 process definition |

## API

All routes except `/health` need `x-api-key: <key>`.

| Method | Path | Description |
| --- | --- | --- |
| GET | `/health` | Public liveness check → `{ "ok": true }` |
| GET | `/status` | `{ state, connected, number, qrAvailable, reconnectAttempts, lastConnectedAt }` |
| GET | `/qr` | `{ dataUrl, generatedAt }` — base64 PNG data URL |
| GET | `/qr?format=png` | Raw `image/png` |
| POST | `/send` | Send a text message |
| POST | `/send-media` | Send image/video/document/audio from an https URL or base64 data URL |
| POST | `/logout` | Unlink the device, wipe session rows, generate a fresh QR |

### Examples

```bash
# Health (public)
curl https://api.bdap.surf/health

# Pairing: fetch the QR and open/save it
curl -H "x-api-key: KEY" https://api.bdap.surf/qr \
  | jq -r .dataUrl | cut -d, -f2 | base64 -d > qr.png

# Connection state
curl -H "x-api-key: KEY" https://api.bdap.surf/status

# Send a text message (number must include country code, digits only)
curl -X POST https://api.bdap.surf/send \
  -H "x-api-key: KEY" -H "Content-Type: application/json" \
  -d '{"to":"919XXXXXXXXX","text":"Hello"}'
# → {"ok":true,"id":"3EB0..."}

# Send an image with a caption
curl -X POST https://api.bdap.surf/send-media \
  -H "x-api-key: KEY" -H "Content-Type: application/json" \
  -d '{"to":"919XXXXXXXXX","url":"https://example.com/photo.jpg","text":"Caption"}'

# Log out and get a new QR
curl -X POST -H "x-api-key: KEY" https://api.bdap.surf/logout
```

Error responses are generic: `{"error":"Bad Request"}`, `{"error":"Unauthorized"}`,
`{"error":"Too Many Requests"}`, etc. Details are logged on the server only.

## Setup

### 1. Supabase

In the Supabase SQL editor, run [`sql/schema.sql`](sql/schema.sql). It creates:

```sql
create table public.auth (
  session text not null,
  key     text not null,
  value   jsonb not null,
  primary key (session, key)
);
alter table public.auth enable row level security;
-- no policies; anon/authenticated have no grants
```

Use the **service connection** (Postgres password / connection string) — never
the anon key. Use the **session pooler** host on port **5432**, not the
transaction pooler on 6543: the single-instance guard is a session-level
advisory lock and needs a sticky connection. Add `?sslmode=require`.

### 2. Configure and run locally

```bash
cp .env.example .env
# edit DATABASE_URL and API_KEYS (generate one with: openssl rand -hex 32)
npm install
npm start
curl http://localhost:3000/health
curl http://localhost:3000/qr -H "x-api-key: YOUR_KEY"
```

Scan the QR with WhatsApp → **Linked devices** → **Link a device**. Once
`/status` reports `"connected": true`, `/send` works.

### 3. Server

Full step-by-step instructions are in [`DEPLOYMENT.md`](DEPLOYMENT.md). Short version:

```bash
# Ubuntu VM: Node 20+ via nvm, then
git clone <your-repo> /srv/whatsapp-session-api
cd /srv/whatsapp-session-api && npm install && cp .env.example .env && nano .env
sudo mkdir -p /var/log/pm2 && sudo chown -R $USER:$USER /var/log/pm2
pm2 start ecosystem.config.cjs
pm2 startup && pm2 save
sudo ufw allow 22,80,443/tcp && sudo ufw enable
# install Caddy with the provided Caddyfile, or cloudflared with the sample config
```

## Configuration

| Variable | Default | Notes |
| --- | --- | --- |
| `DATABASE_URL` | — | Supabase **session** pooler URL with SSL |
| `API_KEYS` | — | Comma-separated; compare with `timingSafeEqual` |
| `PORT` / `HOST` | `3000` / `127.0.0.1` | Bind to localhost behind the proxy |
| `TRUST_PROXY` | `127.0.0.1` | Only this subnet may set `X-Forwarded-For` |
| `SESSION_NAME` | `primary` | Row namespace; advisory lock is per session |
| `LOG_LEVEL` | `info` | pino level |
| `RATE_LIMIT_MAX` / `RATE_LIMIT_WINDOW_MS` | `30` / `60000` | Per API key **and** per IP |
| `RECIPIENT_COOLDOWN_MS` | `10000` | Minimum gap between sends to one number |
| `SEND_MIN_DELAY_MS` / `SEND_MAX_DELAY_MS` | `1200` / `3000` | Random jitter before each send |
| `SEND_QUEUE_MAX` | `100` | Max queued jobs; further sends get 503 |
| `BODY_LIMIT_BYTES` | `262144` | Strict JSON body limit |
| `WEBHOOK_URL` / `WEBHOOK_SECRET` | empty | Incoming-message webhook (https only) |
| `ALLOWED_ORIGINS` | empty | Comma-separated CORS allowlist; CORS off by default |
| `MEDIA_ALLOWED_HOSTS` | empty | Optional allowlist for `/send-media` URLs |

## Incoming-message webhook (optional)

Set `WEBHOOK_URL` and `WEBHOOK_SECRET`. Each incoming `notify` message is POSTed as:

```json
{
  "event": "message",
  "timestamp": 1730000000000,
  "data": { "id": "...", "from": "919...-141517@s.whatsapp.net", "timestamp": 1730000000, "text": "Hi" }
}
```

Headers:

- `x-webhook-event: message`
- `x-webhook-timestamp: <unix ms>`
- `x-webhook-signature: sha256=<hex>`

Verification (reject deliveries older than ~5 minutes):

```js
const expected = 'sha256=' + crypto
  .createHmac('sha256', secret)
  .update(`${timestamp}.${rawBody}`) // raw request body, exactly as received
  .digest('hex')
if (!crypto.timingSafeEqual(Buffer.from(expected), Buffer.from(signature))) reject()
```

## Reliability notes

- **Reconnect:** transient closes reconnect with exponential backoff + jitter
  (2s → 60s). `loggedOut` wipes the session and reconnects with fresh creds to
  show a new QR. `connectionReplaced` / `restartRequired` / `forbidden` stop the
  socket instead of spinning — check whether the account was linked elsewhere.
- **Single instance:** on boot the process takes `pg_try_advisory_lock(hashtext('wa-session:<name>'))`
  on a dedicated pooled client. A second copy exits immediately. Never run PM2
  in cluster mode. A 30s keepalive exits the process if that connection drops.
- **Shutdown:** `SIGTERM`/`SIGINT` close Fastify, stop the socket, release the
  lock and end the pool. `unhandledRejection`/`uncaughtException` are logged.
- **Auth writes:** signal keys are written in one Postgres transaction;
  `creds.update` is persisted through `saveCreds()`. A stale socket cannot write
  old creds after a logout (generation guard).

## Security notes

- No key values are logged. Logs contain a truncated SHA-256 id for correlation.
- Helmet security headers, strict body limit, no CORS unless allowlisted.
- Rate limits are in-process (appropriate for the single-instance deployment).
- `/send` calls `onWhatsApp` before sending and returns the real message id.
- Generic client errors; stack traces stay in PM2 logs.

## License

MIT. This project is not affiliated with WhatsApp or Meta.
