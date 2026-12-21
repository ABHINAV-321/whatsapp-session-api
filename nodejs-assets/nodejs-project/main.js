import rn_bridge from 'rn-bridge';
import makeWASocket, { 
  useMultiFileAuthState, 
  DisconnectReason, 
  Browsers,
  makeCacheableSignalKeyStore
} from '@whiskeysockets/baileys';
import { createClient } from '@supabase/supabase-js';
import pino from 'pino';
import path from 'path';
import fs from 'fs';

const logger = pino({ level: 'info' });
let sock = null;
let supabase = null;
let workerActive = false;
let config = {
  minDelay: 2000,
  maxDelay: 6000,
  maxAgeHours: 6
};

// 1. Initialize Supabase
function initSupabase(url, anonKey, access_token) {
  supabase = createClient(url, anonKey, {
    global: { headers: { Authorization: `Bearer ${access_token}` } }
  });
}

// 2. WhatsApp Connection
async function connectToWhatsApp(authPath) {
  const { state, saveCreds } = await useMultiFileAuthState(authPath);
  
  sock = makeWASocket({
    auth: {
      creds: state.creds,
      keys: makeCacheableSignalKeyStore(state.keys, logger)
    },
    printQRInTerminal: false,
    logger,
    browser: Browsers.ubuntu('Chrome'),
    markOnlineOnConnect: false
  });

  sock.ev.on('connection.update', (update) => {
    const { connection, lastDisconnect, qr } = update;
    
    if (qr) {
      rn_bridge.channel.send({ type: 'qr', data: qr });
    }

    if (connection === 'close') {
      const shouldReconnect = lastDisconnect?.error?.output?.statusCode !== DisconnectReason.loggedOut;
      rn_bridge.channel.send({ type: 'status', data: 'disconnected', reconnecting: shouldReconnect });
      if (shouldReconnect) connectToWhatsApp(authPath);
    } else if (connection === 'open') {
      rn_bridge.channel.send({ type: 'status', data: 'connected', user: sock.user });
      startWorker();
    }
  });

  sock.ev.on('creds.update', saveCreds);
}

// 3. Supabase Worker
async function startWorker() {
  if (workerActive || !supabase) return;
  workerActive = true;
  
  while (workerActive) {
    try {
      if (sock?.ws?.readyState !== 1) { // 1 = OPEN
        await new Promise(r => setTimeout(r, 5000));
        continue;
      }

      // RPC call to claim messages
      const { data: messages, error } = await supabase.rpc('claim_messages', {
        max_rows: 1,
        expire_hours: config.maxAgeHours
      });

      if (error) throw error;

      if (messages && messages.length > 0) {
        const msg = messages[0];
        try {
          // Send message
          const jid = `${msg.to_number.replace(/\D/g, '')}@s.whatsapp.net`;
          await sock.sendMessage(jid, { text: msg.text });

          // Update status to sent
          await supabase.from('scheduled_messages')
            .update({ status: 'sent', sent_at: new Date().toISOString() })
            .eq('id', msg.id);

          rn_bridge.channel.send({ type: 'log', message: `Sent to ${msg.to_number}` });
        } catch (sendErr) {
          await supabase.from('scheduled_messages')
            .update({ 
              status: msg.attempts >= 2 ? 'failed' : 'pending', 
              attempts: msg.attempts + 1,
              last_error: sendErr.message 
            })
            .eq('id', msg.id);
        }

        // Random delay (2-6s)
        const delay = Math.floor(Math.random() * (config.maxDelay - config.minDelay + 1)) + config.minDelay;
        await new Promise(r => setTimeout(r, delay));
      } else {
        // Idle wait
        await new Promise(r => setTimeout(r, 30000));
      }
    } catch (err) {
      rn_bridge.channel.send({ type: 'log', message: `Worker error: ${err.message}` });
      await new Promise(r => setTimeout(r, 10000));
    }
  }
}

// 4. Bridge Listeners
rn_bridge.channel.on('message', async (msg) => {
  switch (msg.type) {
    case 'start':
      initSupabase(msg.supabaseUrl, msg.supabaseKey, msg.token);
      connectToWhatsApp(msg.authPath);
      break;
    case 'stop':
      workerActive = false;
      sock?.end();
      break;
    case 'config':
      config = { ...config, ...msg.data };
      break;
    case 'logout':
      await sock?.logout();
      fs.rmSync(msg.authPath, { recursive: true, force: true });
      process.exit(0);
      break;
  }
});

rn_bridge.channel.send({ type: 'status', data: 'node-ready' });
