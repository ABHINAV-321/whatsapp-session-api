# WA Bridge

Android-only, sideloaded APK (not for Play Store). The phone is the WhatsApp
server: it links to **one** WhatsApp account with Baileys running in an
embedded Node 24 runtime, stays connected in a foreground service, and sends
scheduled/queued messages from a Supabase job queue. No inbound server, no
tunnel — the phone only connects outward. If the phone is offline, jobs wait
in Supabase and send on reconnect.

> ⚠️ Use a **spare number**. Unofficial WhatsApp automation violates WhatsApp
> terms and can lead to bans. Never test with your main number.

The original server API (Fastify + Baileys, for developers) still lives in
`src/` — see [docs/server.md](docs/server.md). This README covers the APK.

## Architecture

- **Kotlin UI** (`android/app/src/main/java/in/zenvx/wasession/`): Login,
  Home, Connect (QR / pairing code), Queue, Logs, Settings. Pure Views,
  bdap style (cream `#FFF8EC`, indigo `#2A1F4E`, coral `#FF4F7B`).
- **Embedded Node**: digidem nodejs-mobile **Node v24.19.0-2** Android
  binaries (16 KB page-aligned), fetched at build time by
  `scripts/fetch-nodejs-mobile.sh` with SHA-256 verification — binaries are
  not committed. JNI bridge in `android/app/src/main/cpp/`.
- **Worker** (`nodejs-assets/nodejs-project/`): Baileys 7.2.4 (pure
  JS/WASM, no native addons), Supabase queue claiming, paced serial sends
  (default random 2–6 s, configurable), per-recipient cooldown, daily cap,
  `onWhatsApp` check. Controlled over token-guarded localhost HTTP
  (`127.0.0.1:47831`).
- **Foreground service** in the `:node` process owns the Node lifecycle;
  watchdog restarts it, boot receiver re-starts on reboot (if enabled).

## Supabase setup — use a separate project

**Recommended: create a separate free Supabase project just for WA Bridge**
(not your main app's project, e.g. not bdap's). Reasons:

- **Resources are per project**: database size, egress, Realtime
  connections/messages, Auth users/MAU and email limits are shared by
  everything in one project. A queue polling every 30 s + Realtime +
  message history in the same project eats the same free-tier budget as
  your real app, and hitting a limit can pause/throttle both. A separate
  project gets its own free budget, so the bridge cannot starve the app
  (or vice versa). You do not "lose" data by sharing, but you do share
  every limit, and a runaway queue/spam signups can hurt the main app.
- **Security blast radius**: the phone holds a user session for this
  project. If the phone/session leaks, only the queue is exposed — not
  your app's users/tables. CAPTCHA, password policy and email settings
  can also differ per project.
- Free tier allows multiple projects per organisation (paused-project
  limits apply); keep the bridge project active with the phone polling.

Steps:

1. Supabase dashboard -> New project (e.g. `wa-bridge`).
2. SQL editor -> run [`sql/supabase_setup.sql`](sql/supabase_setup.sql)
   (idempotent). It creates `scheduled_messages` with RLS (owner-only
   select/insert/update-cancel/delete), `claim_due_messages` and
   `recover_stuck_messages` RPCs (owner-filtered, `FOR UPDATE SKIP LOCKED`),
   and enables Realtime.
3. **Google login (only sign-in method; email/password removed).** The app
   is prefilled with the WA Bridge project URL + publishable key + Turnstile
   site key (public keys) — no key entry in the app. One-time setup:
   - Supabase dashboard (project `baebcopkarcbysnurnjj`) -> Authentication ->
     Providers -> **Google** -> enable. Paste Google OAuth **Client ID +
     Client Secret** (can reuse bdap's Google client or create a new one in
     Google Cloud Console -> APIs & Services -> Credentials -> OAuth client
     ID, type Web application).
   - In that Google OAuth client, Authorized redirect URIs must include:
     `https://baebcopkarcbysnurnjj.supabase.co/auth/v1/callback`
   - Supabase -> Authentication -> URL Configuration -> Redirect URLs: add
     `wabridge://auth-callback`
   - Run `sql/supabase_setup.sql` in this project if not done yet.
   - In the app tap **Continue with Google**; browser opens Google, then
     returns to the app via `wabridge://auth-callback` (PKCE code exchange).
     CAPTCHA/Turnstile applies to password flows, not Google OAuth; session
     refresh needs no CAPTCHA, so the worker runs unattended after sign-in.
