'use strict';

// Interactive workout preview mirroring public/dashboard.html visual style
// and MetricsEngine formulas (pure client-side simulation, no server needed).

const ZONE_THRESHOLDS = [0.00, 0.60, 0.70, 0.80, 0.90];
const ZONES = [
  ['Z1 · Recovery',  '#7d8aa0', 102],
  ['Z2 · Base',      '#3fa7ff', 124],
  ['Z3 · Aerobic',   '#35d07f', 143],
  ['Z4 · Threshold', '#ffb02e', 162],
  ['Z5 · Max',       '#ff4747', 178],
];

const PROFILE = { ageYears: 35, weightKg: 75, sex: 'M', restHr: 60, maxHr: 190 };
const hexRgb = (hex) => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16));
const ZONE_RGB = ZONES.map((z) => hexRgb(z[1]));

const $ = (id) => document.getElementById(id);

function zoneIndexFor(bpm, maxHr = PROFILE.maxHr) {
  const pct = bpm / maxHr;
  let idx = 0;
  for (let i = 0; i < ZONE_THRESHOLDS.length; i++) {
    if (pct >= ZONE_THRESHOLDS[i]) idx = i;
  }
  return idx;
}

function keytelKcalPerMin(bpm) {
  const kj = -55.0969 + 0.6309 * bpm + 0.1988 * PROFILE.weightKg + 0.2017 * PROFILE.ageYears;
  return Math.max(0, kj / 4.184);
}

function banisterPerMin(hrr) {
  return hrr * 0.64 * Math.exp(1.92 * hrr);
}

function fmtClock(sec) {
  sec = Math.max(0, Math.round(sec));
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = sec % 60;
  const mm = String(m).padStart(2, '0');
  const ss = String(s).padStart(2, '0');
  return h ? `${h}:${mm}:${ss}` : `${mm}:${ss}`;
}

// --- Build UI elements ---
const CARD_DEFS = [
  ['statDuration',   'Duration',         (v) => fmtClock(v), false],
  ['statReserve',    '% Reserve',        (v) => Math.round(v) + '%', true],
  ['statAvg',        'Avg BPM',          (v) => String(Math.round(v)), false],
  ['statMax',        'Peak BPM',         (v) => String(Math.round(v)), false],
  ['statEdwards',    'TRIMP Edwards',    (v) => v.toFixed(1), true],
  ['statBanister',   'TRIMP Banister',   (v) => v.toFixed(1), true],
  ['statKcal',       'Calories (kcal)',  (v) => String(Math.round(v)), true],
  ['statKcalMin',    'kcal / min',       (v) => v.toFixed(1), false],
];

const cardsEl = $('demoCards');
if (cardsEl) {
  cardsEl.innerHTML = CARD_DEFS.map(([id, label, , hot]) => `
    <div class="stat${hot ? ' hot' : ''}">
      <div class="v" id="${id}">—</div>
      <div class="k">${label}</div>
    </div>`).join('');
}

const zonesEl = $('demoZones');
if (zonesEl) {
  zonesEl.innerHTML = ZONES.map((z) => `
    <div class="zrow">
      <div class="zhead">
        <span class="zname" style="color:${z[1]}">${z[0]}</span>
        <span class="ztime">00:00</span>
      </div>
      <div class="zbar">
        <div class="zfill" style="background:${z[1]}; box-shadow:0 0 12px ${z[1]}"></div>
      </div>
    </div>`).join('');
}

// Zone preset controls
let targetZone = 2; // Z3 · Aerobic default
let autoCycle = true;
let paused = false;

const zoneControlsEl = $('zoneControls');
if (zoneControlsEl) {
  zoneControlsEl.innerHTML = ZONES.map((z, i) => `
    <button type="button" class="zone-btn" data-zone="${i}" style="--btn-c:${z[1]}">
      Z${i + 1}
    </button>`).join('');
  zoneControlsEl.addEventListener('click', (ev) => {
    const btn = ev.target.closest('.zone-btn');
    if (!btn) return;
    autoCycle = false;
    targetZone = Number(btn.dataset.zone);
    updateZoneButtons();
  });
}

