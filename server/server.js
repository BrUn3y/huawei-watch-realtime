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
const path = require('path');
const { WebSocketServer, WebSocket } = require('ws');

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
  console.log(`  puente:    http://localhost:${PORT}/bridge`);
  console.log(`  salud:     http://localhost:${PORT}/health`);
});
