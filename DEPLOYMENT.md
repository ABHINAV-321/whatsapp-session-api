# Ubuntu VM deployment (1 GB RAM)

Target: `https://api.bdap.surf` → local Fastify on `127.0.0.1:3000`.
Choose **either** Caddy (automatic HTTPS, ports 80/443 open) **or** Cloudflare
Tunnel (no open ports). Do not run both on the same hostname.

## 0. Before you start

1. Supabase project (a separate account from anything else, ideally).
2. Run [`sql/schema.sql`](sql/schema.sql) in its SQL editor.
3. Get the **session pooler** connection string:
   Supabase → Project settings → Database → Connection string → "Session pooler".
   Host looks like `db.<ref>.pooler.supabase.com`, port **5432**. Append
   `?sslmode=require`. Do **not** use the transaction pooler (port 6543):
   the advisory lock needs a sticky session.
4. DNS: `api.bdap.surf` A/AAAA record → VM public IP (Caddy) **or** a
   CNAME to `<tunnel-id>.cfargotunnel.com` (Cloudflare Tunnel).

## 1. VM hardening and Node

```bash
sudo apt update && sudo apt upgrade -y
sudo apt install -y curl git build-essential ufw ca-certificates

# nvm (installs Node 22 LTS; Baileys requires >= 20)
curl -o- https://raw.githubusercontent.com/nvm-sh/nvm/v0.40.1/install.sh | bash
export NVM_DIR="$HOME/.nvm"; . "$NVM_DIR/nvm.sh"
nvm install 22 && nvm alias default 22
node --version && npm --version
```

## 2. Deploy the app

```bash
sudo mkdir -p /srv/whatsapp-session-api /var/log/pm2
sudo chown -R "$USER:$USER" /srv/whatsapp-session-api /var/log/pm2

git clone <your-repo-url> /srv/whatsapp-session-api
cd /srv/whatsapp-session-api
npm ci --omit=dev

cp .env.example .env
nano .env
#   DATABASE_URL = session pooler URL, SSL on
#   API_KEYS     = openssl rand -hex 32  (comma-separate multiple keys)
#   SESSION_NAME = primary
#   HOST         = 127.0.0.1

chmod 600 .env
node --check src/server.js     # sanity check
```

Do a foreground smoke test before PM2:

```bash
npm start
# in another shell on the VM:
curl http://127.0.0.1:3000/health
curl -H "x-api-key: YOUR_KEY" http://127.0.0.1:3000/qr
```

Scan the QR, wait for `curl -H "x-api-key: KEY" http://127.0.0.1:3000/status`
to show `"connected": true`, then stop with `Ctrl+C`.

## 3. PM2

```bash
npm i -g pm2
pm2 start ecosystem.config.cjs
pm2 logs whatsapp-session-api --lines 50
pm2 monit

# Start on boot
pm2 startup      # run the exact command it prints, with sudo
pm2 save
```

`ecosystem.config.cjs` loads `.env` itself, sets `instances: 1` / `fork`,
restarts on >700 MB RSS, and gives a 12 s graceful shutdown window.
**Never** switch it to cluster mode: two processes would fight over the
WhatsApp session, and the advisory lock would stop the second one anyway.

Verify the lock works (optional test): starting a copy with the same
`SESSION_NAME` and a different `PORT` will log
`another instance already holds this session; exiting` and exit 1.

## 4a. Option A — Caddy with automatic HTTPS

```bash
sudo apt install -y debian-keyring debian-archive-keyring apt-transport-https curl
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' \
  | sudo gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' \
  | sudo tee /etc/apt/sources.list.d/caddy-stable.list
sudo apt update && sudo apt install -y caddy

sudo mkdir -p /var/log/caddy && sudo chown caddy:caddy /var/log/caddy
sudo cp Caddyfile /etc/caddy/Caddyfile
sudo systemctl reload caddy
sudo systemctl status caddy
```