4. **Single-account allowlist: only `abhi.technophile@gmail.com` may log
   in.** Enforced in three places — the app signs out and rejects any
   other Google account after OAuth (and clears any saved session for
   another account), the Node worker verifies the session email via
   Supabase `getUser()` before claiming, and `sql/supabase_setup.sql`
   adds an auth trigger rejecting other emails plus RLS/RPC JWT-email
   checks. **Re-run `sql/supabase_setup.sql`** in the WA Bridge project
   after updating so the SQL layer applies; delete any other existing
   users under Authentication -> Users (they are blocked by RLS/RPC
   either way). To change the allowed account later, update
   `Prefs.ALLOWED_EMAIL`, `ALLOWED_EMAIL` in the worker, and the SQL,
   then re-run the SQL.

## Pushing scheduled messages

A scheduled message is one row in `scheduled_messages` owned by the
signed-in user. `to_number` = country code + digits (e.g. `919876543210`),
`send_at` = when to send (default now), `status` starts `pending`. The
phone claims due rows every 30 s / on Realtime insert and sends them
paced. Ways to add rows:

1. **In the app**: Queue tab -> add message (number, text, date/time).
2. **Supabase dashboard**: Table editor -> `scheduled_messages` -> Insert
   row; set `owner_id` to your Auth user id (Authentication -> Users),
   `to_number`, `body`, `send_at`.
3. **SQL editor**:
   ```sql
   insert into public.scheduled_messages (owner_id, to_number, body, send_at)
   values ('<your-auth-user-uuid>', '919876543210', 'Hello!',
           now() + interval '10 minutes');
   ```
4. **API from your own backend/script** (user JWT, so RLS applies; get a
   JWT by signing in via Auth — note CAPTCHA applies to password sign-in,
   so reuse/refresh a session, or insert from a trusted server with the
   service-role key kept server-side only):
   ```sh
   curl -X POST "$SUPABASE_URL/rest/v1/scheduled_messages" \
     -H "apikey: $SUPABASE_ANON_KEY" \
     -H "Authorization: Bearer $USER_ACCESS_TOKEN" \
     -H "Content-Type: application/json" \
     -H "Prefer: return=representation" \
     -d '{"to_number":"919876543210","body":"Hello!",
          "send_at":"2026-12-23T10:00:00+05:30"}'
   ```
   `owner_id` defaults to `auth.uid()`, so it can be omitted with a user
   JWT. Do not put the service-role key in a phone/browser app.

## Backend integration (bdap -> WA Bridge)

A trusted backend can queue messages without the phone user's session and
without the service-role key, through one RPC: `enqueue_message`. It is the
**only** function the anon key may execute, and it still requires a
dedicated API key (only its SHA-256 hash is stored, in `api_keys`, which
has no API access at all). The queued row is owned by the allowlisted
account, so the phone worker sends it like any app-scheduled message.

### 1. Create an API key (shown once)

Run the updated `sql/supabase_setup.sql` in the WA Bridge Supabase project
first (idempotent; adds `api_keys`, `dedupe_key`/`api_key_id` columns and
the RPC), sign in to the app once with the allowlisted Google account,
then in the SQL editor:

```sql
with k as (
  select 'wab_' || encode(gen_random_bytes(32), 'hex') as plain
), ins as (
  insert into public.api_keys (label, key_hash)
  select 'bdap', encode(sha256(convert_to(k.plain, 'UTF8')), 'hex') from k
  returning id, label, created_at
)
select k.plain as copy_now_shown_once, ins.id, ins.label, ins.created_at
from k, ins;
```

Copy `copy_now_shown_once` into the backend's server env immediately — it
cannot be recovered later, only replaced. (If `gen_random_bytes` is not
found, use `extensions.gen_random_bytes`.) Revoke/rotate:

```sql
update public.api_keys set revoked_at = now()
 where label = 'bdap' and revoked_at is null;   -- then generate a fresh key
select label, created_at, last_used_at, revoked_at from public.api_keys;
```

### 2. Enqueue from the backend