function updateZoneButtons() {
  document.querySelectorAll('.zone-btn').forEach((btn) => {
    const idx = Number(btn.dataset.zone);
    btn.classList.toggle('active', idx === targetZone);
  });
}
updateZoneButtons();

const toggleBtn = $('demoToggle');
if (toggleBtn) {
  toggleBtn.addEventListener('click', () => {
    paused = !paused;
    toggleBtn.textContent = paused ? '▶ Resume' : '⏸ Pause';
  });
}

// --- Seed realistic session history (~12 minutes) ---
const samples = [];
let zoneSeconds = [0, 0, 0, 0, 0];
let edwards = 0;
let banister = 0;
let kcal = 0;
let sumBpm = 0;
let maxBpm = 0;

function integrate(bpm, dtSec) {
  const zi = zoneIndexFor(bpm);
  zoneSeconds[zi] += dtSec;
  edwards += (dtSec / 60) * (zi + 1);
  const hrr = Math.min(1, Math.max(0, (bpm - PROFILE.restHr) / (PROFILE.maxHr - PROFILE.restHr)));
  banister += (dtSec / 60) * banisterPerMin(hrr);
  kcal += (dtSec / 60) * keytelKcalPerMin(bpm);
}

const nowInit = Date.now();
const seedSec = 420; // 7 min warm-up into aerobic/threshold
let simBpm = 92;

function seedWorkout() {
  for (let i = seedSec; i > 0; i--) {
    const ts = nowInit - i * 1000;
    const progress = (seedSec - i) / seedSec;
    let goal;
    if (progress < 0.2) goal = 104;
    else if (progress < 0.45) goal = 128;
    else if (progress < 0.72) goal = 148;
    else if (progress < 0.88) goal = 165;
    else goal = 144;
    simBpm += (goal - simBpm) * 0.06 + (Math.random() - 0.5) * 1.9;
    const bpm = Math.round(Math.max(58, Math.min(188, simBpm)));
    samples.push({ bpm, ts });
    sumBpm += bpm;
    if (bpm > maxBpm) maxBpm = bpm;
    integrate(bpm, 1);
  }
}
seedWorkout();

// Live ticker (1 sample/sec matching BLE watch stream)
let simTick = 0;
function pushSample() {
  if (paused) return;
  simTick++;
  if (autoCycle && simTick % 18 === 0) {
    targetZone = (targetZone + 1) % ZONES.length;
    updateZoneButtons();
  }
  const goal = ZONES[targetZone][2];
  simBpm += (goal - simBpm) * 0.14 + (Math.random() - 0.5) * 2.6;
  const bpm = Math.round(Math.max(58, Math.min(188, simBpm)));
  const last = samples[samples.length - 1];
  const ts = last ? last.ts + 1000 : Date.now();
  samples.push({ bpm, ts });
  if (samples.length > 900) samples.shift();
  sumBpm += bpm;
  if (bpm > maxBpm) maxBpm = bpm;
  integrate(bpm, 1);
  renderStats();
  chartDirty = true;
  sparkDirty = true;
}

