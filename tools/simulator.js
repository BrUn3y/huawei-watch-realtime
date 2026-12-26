'use strict';

/**
 * Simulador de entrenamiento: emite BPM realistas por WebSocket para probar
 * el dashboard sin reloj. Fases: calentamiento -> intervalos -> enfriamiento,
 * en bucle hasta Ctrl+C.
 *
 * Uso:
 *   node tools/simulator.js [--url ws://localhost:8080] [--speed 1]
 *   npm run simulate            (desde server/)
 *   npm run simulate -- --speed 10   (10x más rápido, para probar la gráfica)
 *   npm run simulate -- --location   (además emite ubicación GPS de ejemplo
 *                                     moviéndose en un circuito + temperatura,
 *                                     para previsualizar el mapa del dashboard
 *                                     y de /live sin celular)
 *   npm run simulate -- --location --temp 21.5
 */

const path = require('path');
const { createRequire } = require('module');
// `ws` vive en server/node_modules (única dependencia del proyecto).
const WebSocket = require(createRequire(path.join(__dirname, '..', 'server', 'package.json')).resolve('ws'));

const args = process.argv.slice(2);
function arg(name, fallback) {
  const i = args.indexOf(name);
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback;
}
const URL = arg('--url', process.env.WS_URL || 'ws://localhost:8080');
const SPEED = Math.max(0.1, Number(arg('--speed', '1')) || 1);
const WITH_LOCATION = process.argv.includes('--location');
const TEMP_C = Number(arg('--temp', '24.5')) || 24.5;

// Plan de entrenamiento: [duración en segundos, BPM objetivo al final de la fase, etiqueta]
const PLAN = [
  [180, 118, 'calentamiento'],
  [120, 148, 'ritmo base'],
  [60, 172, 'intervalo 1/4 · fuerte'],
  [90, 128, 'recuperación'],
  [60, 176, 'intervalo 2/4 · fuerte'],
  [90, 130, 'recuperación'],
  [60, 178, 'intervalo 3/4 · fuerte'],
  [90, 132, 'recuperación'],
  [60, 180, 'intervalo 4/4 · fuerte'],
  [180, 105, 'enfriamiento'],
  [60, 78, 'reposo'],
];

let bpm = 72;               // BPM actual simulado
let phaseIdx = 0;
let phaseElapsed = 0;       // segundos dentro de la fase
let phaseStartBpm = bpm;
let timer = null;
let tickCount = 0;

// Ubicación de ejemplo: circuito cerrado de ~400 m de radio en Zapopan,
// Jalisco (altitud ~1560 m s. n. m.), a ritmo de trote. Solo para
// previsualizar el mapa; no es la ubicación de nadie.
const SIM_CENTER = { lat: 20.7217, lon: -103.3918, alt: 1560 };
let simAngle = 0;

function locationTick(ws) {
  // ~3 m/s de trote sobre el circuito (circunferencia ~2.5 km).
  simAngle += 3 / 400;
  const lat = SIM_CENTER.lat + (400 / 111320) * Math.sin(simAngle);
  const lon = SIM_CENTER.lon +
    (400 / (111320 * Math.cos(SIM_CENTER.lat * Math.PI / 180))) * Math.cos(simAngle);
  const loc = {
    type: 'location',
    lat, lon,
    alt: SIM_CENTER.alt + Math.round(6 * Math.sin(simAngle * 3)),
    speed: 3 + 0.4 * Math.sin(simAngle * 5),
    accuracy: 5,
    ts: Date.now(),
    source: 'simulator',
  };
  if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(loc));
  if (tickCount % 10 === 0) {
    const env = {
      type: 'env',
      tempC: Math.round((TEMP_C + 0.3 * Math.sin(simAngle * 2)) * 10) / 10,
      ts: Date.now(),
      source: 'simulator',
    };
    if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(env));
  }
}

function tick(ws) {
  const [duration, target, label] = PLAN[phaseIdx];
  phaseElapsed += 1;

  // La FC persigue el objetivo con inercia (lag fisiológico) + ruido.
  const progress = Math.min(1, phaseElapsed / duration);
  const goal = phaseStartBpm + (target - phaseStartBpm) * progress;
  bpm += (goal - bpm) * 0.18 + (Math.random() - 0.5) * 2.4;
  bpm = Math.min(195, Math.max(45, bpm));

  const sample = { type: 'hr', bpm: Math.round(bpm), ts: Date.now(), source: 'simulator' };
  if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(sample));
  tickCount++;
  if (WITH_LOCATION) locationTick(ws);
  process.stdout.write(`\r${label.padEnd(26)} ${sample.bpm} bpm   `);

  if (phaseElapsed >= duration) {
    phaseIdx = (phaseIdx + 1) % PLAN.length;
    phaseElapsed = 0;
    phaseStartBpm = bpm;
    if (phaseIdx === 0) console.log('\n— fin del plan, repitiendo —');
  }
}

function connect() {
  const ws = new WebSocket(URL);
  ws.on('open', () => {
    console.log(`Simulador conectado a ${URL} (velocidad x${SPEED}). Ctrl+C para salir.`);
    timer = setInterval(() => tick(ws), 1000 / SPEED);
  });
  ws.on('close', () => {
    clearInterval(timer);
    console.log('\nDesconectado; reintentando en 2 s… (¿está corriendo el servidor?)');
    setTimeout(connect, 2000);
  });
  ws.on('error', (e) => console.error('\nError WebSocket:', e.message));
}
connect();
