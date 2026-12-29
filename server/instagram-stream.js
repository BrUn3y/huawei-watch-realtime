'use strict';

const { spawn } = require('node:child_process');
const { WebSocket, WebSocketServer } = require('ws');

const MAX_BUFFER = 4 * 1024 * 1024;
const LOOPBACK_IPS = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1']);
const LOOPBACK_HOSTS = new Set(['localhost', '127.0.0.1', '[::1]']);
const CROP = 'crop=w=min(iw\\,trunc(ih*9/32)*2):h=ih';
const VERTICAL = 'scale=720:1280:force_original_aspect_ratio=decrease:force_divisible_by=2,pad=720:1280:(ow-iw)/2:(oh-ih)/2,setsar=1';

function isLocalInstagramRequest(request) {
  if (!LOOPBACK_IPS.has(request.socket.remoteAddress)) return false;
  try {
    const origin = new URL(request.headers.origin);
    return (origin.protocol === 'http:' || origin.protocol === 'https:') &&
      LOOPBACK_HOSTS.has(origin.hostname) && origin.host === request.headers.host;
  } catch {
    return false;
  }
}

function instagramDestination(message) {
  if (message?.type !== 'start' || typeof message.url !== 'string' || typeof message.key !== 'string') return null;
  const key = message.key.trim();
  if (!/^[\x21-\x7e]{1,4096}$/.test(key)) return null;
  try {
    const url = new URL(message.url.trim());
    const instagramHost = url.hostname === 'live-upload.instagram.com' ||
      /^edgetee-upload-[a-z0-9-]+\.xx\.fbcdn\.net$/.test(url.hostname);
    if (url.protocol !== 'rtmps:' || !instagramHost || (url.port && url.port !== '443') ||
        url.username || url.password || url.search || url.hash || !/^\/rtmp\/?$/.test(url.pathname)) return null;
    url.pathname = '/rtmp/';
    return { url: url.href, key };
  } catch {
    return null;
  }
}

function startEncoder({ url, key }) {
  return spawn('ffmpeg', [
    '-hide_banner', '-nostats', '-loglevel', 'error', '-progress', 'pipe:1',
    '-f', 'webm', '-i', 'pipe:0',
    '-f', 'lavfi', '-i', 'anullsrc=channel_layout=stereo:sample_rate=44100',
    '-map', '0:v:0', '-map', '1:a:0', '-vf', `${CROP},${VERTICAL}`,
    '-c:v', 'libx264', '-preset', 'veryfast', '-tune', 'zerolatency', '-pix_fmt', 'yuv420p',
    '-r', '30', '-g', '60', '-b:v', '3500k', '-maxrate', '4000k', '-bufsize', '8000k',
    '-c:a', 'aac', '-b:a', '128k', '-shortest', '-f', 'flv',
    '-flvflags', 'no_duration_filesize', '-rtmp_playpath', key, url,
  ], { stdio: ['pipe', 'pipe', 'ignore'], windowsHide: true });
}

function createInstagramServer(encode = startEncoder) {
  const streams = new WebSocketServer({ noServer: true, maxPayload: MAX_BUFFER });
  let activeEncoder;

  streams.on('connection', (socket) => {
    let encoder;
    let stopped = false;
    let sending = false;
    let progress = '';
    const timeout = setTimeout(() => fail('Instagram tardó en recibir la señal. Revisa la conexión y la clave.'), 25000);
    timeout.unref();

    function notify(type, message) {
      if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ type, message }));
    }

    function stop() {
      if (stopped) return;
      stopped = true;
      clearTimeout(timeout);
      if (!encoder || encoder.exitCode !== null || encoder.signalCode !== null) return;
      encoder.stdin.end();
      const killTimeout = setTimeout(() => encoder.kill('SIGKILL'), 2000);
      killTimeout.unref();
      encoder.once('close', () => clearTimeout(killTimeout));
    }

    function fail(message) {
      if (stopped) return;
      notify('error', message);
      stop();
      socket.close(1011);
    }

    socket.on('error', stop);
    socket.on('close', stop);
    socket.on('message', (data, binary) => {
      if (stopped) return;
      if (encoder) {
        if (!binary || encoder.stdin.writableLength + data.length > MAX_BUFFER) {
          fail('El envío se detuvo porque el video no se pudo procesar a tiempo.');
          return;
        }
        encoder.stdin.write(data);
        return;
      }

      let destination;
      if (!binary && data.length < 10000) {
        try { destination = instagramDestination(JSON.parse(data.toString())); } catch { /* mensaje inválido */ }
      }
      if (!destination) {
        fail('Pega la URL RTMPS y la clave que aparecen en Instagram Live Producer.');
        return;
      }
      if (activeEncoder) {
        fail('Ya hay un envío a Instagram abierto en este servidor.');
        return;
      }
      try {
        activeEncoder = encoder = encode(destination);
      } catch {
        fail('No se pudo abrir FFmpeg.');
        return;
      }

      encoder.once('spawn', () => notify('ready'));
      encoder.once('error', (error) => fail(error.code === 'ENOENT'
        ? 'Instala FFmpeg en la computadora donde corre el servidor.' : 'No se pudo abrir FFmpeg.'));
      encoder.stdin.on('error', () => fail('Se cortó el envío a Instagram. Revisa la URL y la clave de esta sesión.'));
      encoder.once('close', () => {
        activeEncoder = undefined;
        fail('FFmpeg cerró el envío. Revisa la URL y la clave de esta sesión en Instagram.');
      });
      encoder.stdout.on('data', (chunk) => {
        if (sending || stopped) return;
        progress += chunk;
        if (!/^frame=\s*[1-9]\d*\s*$/m.test(progress)) return;
        sending = true;
        clearTimeout(timeout);
        notify('sending');
      });
    });
  });

  return streams;
}

module.exports = { createInstagramServer, isLocalInstagramRequest, startEncoder };
