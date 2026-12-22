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

## Supabase setup

Run [`sql/supabase_setup.sql`](sql/supabase_setup.sql) in the Supabase SQL
editor (idempotent). It creates `scheduled_messages` with RLS (owner-only
select/insert/update-cancel/delete), `claim_due_messages` and
`recover_stuck_messages` RPCs (owner-filtered, `FOR UPDATE SKIP LOCKED`),
and enables Realtime. The phone signs in with email/password using the
**anon key only** — never ship the service-role key.

## Build locally

Prerequisites: JDK 17, Android SDK (platform 35, build-tools 35, NDK
26.1.10909125, CMake 3.22.1), Node 22, curl, unzip.

```sh
sh scripts/fetch-nodejs-mobile.sh
cd nodejs-assets/nodejs-project && npm ci --ignore-scripts --omit=dev && rm -rf node_modules/.bin && cd ../..
./gradlew assembleDebug
# APK: android/app/build/outputs/apk/debug/app-debug.apk
```

Optional build-time prefill: `SUPABASE_URL` / `SUPABASE_ANON_KEY` env vars
(see `.env.example`); users can also type them on the login screen.

## GitHub Actions

`.github/workflows/build-apk.yml` builds on push to `master`/`main`, tags
`v*`, and manual dispatch; uploads the APK as the `wa-bridge-apk` artifact
and attaches it to a GitHub Release on tags.

Secrets (Settings → Secrets and variables → Actions):

| Secret | Purpose |
|---|---|
| `SUPABASE_URL`, `SUPABASE_ANON_KEY` | optional login prefill |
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

- **Stuck on Connecting**: check Logs screen; confirm Supabase URL/anon key
  and that `sql/supabase_setup.sql` ran.
- **QR expired**: tap Connect again for a fresh QR / pairing code.
- **Messages not sending**: queue row must be `pending`, due, and owned by
  the signed-in user; check daily cap and max-age settings.
- **Service dies overnight**: battery restrictions — redo the OEM guide.
- **Logged out**: auth state is wiped and a fresh QR is shown; re-link.

See [TESTING.md](TESTING.md) for the acceptance checklist.