```sh
curl -X POST "$WA_BRIDGE_SUPABASE_URL/rest/v1/rpc/enqueue_message" \
  -H "apikey: $WA_BRIDGE_ANON_KEY" \
  -H "Authorization: Bearer $WA_BRIDGE_ANON_KEY" \
  -H "Content-Type: application/json" \
  -d '{"api_key":"wab_...","to_number":"919876543210",
       "body":"Hello from bdap","dedupe_key":"bdap-notification:<uuid>"}'
# -> [{"id":"<uuid>","deduped":false}]
```

- `to_number`: country code + digits, no `+` (spaces/`-`/`()` tolerated).
- `send_at` optional (default now; must be within the next 30 days).
- `dedupe_key`: always send a stable id per logical message. Retrying
  with the same key returns the existing row with `"deduped":true`
  instead of queueing a second WhatsApp message.
- Guards: body 1–1000 chars; rate limits 30/min and 500/day per key,
  20/day per recipient, max 500 pending+sending rows. Errors are plain
  Postgres errors (`42501` bad/revoked key, `22023` bad input, `54000`
  rate limit) — the backend should log and drop, not retry blindly,
  except that a dedupe-key retry after a timeout is always safe.

bdap wires this up server-side only (`src/lib/wa-bridge.ts`), behind
`WA_BRIDGE_ENABLED` (default off), and only for users who opted in with
their WhatsApp number in bdap profile settings. The API key must never
reach a browser/phone: server env only, never `NEXT_PUBLIC_*`.

## Build locally

Prerequisites: JDK 17, Android SDK (platform 35, build-tools 35, NDK
26.1.10909125, CMake 3.22.1), Node 22, curl, unzip.

```sh
sh scripts/fetch-nodejs-mobile.sh
cd nodejs-assets/nodejs-project && npm ci --ignore-scripts --omit=dev && rm -rf node_modules/.bin && cd ../..
./gradlew assembleDebug
# APK: android/app/build/outputs/apk/debug/app-debug.apk
```

Optional build-time prefill: `SUPABASE_URL` / `SUPABASE_ANON_KEY` /
`TURNSTILE_SITE_KEY` / `TURNSTILE_HOSTNAME` env vars
(see `.env.example`); users can also type them on the login screen.

## GitHub Actions

`.github/workflows/build-apk.yml` builds on push to `master`/`main`, tags
`v*`, and manual dispatch; uploads the APK as the `wa-bridge-apk` artifact
and attaches it to a GitHub Release on tags.

Secrets (Settings → Secrets and variables → Actions):

| Secret | Purpose |
|---|---|
| `SUPABASE_URL`, `SUPABASE_ANON_KEY` | optional login prefill |
| `TURNSTILE_SITE_KEY`, `TURNSTILE_HOSTNAME` | optional CAPTCHA prefill (site key is public) |
| `ANDROID_KEYSTORE_BASE64` | release keystore, base64-encoded |
| `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` | release signing |

Without signing secrets it falls back to a debug APK.

Create a keystore and encode it:

```sh
keytool -genkeypair -v -keystore release.keystore -alias wa-bridge \
  -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 release.keystore   # paste into ANDROID_KEYSTORE_BASE64
```

## Sideload

Download the APK artifact, copy to the phone, allow "install unknown apps"
for your file manager/browser, install, then follow the in-app onboarding
(notifications, ignore battery optimizations, OEM autostart steps).

## Battery setup (important)

Android OEMs kill background services aggressively. In-app guide covers
Xiaomi/Redmi/POCO, Oppo/Realme, Vivo, OnePlus, Samsung: Autostart ON,
battery "No restrictions", lock app in recents, disable "pause app activity
if unused".

## Troubleshooting

- **CAPTCHA rejected / 110200**: hostname in the app must be listed in the
  Cloudflare Turnstile widget, and the app site key + Supabase secret key
  must come from the same widget. Refresh CAPTCHA and retry (single-use).
- **Stuck on Connecting**: check Logs screen; confirm Supabase URL/anon key
  and that `sql/supabase_setup.sql` ran.
- **QR expired**: tap Connect again for a fresh QR / pairing code.
- **Messages not sending**: queue row must be `pending`, due, and owned by
  the signed-in user; check daily cap and max-age settings.
- **Service dies overnight**: battery restrictions — redo the OEM guide.
- **Logged out**: auth state is wiped and a fresh QR is shown; re-link.

See [TESTING.md](TESTING.md) for the acceptance checklist.
