'use strict';

/**
 * Servidor MVP: sirve public/ (dashboard + puente) y hace relay WebSocket
 * de muestras de frecuencia cardíaca.
 *
 * Protocolo (JSON por WebSocket, mismo puerto que HTTP):
 *   Puente/simulador -> servidor : {type:"hr", bpm, ts, source, rr?}
 *   Servidor -> dashboard        : {type:"hr", bpm, ts, source, rr?}   (relay)
 *   Servidor -> cliente nuevo    : {type:"history", samples:[...]}     (buffer de sesión)
 *   Página /log -> servidor      : {type:"subscribe-log"}
 *   Servidor -> suscriptores     : {type:"logs", entries:[...]} y luego {type:"log", ts, level, text, bpm?}
 *
 * Sin base de datos: el buffer vive en memoria (últimas MAX_SAMPLES muestras).
 * Despliegue: cualquier host Node; escucha en process.env.PORT || 8080.
 */

const http = require('http');
const fs = require('fs');
const path = require('path');
const { WebSocketServer, WebSocket } = require('ws');

const PORT = process.env.PORT || 8080;
const PUBLIC_DIR = path.join(__dirname, '..', 'public');
const MAX_SAMPLES = 7200; // ~2 h a 1 muestra/segundo
const MAX_LOGS = 500;

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

/** Buffer de la sesión en curso (se reinicia si el servidor se reinicia). */
const samples = [];
let lastSample = null;
/** Registro de eventos recientes para la página /log. */
const logs = [];
/** Estadísticas por fuente, solo para enriquecer el log: {lastBpm, lastRecv, n, sum, min, max}. */
const bySource = new Map();

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');

  if (url.pathname === '/health') {
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify({
      ok: true,
      clients: wss.clients.size,
      samples: samples.length,
      lastSample,
      uptimeSec: Math.round(process.uptime()),
    }));
    return;
  }

  // Rutas amigables
  let pathname = url.pathname;
  if (pathname === '/') pathname = '/dashboard.html';
  if (pathname === '/bridge') pathname = '/bridge.html';
  if (pathname === '/dashboard') pathname = '/dashboard.html';
  if (pathname === '/log') pathname = '/log.html';

  const filePath = path.normalize(path.join(PUBLIC_DIR, pathname));
  if (!filePath.startsWith(PUBLIC_DIR)) {
    res.writeHead(403); res.end('Forbidden'); return;
  }

  fs.readFile(filePath, (err, data) => {
    if (err) { res.writeHead(404); res.end('Not found'); return; }
    res.writeHead(200, {
      'Content-Type': MIME[path.extname(filePath)] || 'application/octet-stream',
      'Cache-Control': 'no-cache',
    });
    res.end(data);
  });
});

const wss = new WebSocketServer({ server });

function broadcast(obj, except) {
  const msg = JSON.stringify(obj);
  for (const client of wss.clients) {
    if (client !== except && client.readyState === WebSocket.OPEN) {
      client.send(msg);
    }
  }
}

/** Registra un evento y lo envía a las páginas /log suscritas. */
function log(level, text, bpm) {
  const entry = { type: 'log', ts: Date.now(), level, text };
  if (bpm != null) entry.bpm = bpm;
  logs.push(entry);
  if (logs.length > MAX_LOGS) logs.splice(0, logs.length - MAX_LOGS);
  const msg = JSON.stringify(entry);
  for (const client of wss.clients) {
    if (client.wantsLog && client.readyState === WebSocket.OPEN) client.send(msg);
  }
}

wss.on('connection', (ws, req) => {
  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });
  const who = (req.socket.remoteAddress || '?').replace(/^::ffff:/, '');

  // Histórico reciente para dashboards que se conectan tarde.
  ws.send(JSON.stringify({ type: 'history', samples }));
  log('info', `cliente conectado ${who} · historial enviado (${samples.length} muestras) · clientes: ${wss.clients.size}`);
  ws.on('close', () => log('info', `cliente desconectado ${who} · clientes: ${wss.clients.size}`));

  ws.on('message', (raw) => {
    let msg;
    try { msg = JSON.parse(raw.toString()); } catch { log('warn', `mensaje descartado de ${who}: JSON inválido`); return; }
    if (msg && msg.type === 'subscribe-log') {
      ws.wantsLog = true;
      ws.send(JSON.stringify({ type: 'logs', entries: logs }));
      log('info', `${who} suscrito al log`);
      return;
    }
    if (!msg || msg.type !== 'hr') { log('warn', `mensaje descartado de ${who}: tipo «${msg && msg.type}»`); return; }

    const bpm = Number(msg.bpm);
    if (!Number.isFinite(bpm) || bpm < 20 || bpm > 250) {
      log('error', `muestra rechazada de ${who}: bpm fuera de rango (${msg.bpm})`);
      return;
    }

    const sample = {
      type: 'hr',
      bpm: Math.round(bpm),
      ts: Number.isFinite(msg.ts) ? msg.ts : Date.now(),
      source: typeof msg.source === 'string' ? msg.source.slice(0, 32) : 'unknown',
    };
    if (Array.isArray(msg.rr) && msg.rr.length) {
      sample.rr = msg.rr.filter((v) => Number.isFinite(v)).slice(0, 16);
    }

    samples.push(sample);
    if (samples.length > MAX_SAMPLES) samples.splice(0, samples.length - MAX_SAMPLES);
    lastSample = sample;

    broadcast(sample, ws);

    const now = Date.now();
    const st = bySource.get(sample.source) ||
      { lastBpm: null, lastRecv: null, n: 0, sum: 0, min: Infinity, max: -Infinity };
    const delta = st.lastBpm == null ? null : sample.bpm - st.lastBpm;
    const gapMs = st.lastRecv == null ? null : now - st.lastRecv;
    st.lastBpm = sample.bpm; st.lastRecv = now;
    st.n++; st.sum += sample.bpm;
    st.min = Math.min(st.min, sample.bpm); st.max = Math.max(st.max, sample.bpm);
    bySource.set(sample.source, st);
    const latency = now - sample.ts;

    const parts = [`hr ${sample.bpm} bpm`];
    if (delta != null) parts.push(`Δ ${delta > 0 ? '+' : ''}${delta}`);
    parts.push(`prom ${Math.round(st.sum / st.n)}`, `mín ${st.min}`, `máx ${st.max}`);
    if (gapMs != null) parts.push(`+${(gapMs / 1000).toFixed(1)} s`);
    if (latency >= 0 && latency < 60000) parts.push(`lat ${latency} ms`);
    parts.push(`fuente ${sample.source} #${st.n}`);
    if (sample.rr) parts.push(`rr [${sample.rr.join(', ')}]`);
    parts.push(`buffer ${samples.length}`);
    log('hr', parts.join(' · '), sample.bpm);
  });
});

// Limpia conexiones muertas (pestañas cerradas sin aviso, etc.).
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) { ws.terminate(); continue; }
    ws.isAlive = false;
    ws.ping();
  }
}, 30000);
wss.on('close', () => clearInterval(heartbeat));

server.listen(PORT, () => {
  console.log(`huawei-watch-realtime escuchando en http://localhost:${PORT}`);
  console.log(`  dashboard: http://localhost:${PORT}/`);
  console.log(`  puente:    http://localhost:${PORT}/bridge`);
  console.log(`  salud:     http://localhost:${PORT}/health`);
});
