# WhatsApp Bridge (Android APK)

A sideloaded Android app that embeds a Node.js runtime to run Baileys (WhatsApp Web API) and processes a messaging queue from Supabase.

## Features
- **Embedded Node.js**: Runs Baileys v6+ inside the app via `nodejs-mobile`.
- **Supabase Integration**: Pulls and claims messages from a `scheduled_messages` table.
- **Background Reliable**: Uses a Foreground Service, Wake Locks, and Battery Optimization bypass.
- **Atomic Worker**: RPC-based "claiming" prevents duplicate sends.

## Setup

### 1. Supabase (Database)
Run the SQL in `sql/supabase_setup.sql` in your Supabase SQL Editor. This creates the table, the atomic RPC, and RLS policies.

### 2. GitHub Actions (Build)
To build the signed APK, add these Secrets to your GitHub Repository:
- `SUPABASE_URL`: Your Supabase Project URL.
- `SUPABASE_ANON_KEY`: Your Supabase Anon Key.
- `ANDROID_KEYSTORE_BASE64`: Your `.keystore` file encoded in base64.
- `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`: Keystore credentials.

**To create a keystore:**
```bash
keytool -genkey -v -keystore release.keystore -alias my-alias -keyalg RSA -keysize 2048 -validity 10000
# Encode to base64 for GitHub
base64 -w 0 release.keystore > keystore_base64.txt
```

### 3. Android Background Settings
For the app to run reliably on non-stock Android (Xiaomi, Oppo, etc.), users must:
1.  **Enable Auto-start**: App Info > Permissions > Auto-start.
2.  **Disable Battery Optimization**: App Info > Battery > No restrictions.
3.  **Lock in Recents**: Open the task switcher and "lock" the app.

## UI Style Guide
- **Background**: `#FFF8EC` (Cream)
- **Primary/Text**: `#2A1F4E` (Deep Indigo)
- **Accent**: `#FF4F7B` (Coral Pink)
- **Cards**: White with 1px beige border, 24px corner radius.
- **Buttons**: Pill-shaped indigo with a coral bottom edge.

## Security
- **Auth Storage**: Supabase session is stored in the Android Keystore.
- **WhatsApp State**: Stored in the app's internal private storage; Android Backup is disabled.
- **No Service Role**: The app uses the Anon key only; RLS ensures users only see their own rows.
