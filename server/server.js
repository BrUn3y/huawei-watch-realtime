'use strict';

/**
 * Servidor MVP: sirve public/ (dashboard + puente) y hace relay WebSocket
 * de muestras de frecuencia cardíaca.
 *
 * Protocolo (JSON por WebSocket, mismo puerto que HTTP):
 *   Puente/simulador -> servidor : {type:"hr", bpm, ts, source, rr?}
 *   Servidor -> dashboard        : {type:"hr", bpm, ts, source, rr?}   (relay)
 *   Servidor -> cliente nuevo    : {type:"history", samples:[...]}     (buffer de sesión)
 *   Puente -> servidor           : {type:"location", lat, lon, alt?, speed?,
 *                                   accuracy?, ts, source}  (solo si el usuario
 *                                   activó compartir ubicación en la app)
 *   Puente -> servidor           : {type:"location", state:"off", ts}
 *                                   (compartir ubicación desactivado)
 *   Puente -> servidor           : {type:"env", tempC, ts, source}
 *                                   (temperatura ambiente del celular)
 *   Servidor -> dashboards       : location/env relayados tal cual (validados);
 *                                   al cliente nuevo se le manda la última
 *                                   ubicación/entorno conocidos tras el historial
 *   Puente -> servidor           : {type:"video", state:"on"|"off", ts,
 *                                   source:"android-bridge"} (cámara del celular)
 *   Servidor -> dashboards       : video relayado; el último estado conocido
 *                                   se manda al cliente nuevo tras
 *                                   history/location/env. Si el puente que
 *                                   anunció video se desconecta, se emite
 *                                   video "off" y se limpia el estado.
 *   Señalización WebRTC (relay DIRIGIDO, nunca broadcast):
 *     {type:"webrtc", from:"bridge"|"viewer", to:"bridge"|"viewer",
 *      viewerId:"<id>", kind:"hello"|"offer"|"answer"|"ice"|"bye",
 *      sdp?:string, candidate?:{candidate:string, sdpMid:string|null,
 *      sdpMLineIndex:number}}
 *     El viewer manda "hello" al puente, el puente responde "offer", el
 *     viewer contesta "answer" y ambos intercambian "ice" (video recvonly).
 *     to:"bridge" va solo al cliente que anunció video "on"; to:"viewer"
 *     va solo al cliente cuyo viewerId (registrado en su "hello") coincide.
 *     El media WebRTC va peer-to-peer: el servidor solo señaliza.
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
const { connectionDetails } = require('./connection');
const { createInstagramServer, isLocalInstagramRequest } = require('./instagram-stream');

const PORT = process.env.PORT || 8080;
const PUBLIC_DIR = path.join(__dirname, '..', 'public');
const VISION_DIR = path.dirname(require.resolve('@mediapipe/tasks-vision'));
const VISION_ASSETS = new Set([
  'vision_bundle.mjs',
  'wasm/vision_wasm_internal.js',
  'wasm/vision_wasm_internal.wasm',
  'wasm/vision_wasm_nosimd_internal.js',
  'wasm/vision_wasm_nosimd_internal.wasm',
]);
const MAX_SAMPLES = 7200; // ~2 h a 1 muestra/segundo

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.wasm': 'application/wasm',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

/** Buffer de la sesión en curso (se reinicia si el servidor se reinicia). */
const samples = [];
let lastSample = null;
/** Última ubicación/entorno conocidos (para dashboards que llegan tarde). */
let lastLocation = null;
let lastEnv = null;
/**
 * Último estado de video anunciado por el puente ({type:"video",...}) o
 * null si nunca se anunció. Se manda a cada cliente nuevo para que un
 * viewer tardío sepa si la cámara está encendida (y un viewer que se
 * reconecta se entere si se apagó mientras estaba fuera).
 */