Caddy solves the ACME challenge over port 80, so make sure DNS points at the VM
**before** reloading. Certificates renew automatically.

Firewall:

```bash
sudo ufw allow 22/tcp
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw --force enable
sudo ufw status
```

Test:

```bash
curl https://api.bdap.surf/health
curl -X POST https://api.bdap.surf/send \
  -H "x-api-key: KEY" -H "Content-Type: application/json" \
  -d '{"to":"919XXXXXXXXX","text":"Hello"}'
```

## 4b. Option B — Cloudflare Tunnel (no inbound ports)

Use this if the VM has no public IP or you prefer not to expose ports.

```bash
curl -L --output cloudflared.deb \
  https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64.deb
sudo dpkg -i cloudflared.deb

cloudflared tunnel login
cloudflared tunnel create whatsapp-api
# copy the printed tunnel UUID into cloudflared-config.example.yml, then:
sudo mkdir -p /etc/cloudflared
sudo cp cloudflared-config.example.yml /etc/cloudflared/config.yml
sudo cp ~/.cloudflared/<TUNNEL_ID>.json /etc/cloudflared/
sudo cloudflared tunnel route dns whatsapp-api api.bdap.surf

sudo cloudflared service install
sudo systemctl enable --now cloudflared
sudo journalctl -u cloudflared -f
```

With a tunnel, the only required firewall rule is outbound HTTPS:

```bash
sudo ufw allow 22/tcp
sudo ufw --force enable
```

Cloudflare provides the edge certificate. Set SSL mode to "Full (strict)" in
the Cloudflare dashboard (the tunnel origin is plain HTTP inside the VM, so
"Full" also works; strict is fine because cloudflared connects locally).

## 5. Routine operations

```bash
# Pair / re-pair
curl -H "x-api-key: KEY" https://api.bdap.surf/qr -o qr.json
jq -r .dataUrl qr.json | cut -d, -f2 | base64 -d > qr.png

# Check state
curl -H "x-api-key: KEY" https://api.bdap.surf/status

# Logs
pm2 logs whatsapp-session-api
sudo tail -f /var/log/caddy/api.bdap.surf.log

# Deploy an update
cd /srv/whatsapp-session-api && git pull && npm ci --omit=dev && pm2 restart whatsapp-session-api

# Roll back a bad link
curl -X POST -H "x-api-key: KEY" https://api.bdap.surf/logout
```

## 6. Troubleshooting

| Symptom | Cause / fix |
| --- | --- |
| Boot logs `another instance already holds this session` | A second copy is running with the same `SESSION_NAME`, or a previous connection is still alive. Stop the other PM2 process. |
| `lost the instance advisory lock connection; exiting` | Pooler dropped the idle session. Use the session pooler (5432), keep `DATABASE_URL` SSL on; PM2 will restart the app. |
| `/qr` returns 404 | No QR right now — the account is already linked. Use `/logout` to unlink and generate a new one. |
| `/status` shows `state: "stopped"` | A non-recoverable close (`connectionReplaced`, `restartRequired`, `forbidden`). Check whether the number was linked on another device, then `/logout`. |
| `/send` returns 503 | Socket is reconnecting; retry shortly. Check `pm2 logs`. |
| `/send` returns 429 | Per-key/IP rate limit or recipient cooldown. `Retry-After` is set. |
| Caddy ACME fails | Port 80 is blocked or DNS hasn't propagated; allow 80 and retry `sudo systemctl reload caddy`. |
| High memory | PM2 restarts above 700 MB. Check `pm2 monit`; avoid history sync (already disabled). |

## 7. Backups and secret hygiene

- The `auth` table **is** the device identity. Back it up (Supabase handles
  this) and never commit `.env`.
- Keep `API_KEYS` and the Supabase DB password out of shell history and logs.
  Rotate a key by editing `API_KEYS` and `pm2 restart`.
- If the DB is ever exposed, unlink the device in WhatsApp immediately and
  call `/logout` (or delete the rows for the session).