function renderStats() {
  const n = samples.length;
  const last = samples[n - 1];
  if (!last) return;
  const durationSec = seedSec + simTick;
  const pctReserve = Math.min(100, Math.max(0, 100 * (last.bpm - PROFILE.restHr) / (PROFILE.maxHr - PROFILE.restHr)));
  const values = {
    statDuration: durationSec,
    statReserve: pctReserve,
    statAvg: sumBpm / (seedSec + simTick),
    statMax: maxBpm,
    statEdwards: edwards,
    statBanister: banister,
    statKcal: kcal,
    statKcalMin: keytelKcalPerMin(last.bpm),
  };
  for (const [id, , format] of CARD_DEFS) {
    const el = $(id);
    if (el) el.textContent = format(values[id]);
  }
  const elapsedEl = $('demoElapsed');
  if (elapsedEl) elapsedEl.textContent = 'session ' + fmtClock(durationSec);

  const totalZone = zoneSeconds.reduce((a, b) => a + b, 0) || 1;
  document.querySelectorAll('#demoZones .zfill').forEach((el, i) => {
    el.style.width = (100 * zoneSeconds[i] / totalZone) + '%';
  });
  document.querySelectorAll('#demoZones .ztime').forEach((el, i) => {
    el.textContent = fmtClock(zoneSeconds[i]);
  });

  const trendEl = $('demoTrend');
  if (trendEl && samples.length > 60) {
    const ref = samples[samples.length - 60];
    const delta = last.bpm - ref.bpm;
    if (delta === 0) {
      trendEl.textContent = '— 0 bpm / min';
      trendEl.className = 'trend';
    } else {
      trendEl.textContent = `${delta > 0 ? '▲' : '▼'} ${delta > 0 ? '+' : ''}${delta} bpm / min`;
      trendEl.className = 'trend ' + (delta > 0 ? 'up' : 'down');
    }
  }
  gaugeTarget = 100 * last.bpm / PROFILE.maxHr;

  // Keep hero readout, gauge, and zone color updated synchronously even if rAF is throttled.
  const zi = zoneIndexFor(last.bpm);
  const bpmEl = $('demoBpm');
  if (bpmEl) bpmEl.textContent = String(Math.round(shownBpm ?? last.bpm));
  const zoneEl = $('demoZone');
  if (zoneEl) zoneEl.textContent = ZONES[zi][0];
  const pctEl = $('demoGaugePct');
  if (pctEl) pctEl.textContent = Math.round(gaugeTarget) + '%';
  if (gaugeArc) {
    const frac = Math.min(1, Math.max(0, gaugeTarget / 100));
    gaugeArc.style.strokeDashoffset = String(GAUGE_C * (1 - frac));
  }
  document.documentElement.style.setProperty('--zone-color', ZONES[zi][1]);
}

setInterval(pushSample, 1000);

// --- Smooth animation loop (BPM, heartbeat, zone color, gauge, charts) ---
const demoCanvas = $('demoChart');
const demoSpark = $('demoSpark');
const gaugeArc = $('demoGaugeArc');
const GAUGE_C = 2 * Math.PI * 58;
if (gaugeArc) {
  gaugeArc.style.strokeDasharray = String(GAUGE_C);
  gaugeArc.style.strokeDashoffset = String(GAUGE_C);
}

let shownBpm = samples[samples.length - 1]?.bpm ?? 140;
let zoneRgb = ZONE_RGB[zoneIndexFor(shownBpm)].slice();
let gaugeTarget = 100 * shownBpm / PROFILE.maxHr;
let gaugeShown = gaugeTarget;
let beatPhase = 0;
let viewEnd = samples[samples.length - 1]?.ts ?? Date.now();
let chartDirty = true;
let sparkDirty = true;
let frameSkip = false;
let lastFrame = performance.now();

const zoneColorCss = () => `rgb(${zoneRgb.map((v) => Math.round(v)).join(',')})`;

function fitCanvas(c) {
  if (!c) return null;
  const dpr = window.devicePixelRatio || 1;
  const w = c.clientWidth;
  const h = c.clientHeight;
  if (!w || !h) return null;
  if (c.width !== Math.round(w * dpr) || c.height !== Math.round(h * dpr)) {
    c.width = Math.round(w * dpr);
    c.height = Math.round(h * dpr);
  }
  const ctx = c.getContext('2d');
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  return { ctx, w, h };
}

