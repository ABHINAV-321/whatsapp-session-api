# WhatsApp session API (server, for developers)

The original single-number server API lives in `src/` and is unchanged by
the WA Bridge APK work. It is for developers running their own instance —
not a client product.

- Fastify + Baileys, session persisted in Postgres/Supabase.
- Endpoints: `/health`, `/status`, `/qr`, `/send`, `/send-media`, `/logout`.
- API-key auth, per-key/per-IP rate limiting, serial send queue with jitter
  and per-recipient cooldown, reconnect backoff, single-instance advisory
  lock, graceful shutdown.
- Deployment: see [`../DEPLOYMENT.md`](../DEPLOYMENT.md) (Ubuntu VM, PM2,
  Caddy / Cloudflare Tunnel). Config via `.env` on the server only.

> Note: the pre-APK server README was overwritten during the APK skeleton
> work; this file restores the server documentation entry point. The server
> code in `src/` is the source of truth.
