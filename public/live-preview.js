const ZONE_TARGETS = [102, 124, 143, 162, 179];
const HISTORY_TARGETS = [96, 108, 126, 148, 165, 180, 156, 136, 144, 143];
const PHASE_SECONDS = 90;
const SAMPLE_INTERVAL = 1000;
const HISTORY_SECONDS = HISTORY_TARGETS.length * PHASE_SECONDS;
const SOURCE = 'simulator';

export function startPreview(receive, setPaused) {
  let bpm = HISTORY_TARGETS[0];
  let sampleTime = Date.now() - (HISTORY_SECONDS + 1) * SAMPLE_INTERVAL;
  let targetZone = 2;
  let manualZone = 'auto';
  let paused = false;
  let ticks = 0;

  function sample(target, smoothing) {
    bpm += (target - bpm) * smoothing + (Math.random() - 0.5) * 2.2;
    sampleTime += SAMPLE_INTERVAL;
    return { type: 'hr', bpm: Math.round(bpm), ts: sampleTime, source: SOURCE };
  }

  const history = Array.from({ length: HISTORY_SECONDS + 1 }, (_, i) =>
    sample(HISTORY_TARGETS[Math.floor(i / PHASE_SECONDS)] ?? HISTORY_TARGETS.at(-1), 0.07));
  receive({ type: 'history', samples: history });

  function updateEnvironment() {
    const ts = Date.now();
    receive({ type: 'env', tempC: 22 + Math.sin(ticks / 25), ts, source: SOURCE });
    // Fixed example location at La Minerva, Guadalajara.
    receive({ type: 'location', lat: 20.6749, lon: -103.3871, alt: 1560,
      speed: 2.5 + Math.sin(ticks / 12), ts, source: SOURCE });
  }
  updateEnvironment();

  function tick() {
    if (paused) return;
    ticks++;
    if (manualZone === 'auto' && ticks % 18 === 0) targetZone = (targetZone + 1) % ZONE_TARGETS.length;
    receive(sample(ZONE_TARGETS[targetZone], 0.24));
    if (ticks % 10 === 0) updateEnvironment();
  }
  setInterval(tick, SAMPLE_INTERVAL);

  function sendState() {
    if (window.parent === window) return;
    window.parent.postMessage({ type: 'wristwave-preview-state', zone: manualZone, paused }, location.origin);
  }

  window.addEventListener('message', (event) => {
    if (event.origin !== location.origin || event.source !== window.parent ||
        event.data?.type !== 'wristwave-preview-control') return;
    const { zone, togglePaused } = event.data;
    if (zone === 'auto') {
      manualZone = zone;
    } else if (ZONE_TARGETS.some((_, index) => String(index) === zone)) {
      manualZone = zone;
      targetZone = Number(zone);
    }
    if (togglePaused) {
      paused = !paused;
      if (!paused) tick();
      setPaused(paused);
    }
    sendState();
  });
  sendState();
}