function drawChart() {
  const fit = fitCanvas(demoCanvas);
  if (!fit || samples.length < 2) return;
  const { ctx, w, h } = fit;
  ctx.clearRect(0, 0, w, h);

  // Tighter plot padding on phones: the caption lives below the chart
  // there, so the X-axis labels only need a small strip of their own.
  const small = w < 480;
  const padL = small ? 34 : 42;
  const padR = small ? 44 : 54;
  const padT = small ? 14 : 18;
  const padB = small ? 28 : 44;
  const WINDOW_MS = 10 * 60000;
  const t1 = viewEnd;
  const t0 = Math.max(samples[0].ts, t1 - WINDOW_MS);
  const yMax = Math.max(PROFILE.maxHr, maxBpm + 6);
  const yMin = 45;
  const X = (ts) => padL + (w - padL - padR) * (ts - t0) / Math.max(1, t1 - t0);
  const Y = (bpm) => padT + (h - padT - padB) * (1 - (bpm - yMin) / (yMax - yMin));

  // Soft zone bands
  ZONES.forEach((z, i) => {
    const from = Math.max(yMin, ZONE_THRESHOLDS[i] * PROFILE.maxHr);
    const to = i + 1 < ZONES.length ? ZONE_THRESHOLDS[i + 1] * PROFILE.maxHr : yMax;
    if (to <= yMin) return;
    ctx.fillStyle = z[1] + '14';
    ctx.fillRect(padL, Y(Math.min(to, yMax)), w - padL - padR, Y(from) - Y(Math.min(to, yMax)));
  });

  // Axes labels
  ctx.fillStyle = '#8b96a5';
  ctx.font = (small ? '10px' : '11px') + ' system-ui, sans-serif';
  ctx.textAlign = 'right';
  for (let bpm = 60; bpm <= yMax; bpm += 30) {
    ctx.fillText(bpm, padL - 7, Y(bpm) + 4);
  }
  ctx.textAlign = 'center';
  const totalMin = (t1 - t0) / 60000;
  const stepMin = totalMin > 12 ? 5 : totalMin > 6 ? 2 : 1;
  const origin = samples[0].ts;
  const startMin = Math.ceil((t0 - origin) / 60000 / stepMin) * stepMin;
  for (let m = startMin; origin + m * 60000 <= t1; m += stepMin) {
    ctx.fillText(m + 'm', X(origin + m * 60000), small ? h - 10 : h - 25);
  }

  let start = samples.length - 1;
  while (start > 0 && samples[start].ts > t0) start--;
  const visible = samples.slice(start);
  if (visible.length < 2) return;

  const grad = ctx.createLinearGradient(0, Y(yMax), 0, Y(yMin));
  ZONES.forEach((z, i) => {
    const bpmAt = Math.max(yMin, ZONE_THRESHOLDS[i] * PROFILE.maxHr);
    const stop = Math.min(1, Math.max(0, (yMax - bpmAt) / (yMax - yMin)));
    grad.addColorStop(stop, z[1]);
  });

  const tracePath = () => {
    ctx.beginPath();
    visible.forEach((s, i) => {
      const x = X(s.ts);
      const y = Y(s.bpm);
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    });
  };

  const zc = zoneColorCss();

  // Translucent area fill
  tracePath();
  ctx.lineTo(X(visible[visible.length - 1].ts), Y(yMin));
  ctx.lineTo(X(visible[0].ts), Y(yMin));
  ctx.closePath();
  const areaGrad = ctx.createLinearGradient(0, padT, 0, h - padB);
  areaGrad.addColorStop(0, zc.replace('rgb', 'rgba').replace(')', ',0.32)'));
  areaGrad.addColorStop(1, zc.replace('rgb', 'rgba').replace(')', ',0)'));
  ctx.fillStyle = areaGrad;
  ctx.fill();

  // Neon glow halo + crisp line
  ctx.lineJoin = 'round';
  ctx.lineCap = 'round';
  tracePath();
  ctx.strokeStyle = grad;
  ctx.globalAlpha = 0.36;
  ctx.lineWidth = 13;
  ctx.shadowColor = zc;
  ctx.shadowBlur = 24;
  ctx.stroke();

  ctx.globalAlpha = 1;
  tracePath();
  ctx.lineWidth = 3.5;
  ctx.shadowBlur = 14;
  ctx.stroke();
  ctx.shadowBlur = 0;

  // Live tip dot + dashed guide + BPM pill
  const last = visible[visible.length - 1];
  const lx = X(last.ts);
  const ly = Y(last.bpm);
  ctx.strokeStyle = zc.replace('rgb', 'rgba').replace(')', ',0.34)');
  ctx.lineWidth = 1;
  ctx.setLineDash([5, 6]);
  ctx.beginPath();
  ctx.moveTo(padL, ly);
  ctx.lineTo(lx, ly);
  ctx.stroke();
  ctx.setLineDash([]);

  const pulse = Math.exp(-beatPhase * 6);
  ctx.strokeStyle = zc;
  ctx.lineWidth = 2;
  ctx.globalAlpha = 0.55 * pulse;
  ctx.beginPath();
  ctx.arc(lx, ly, 8 + 12 * (1 - pulse), 0, Math.PI * 2);
  ctx.stroke();

  ctx.globalAlpha = 1;
  ctx.fillStyle = '#fff';
  ctx.shadowColor = zc;
  ctx.shadowBlur = 18;
  ctx.beginPath();
  ctx.arc(lx, ly, 5 + 2.2 * pulse, 0, Math.PI * 2);
  ctx.fill();
  ctx.shadowBlur = 0;

  const label = String(last.bpm);
  ctx.font = '800 15px system-ui, sans-serif';
  const tw = ctx.measureText(label).width;
  const pillW = tw + 14;
  // When the live tip runs under the gauge (top-right corner), drop the
  // BPM pill below the tip instead of beside it so the gauge never covers it.
  const gaugeZoneW = small ? 76 : 160;
  const gaugeZoneH = small ? 84 : 118;
  const gaugeBottom = small ? 74 : 112; // pill top must clear the gauge
  const nearGauge = ly < gaugeZoneH && lx > w - gaugeZoneW - 60;
  const bx = nearGauge
    ? Math.max(padL, lx - pillW - 6)
    : Math.min(w - pillW - 6, lx + 12);
  const by = nearGauge
    ? Math.max(gaugeBottom, Math.min(h - padB - 30, ly + 16))
    : Math.max(8, Math.min(h - padB - 28, ly - 14));
  ctx.fillStyle = 'rgba(0,0,0,0.82)';
  ctx.strokeStyle = zc;
  ctx.lineWidth = 1.5;
  ctx.beginPath();
  ctx.roundRect(bx, by, pillW, 28, 8);
  ctx.fill();
  ctx.stroke();
  ctx.fillStyle = zc;
  ctx.textAlign = 'center';
  ctx.fillText(label, bx + pillW / 2, by + 19);
}