let lastVideoState = null;
let videoFilterEnabled = false;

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

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://localhost');

  if (url.pathname === '/api/connection') {
    res.setHeader('Content-Type', 'application/json; charset=utf-8');
    res.setHeader('Cache-Control', 'no-store');
    try {
      // El navegador aporta su origen para conservar HTTPS detrás de un proxy.
      const origin = url.searchParams.get('origin');
      if (!origin || origin.length > 2048) throw new Error('Origen inválido');
      res.end(JSON.stringify(await connectionDetails(origin)));
    } catch {
      res.writeHead(400);
      res.end(JSON.stringify({ error: 'No se pudo generar la dirección del servidor.' }));
    }
    return;
  }

  if (url.pathname === '/health') {
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify({
      ok: true,
      clients: wss.clients.size,
      samples: samples.length,
      lastSample,
      // Solo marcas de tiempo: las coordenadas no se exponen en /health.
      lastLocationTs: lastLocation ? lastLocation.ts : null,
      lastEnvTs: lastEnv ? lastEnv.ts : null,
      // Solo el booleano: sin viewerIds ni datos de señalización.
      videoOn: !!(lastVideoState && lastVideoState.state === 'on'),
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

  const visionPrefix = '/video-filter/';
  const visionAsset = pathname.startsWith(visionPrefix) ? pathname.slice(visionPrefix.length) : '';
  const isVisionAsset = VISION_ASSETS.has(visionAsset);
  const filePath = isVisionAsset ? path.join(VISION_DIR, visionAsset) : path.normalize(path.join(PUBLIC_DIR, pathname));
  if (!isVisionAsset && !filePath.startsWith(PUBLIC_DIR)) {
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

const wss = new WebSocketServer({ noServer: true });
const instagram = createInstagramServer();

server.on('upgrade', (request, socket, head) => {
  const instagramRequest = request.url.split('?')[0] === '/instagram-stream';
  if (instagramRequest && !isLocalInstagramRequest(request)) {
    socket.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
    return;
  }
  const target = instagramRequest ? instagram : wss;
  target.handleUpgrade(request, socket, head, (client) => target.emit('connection', client, request));
});

function broadcast(obj, except) {
  const msg = JSON.stringify(obj);
  for (const client of wss.clients) {
    if (client !== except && client.readyState === WebSocket.OPEN) {
      client.send(msg);
    }
  }
}

/** Cliente puente que anunció video "on" (destino de to:"bridge"), o null. */
function findVideoBridge(except) {
  for (const client of wss.clients) {
    if (client !== except && client.isVideoBridge &&
        client.readyState === WebSocket.OPEN) {
      return client;
    }
  }
  return null;
}

/**
 * Viewer registrado con ese viewerId (destino de to:"viewer"), o null.
 * Si hubiera dos sockets con el mismo id (reconexión con el viejo aún
 * abierto), gana el más reciente.
 */
function findViewer(viewerId, except) {
  let found = null;
  for (const client of wss.clients) {
    if (client !== except && client.viewerId === viewerId &&
        client.readyState === WebSocket.OPEN) {
      found = client;
    }
  }
  return found;
}

const WEBRTC_KINDS = new Set(['hello', 'offer', 'answer', 'ice', 'bye']);

/**
 * Valida y reconstruye un mensaje de señalización WebRTC con solo los
 * campos del protocolo; devuelve null si no cumple. Direcciones válidas:
 * hello/answer viewer->bridge, offer bridge->viewer, ice/bye en ambos
 * sentidos.
 */
function sanitizeWebrtc(msg) {
  if (!WEBRTC_KINDS.has(msg.kind)) return null;
  if (typeof msg.viewerId !== 'string' || !msg.viewerId ||
      msg.viewerId.length > 64) return null;
  const fromViewer = msg.from === 'viewer' && msg.to === 'bridge';
  const fromBridge = msg.from === 'bridge' && msg.to === 'viewer';
  if (!fromViewer && !fromBridge) return null;
  if ((msg.kind === 'hello' || msg.kind === 'answer') && !fromViewer) return null;
  if (msg.kind === 'offer' && !fromBridge) return null;

  const clean = {
    type: 'webrtc',
    from: msg.from,
    to: msg.to,
    viewerId: msg.viewerId,
    kind: msg.kind,
  };
  if (msg.kind === 'offer' || msg.kind === 'answer') {
    if (typeof msg.sdp !== 'string' || !msg.sdp ||
        msg.sdp.length > 65536) return null;
    clean.sdp = msg.sdp;
  }
  if (msg.kind === 'ice') {
    const c = msg.candidate;
    if (!c || typeof c !== 'object' ||
        typeof c.candidate !== 'string' || c.candidate.length > 1024) {
      return null;
    }
    if (c.sdpMid != null &&
        (typeof c.sdpMid !== 'string' || c.sdpMid.length > 64)) return null;
    clean.candidate = {
      candidate: c.candidate,
      sdpMid: c.sdpMid != null ? c.sdpMid : null,
      sdpMLineIndex: Number.isFinite(c.sdpMLineIndex)
        ? Math.max(0, Math.trunc(c.sdpMLineIndex)) : 0,
    };
  }
  return clean;
}

wss.on('connection', (ws) => {
  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });

  // Histórico reciente para dashboards que se conectan tarde.
  ws.send(JSON.stringify({ type: 'history', samples }));
  // Última ubicación/entorno conocidos: el cliente decide si están frescos.
  if (lastLocation) ws.send(JSON.stringify(lastLocation));
  if (lastEnv) ws.send(JSON.stringify(lastEnv));
  ws.send(JSON.stringify({ type: 'video-filter', enabled: videoFilterEnabled }));
  // Último estado de video: un viewer tardío (o que se reconecta) sabe
  // así si la cámara sigue encendida y puede mandar su "hello".
  if (lastVideoState) ws.send(JSON.stringify(lastVideoState));

  ws.on('message', (raw) => {
    let msg;
    try { msg = JSON.parse(raw.toString()); } catch { return; }
    if (!msg) return;

    if (msg.type === 'video-filter') {
      if (typeof msg.enabled !== 'boolean' || msg.enabled === videoFilterEnabled) return;
      videoFilterEnabled = msg.enabled;
      broadcast({ type: 'video-filter', enabled: videoFilterEnabled });
      return;
    }

    if (msg.type === 'video') {
      if (msg.state !== 'on' && msg.state !== 'off') return;
      const video = {
        type: 'video',
        state: msg.state,
        ts: Number.isFinite(msg.ts) ? msg.ts : Date.now(),
        source: typeof msg.source === 'string'
          ? msg.source.slice(0, 32) : 'android-bridge',
      };
      if (msg.state === 'on') {
        // Este cliente es el puente de video: destino de la señalización
        // to:"bridge". Si había otro puente marcado, deja de serlo.
        for (const client of wss.clients) {
          if (client !== ws) client.isVideoBridge = false;
        }
        ws.isVideoBridge = true;
      } else {
        // Un "off" solo apaga el video si viene del puente actual (o si
        // no hay puente activo): un viewer no puede matar el stream.
        if (!ws.isVideoBridge && findVideoBridge(ws)) return;
        ws.isVideoBridge = false;
      }
      lastVideoState = video;
      broadcast(video, ws);
      return;
    }

    if (msg.type === 'webrtc') {
      const clean = sanitizeWebrtc(msg);
      if (!clean) return;
      // El "hello" del viewer registra su viewerId en este socket: así
      // la señalización to:"viewer" encuentra a su único destinatario.
      if (clean.kind === 'hello') ws.viewerId = clean.viewerId;
      const target = clean.to === 'bridge'
        ? findVideoBridge(ws)
        : findViewer(clean.viewerId, ws);
      if (target) target.send(JSON.stringify(clean));
      return;
    }

    if (msg.type === 'location') {
      if (msg.state === 'off') {
        // El usuario desactivó compartir ubicación: olvidar y avisar ya,
        // para que dashboard/live oculten el mapa al instante.
        lastLocation = null;
        lastEnv = null;
        broadcast({ type: 'location', state: 'off', ts: Date.now() }, ws);
        return;
      }
      const lat = Number(msg.lat), lon = Number(msg.lon);
      if (!Number.isFinite(lat) || lat < -90 || lat > 90) return;
      if (!Number.isFinite(lon) || lon < -180 || lon > 180) return;
      const loc = {
        type: 'location',
        lat, lon,
        ts: Number.isFinite(msg.ts) ? msg.ts : Date.now(),
        source: typeof msg.source === 'string' ? msg.source.slice(0, 32) : 'unknown',
      };
      // Altitud (m s. n. m.), velocidad (m/s) y precisión (m): opcionales.
      if (Number.isFinite(msg.alt) && msg.alt > -500 && msg.alt < 9000) loc.alt = msg.alt;
      if (Number.isFinite(msg.speed) && msg.speed >= 0 && msg.speed < 60) loc.speed = msg.speed;
      if (Number.isFinite(msg.accuracy) && msg.accuracy >= 0 && msg.accuracy < 10000) {
        loc.accuracy = msg.accuracy;
      }
      lastLocation = loc;
      broadcast(loc, ws);
      return;
    }

    if (msg.type === 'env') {
      const tempC = Number(msg.tempC);
      if (!Number.isFinite(tempC) || tempC < -40 || tempC > 60) return;
      const env = {
        type: 'env',
        tempC,
        ts: Number.isFinite(msg.ts) ? msg.ts : Date.now(),
        source: typeof msg.source === 'string' ? msg.source.slice(0, 32) : 'unknown',
      };
      lastEnv = env;
      broadcast(env, ws);
      return;
    }

    if (msg.type !== 'hr') return;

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

  ws.on('close', () => {
    if (ws.isVideoBridge) {
      // El puente de video se fue (app cerrada, red caída): avisar a los
      // viewers para que cierren su RTCPeerConnection y vuelvan al mapa.
      ws.isVideoBridge = false;
      if (lastVideoState && lastVideoState.state === 'on') {
        lastVideoState = {
          type: 'video', state: 'off', ts: Date.now(),
          source: 'android-bridge',
        };
        broadcast(lastVideoState, ws);
      }
    } else if (ws.viewerId && !findViewer(ws.viewerId, ws)) {
      // Viewer que se fue sin "bye" (pestaña cerrada): avisar al puente
      // para que libere su PeerConnection de ese viewer. Si el mismo
      // viewerId ya se reconectó en otro socket, no se avisa.
      const bridge = findVideoBridge(ws);
      if (bridge) {
        bridge.send(JSON.stringify({
          type: 'webrtc', from: 'viewer', to: 'bridge',
          viewerId: ws.viewerId, kind: 'bye',
        }));
      }
    }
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
