# Android APK Architecture Decision Record

## 1. High-Level Architecture
**Choice: Kotlin + nodejs-mobile (no React Native).**

**Justification:**
- The UI is tiny: login form, QR image, status text, start/stop buttons, log view.
- React Native adds Metro, Hermes, JS bundle step, and a large dependency surface for zero benefit here.
- The skeleton already had an `rn-bridge` import that was not in `package.json` — plain Kotlin avoids this mismatch.
- Smaller APK, one language for Android, and direct control of the foreground service.

## 2. Pinned Versions (do not deviate)
| Component | Version | Source / Reason |
|-----------|---------|-----------------|
| Baileys (Node.js) | `7.2.4` | Matches the server `src/` product exactly. |
| nodejs-mobile | **Verify on Maven Central / GitHub** at build time. Prefer a fork/binary that provides Node 22+ (Baileys 7.x requirement). |
| Kotlin | `1.9.x` | Standard with AGP `8.4.x`. |
| AGP (Android Gradle Plugin) | `8.4.x` | Stable with Kotlin `1.9.x`, JDK 17, compileSdk 35. |
| compileSdk / targetSdk | `35` | Current stable Android API level. |
| minSdk | `26` | Foreground service + notification behaviour baseline. |
| JDK | `17` (temurin) | Required by CI and AGP 8.4. |
| Android SDK Tools / NDK | Only install the NDK version required by the chosen nodejs-mobile fork; remove if unnecessary for CI speed. |

## 3. Channel: Node ↔ Kotlin Communication
**Chosen mechanism:** `localhost` HTTP/WebSocket server inside Node bound to `127.0.0.1` only (never `0.0.0.0`), with a random per-install token generated in Kotlin and passed to Node at startup.

**Why not nodejs-mobile message channel?**
- The version of nodejs-mobile available at build time may not expose a message channel, or the channel API may differ between Node 18, 20, 22 builds.
- A `127.0.0.1` bound server is deterministic, works regardless of the nodejs-mobile version, and is secure (loopback only).
- Kotlin (OkHttp) makes a one-off `http://127.0.0.1:<port>/status` request on startup to receive the QR, tokens, and config; the Node process keeps the HTTP server alive for the session duration.

**Token flow:**
1. Kotlin generates a random 32-byte hex token at install time (stored in Keystore-backed `EncryptedSharedPreferences`).
2. Kotlin starts Node process with `--token <token>` arg.
3. Node opens `http://127.0.0.1:<PORT>` and serves endpoints: `/qr`, `/status`, `/log`, `/sent`, `/failed`.
4. Kotlin UI fetches these endpoints to display data.
5. Kotlin → Node commands: `start`, `token` (refreshed access token), `stop`, `logout`, `config` — sent via `POST http://127.0.0.1:<PORT>/cmd`.

## 4. Security Rules (non-negotiable)
- No secrets in repo: no service-role key, no real Supabase URL/key defaults, no keystore, no tokens.
- RLS stays on; `claim_messages`/`recover_stuck_messages` owner-filtered as in `sql/supabase_setup.sql`; anon role gets no execute on either RPC.
- Baileys auth state and tokens only in app-private / Keystore-backed storage (`EncryptedSharedPreferences`).
- Localhost channel binds `127.0.0.1` with per-install random token.
- `allowBackup=false`; no cleartext traffic; exported components minimal.
- **Ban risk disclaimer:** This uses Baileys (unofficial WhatsApp protocol). Use a **spare number only** (see in-app first-run screen). Never your main/personal or a client's number. No bulk/spam. Respect WhatsApp ToS.

## 5. SQL Test Note (in this file)
**Two-test-user verification:**
1. User A inserts a row into `scheduled_messages` (own `owner_id`).
2. User B calls `claim_messages()` → must return **zero rows** and must **not** expire User A's rows (the `and owner_id = auth.uid()` filter in the UPDATE and SELECT).
3. User B calls `recover_stuck_messages()` → must only affect User B's own rows.

## 6. Idempotency Note
The `sql/supabase_setup.sql` uses `create table if not exists`, `drop policy if exists` before `create policy`, `create or replace function`, and `add column if not exists` blocks. It is safe to re-run on an existing database.