function drawSpark() {
  const fit = fitCanvas(demoSpark);
  if (!fit || samples.length < 2) return;
  const { ctx, w, h } = fit;
  ctx.clearRect(0, 0, w, h);
  const t0 = samples[0].ts;
  const t1 = Math.max(samples[samples.length - 1].ts, t0 + 60000);
  const yMax = Math.max(PROFILE.maxHr, maxBpm + 6);
  const yMin = 45;
  const X = (ts) => 2 + (w - 4) * (ts - t0) / (t1 - t0);
  const Y = (bpm) => 3 + (h - 6) * (1 - (bpm - yMin) / (yMax - yMin));
  const step = Math.max(1, Math.floor(samples.length / Math.max(1, w)));
  ctx.beginPath();
  for (let i = 0; i < samples.length; i += step) {
    const x = X(samples[i].ts);
    const y = Y(samples[i].bpm);
    if (i === 0) ctx.moveTo(x, y);
    else ctx.lineTo(x, y);
  }
  const last = samples[samples.length - 1];
  ctx.lineTo(X(last.ts), Y(last.bpm));
  ctx.strokeStyle = zoneColorCss();
  ctx.lineWidth = 1.6;
  ctx.shadowColor = zoneColorCss();
  ctx.shadowBlur = 6;
  ctx.stroke();
  ctx.shadowBlur = 0;
}

