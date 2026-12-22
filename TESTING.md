# WA Bridge — testing checklist

Use a **spare WhatsApp number** for every test. Never your main number.

1. **Runtime test** — Install the debug APK, sign in, tap Start. Home shows
   Connecting/Scan QR and Logs show the embedded Node version (v24.x) and
   Baileys import OK, with no native-library load error.
2. **Pair with spare number** — Connect screen: scan QR (or use pairing
   code) from the spare number's WhatsApp → Linked devices. Status becomes
   Connected and shows the linked number. Queue a test message to your own
   main number; it arrives after the configured delay.
3. **Kill app, service restarts** — Swipe the app from recents (and, if your
   OEM allows, force-stop is *not* used). The "WhatsApp bridge running"
   notification stays / returns and status reconnects without re-pairing.
4. **Airplane mode queue** — Turn airplane mode ON, queue a message (Queue
   screen or insert a `pending` row in Supabase), wait 1 minute, turn
   airplane mode OFF. The message sends automatically and the row becomes
   `sent` with `sent_at` set.
5. **Reboot auto-start** — Enable "Start on boot", reboot the phone, unlock
   it, wait ~1 minute. The bridge notification appears and status returns to
   Connected without opening the app.

Also verify: a second Supabase user cannot see/claim the first user's rows
(RLS), cancelling a pending row prevents sending, and exceeding the daily
cap leaves rows pending instead of failing them.
