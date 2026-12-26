'use strict';

/**
 * Servidor MVP: sirve public/ (dashboard + puente) y hace relay WebSocket
 * de muestras de frecuencia cardíaca.
 *
 * Protocolo (JSON por WebSocket, mismo puerto que HTTP):
 *   Puente/simulador -> servidor : {type:"hr", bpm, ts, source, rr?}
 *   Servidor -> dashboard        : {type:"hr", bpm, ts, source, rr?}   (relay)
 *   Servidor -> cliente nuevo    : {type:"history", samples:[...]}     (buffer de sesión)
 *
 * Sin base de datos: el buffer vive en memoria (últimas MAX_SAMPLES muestras).
 * Despliegue: cualquier host Node; escucha en process.env.PORT || 8080.
 */

const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { WebSocketServer, WebSocket } = require('ws');
const QRCode = require('qrcode');

const PORT = process.env.PORT || 8080;
const PUBLIC_DIR = path.join(__dirname, '..', 'public');
const MAX_SAMPLES = 7200; // ~2 h a 1 muestra/segundo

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

/**
 * IP LAN principal de esta máquina (para que el celular alcance el servidor
 * en la misma red WiFi/hotspot). Se recalcula en cada llamada: la IP puede
 * cambiar si la compu se conecta al hotspot después de arrancar el servidor.
 * Prefiere rangos privados típicos de casa/hotspot: 192.168 > 10 > 172.16-31.
 */
function detectLanIp() {
  const candidates = [];
  for (const addrs of Object.values(os.networkInterfaces())) {
    for (const addr of addrs || []) {
      if (addr.family !== 'IPv4' || addr.internal) continue;
      if (addr.address.startsWith('169.254.')) continue; // link-local, inútil
      candidates.push(addr.address);
    }
  }
  const rank = (ip) =>
    ip.startsWith('192.168.') ? 0 :
    ip.startsWith('10.') ? 1 :
    /^172\.(1[6-9]|2\d|3[01])\./.test(ip) ? 2 : 3;
  candidates.sort((a, b) => rank(a) - rank(b));
  return candidates[0] || null;
}

/**
 * URL WebSocket que debe usar la app para conectarse, según cómo se llegó
 * a este servidor:
 * - Host público (p. ej. Render tras proxy HTTPS): wss://<host>
 * - Red local: ws://<IP LAN>:<puerto>
 * - Sin IP LAN y host local: null (no hay nada que escanear)
 */
function wsUrlFor(req) {
  const host = (req.headers.host || '').toLowerCase();
  const hostname = host.replace(/:\d+$/, '').replace(/^\[|\]$/g, '');
  const isLocalHost = hostname === 'localhost' || hostname === '127.0.0.1' ||
    hostname === '::1' || /^\d+\.\d+\.\d+\.\d+$/.test(hostname);
  if (host && !isLocalHost) return `wss://${host}`;
  const lanIp = detectLanIp();
  return lanIp ? `ws://${lanIp}:${PORT}` : null;
}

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
      lanIp: detectLanIp(),
      wsUrl: wsUrlFor(req),
    }));
    return;
  }

  // QR con la URL WebSocket para configurar la app escaneando desde el
  // dashboard. Sin caché: la IP LAN puede cambiar entre redes.
  if (url.pathname === '/qr.svg') {
    const wsUrl = wsUrlFor(req);
    if (!wsUrl) { res.writeHead(404); res.end('No LAN IP'); return; }
    QRCode.toString(wsUrl, {
      type: 'svg', errorCorrectionLevel: 'M', margin: 1,
      color: { dark: '#000000', light: '#ffffff' },
    }).then((svg) => {
      res.writeHead(200, {
        'Content-Type': 'image/svg+xml',
        'Cache-Control': 'no-store',
      });
      res.end(svg);
    }).catch(() => { res.writeHead(500); res.end('QR error'); });
    return;
  }

  // Rutas amigables
  let pathname = url.pathname;
  if (pathname === '/') pathname = '/dashboard.html';
  if (pathname === '/bridge') pathname = '/bridge.html';
  if (pathname === '/dashboard') pathname = '/dashboard.html';
  if (pathname === '/live') pathname = '/live.html';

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

wss.on('connection', (ws) => {
  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });

  // Histórico reciente para dashboards que se conectan tarde.
  ws.send(JSON.stringify({ type: 'history', samples }));

  ws.on('message', (raw) => {
    let msg;
    try { msg = JSON.parse(raw.toString()); } catch { return; }
    if (!msg || msg.type !== 'hr') return;

    const bpm = Number(msg.bpm);
    if (!Number.isFinite(bpm) || bpm < 20 || bpm > 250) return;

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
  console.log(`  live 9:16: http://localhost:${PORT}/live`);
  console.log(`  puente:    http://localhost:${PORT}/bridge`);
  console.log(`  salud:     http://localhost:${PORT}/health`);
  const lanIp = detectLanIp();
  if (lanIp) {
    console.log(`  en tu red: http://${lanIp}:${PORT}/  (dashboard desde el celular)`);
    console.log(`  app:       ws://${lanIp}:${PORT}  (o escanea el QR del dashboard)`);
  }
});
