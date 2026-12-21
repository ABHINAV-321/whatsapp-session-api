// PM2 process definition. dotenv is loaded here so `pm2 start ecosystem.config.cjs`
// picks up the same .env that local development uses.
require('dotenv').config()

module.exports = {
  apps: [
    {
      name: 'whatsapp-session-api',
      script: 'src/server.js',
      cwd: __dirname,
      interpreter: 'node',
      // Exactly one process: the app holds a Postgres advisory lock and a single
      // WhatsApp socket. Fork mode, never cluster.
      instances: 1,
      exec_mode: 'fork',
      autorestart: true,
      watch: false,
      max_memory_restart: '700M',
      kill_timeout: 12000,
      listen_timeout: 10000,
      min_uptime: '20s',
      max_restarts: 10,
      restart_delay: 3000,
      time: true,
      merge_logs: true,
      error_file: '/var/log/pm2/whatsapp-session-api-error.log',
      out_file: '/var/log/pm2/whatsapp-session-api-out.log',
      log_date_format: 'YYYY-MM-DD HH:mm:ss Z'
    }
  ]
}