function animate(now) {
  requestAnimationFrame(animate);
  const dt = Math.min(0.1, (now - lastFrame) / 1000);
  lastFrame = now;
  const last = samples[samples.length - 1];
  if (!last) return;
  const k = 1 - Math.exp(-dt * 6.5);

  shownBpm += (last.bpm - shownBpm) * k;
  const bpmEl = $('demoBpm');
  const bpmTxt = String(Math.round(shownBpm));
  if (bpmEl && bpmEl.textContent !== bpmTxt) bpmEl.textContent = bpmTxt;

  if (!paused) {
    beatPhase = (beatPhase + dt * last.bpm / 60) % 1;
  }
  const pulse = Math.exp(-beatPhase * 6);
  const heartEl = $('demoHeart');
  const brandHeart = $('brandHeart');
  if (heartEl) heartEl.style.transform = `scale(${1 + 0.3 * pulse})`;
  if (bpmEl) bpmEl.style.transform = `scale(${1 + 0.018 * pulse})`;
  if (brandHeart) brandHeart.style.transform = `scale(${1 + 0.22 * pulse})`;

  const zi = zoneIndexFor(last.bpm);
  const target = ZONE_RGB[zi];
  let rgbChanged = false;
  for (let i = 0; i < 3; i++) {
    const next = zoneRgb[i] + (target[i] - zoneRgb[i]) * k;
    if (Math.abs(next - zoneRgb[i]) > 0.05) rgbChanged = true;
    zoneRgb[i] = next;
  }
  if (rgbChanged) {
    document.documentElement.style.setProperty(
      '--zone-color',
      `rgb(${zoneRgb.map((v) => Math.round(v)).join(',')})`
    );
    chartDirty = true;
    sparkDirty = true;
  }

  const zoneEl = $('demoZone');
  if (zoneEl && zoneEl.textContent !== ZONES[zi][0]) {
    zoneEl.textContent = ZONES[zi][0];
  }

  viewEnd += (last.ts - viewEnd) * k;
  gaugeShown += (gaugeTarget - gaugeShown) * k;
  if (gaugeArc) {
    const frac = Math.min(1, Math.max(0, gaugeShown / 100));
    gaugeArc.style.strokeDashoffset = String(GAUGE_C * (1 - frac));
  }
  const pctEl = $('demoGaugePct');
  const pctTxt = Math.round(gaugeShown) + '%';
  if (pctEl && pctEl.textContent !== pctTxt) pctEl.textContent = pctTxt;

  frameSkip = !frameSkip;
  if ((chartDirty || !paused) && frameSkip) {
    drawChart();
    chartDirty = false;
  }
  if (sparkDirty) {
    drawSpark();
    sparkDirty = false;
  }
}

renderStats();
drawChart();
drawSpark();
requestAnimationFrame(animate);
window.addEventListener('resize', () => {
  chartDirty = true;
  sparkDirty = true;
});

// --- Copy buttons for code blocks ---
document.querySelectorAll('.copy-btn').forEach((btn) => {
  btn.addEventListener('click', async () => {
    const targetId = btn.dataset.copy;
    const el = $(targetId);
    if (!el) return;
    try {
      await navigator.clipboard.writeText(el.textContent.trim());
      const prev = btn.textContent;
      btn.textContent = 'Copied!';
      setTimeout(() => { btn.textContent = prev; }, 1600);
    } catch {
      btn.textContent = 'Press Ctrl+C';
    }
  });
});
