(function (global) {
  'use strict';

  const libraries = new Map();
  function loadLibrary(name) {
    const isMapLibre = name === 'maplibre';
    if (global[isMapLibre ? 'maplibregl' : 'L']) return Promise.resolve();
    if (libraries.has(name)) return libraries.get(name);
    const base = isMapLibre ? 'https://unpkg.com/maplibre-gl@5.24.0/dist/maplibre-gl' :
      'https://unpkg.com/leaflet@1.9.4/dist/leaflet';
    const promise = new Promise((resolve, reject) => {
      if (!document.querySelector(`link[data-map-library="${name}"]`)) {
        const css = document.createElement('link');
        css.rel = 'stylesheet'; css.href = base + '.css'; css.dataset.mapLibrary = name;
        document.head.appendChild(css);
      }
      const script = document.createElement('script');
      const timer = setTimeout(() => { script.remove(); reject(new Error('Map library timed out')); }, 15000);
      script.src = base + '.js'; script.async = true;
      script.onload = () => { clearTimeout(timer); resolve(); };
      script.onerror = () => { clearTimeout(timer); script.remove(); reject(new Error('Map library unavailable')); };
      document.head.appendChild(script);
    }).catch(error => { libraries.delete(name); throw error; });
    libraries.set(name, promise);
    return promise;
  }

  let styleRequest;
  function loadNightStyle() {
    if (!styleRequest) styleRequest = fetch('https://basemaps.cartocdn.com/gl/dark-matter-gl-style/style.json', {
      signal: AbortSignal.timeout(15000),
    }).then(response => {
      if (!response.ok) throw new Error('Map style unavailable');
      return response.json();
    }).catch(error => { styleRequest = null; throw error; });
    return styleRequest.then(createNightStyle);
  }

  function createNightStyle(original) {
    const style = JSON.parse(JSON.stringify(original));
    for (const layer of style.layers) {
      layer.paint = layer.paint || {};
      if (layer.type === 'background') layer.paint['background-color'] = '#040b13';
      if (layer.type === 'fill') {
        layer.paint['fill-color'] = /water/i.test(layer.id) ? '#071f30' :
          /park|wood|green|landcover/i.test(layer.id) ? '#0b2227' :
          /building/i.test(layer.id) ? '#152d3d' : '#091523';
      }
      if (layer.type === 'line') {
        layer.paint['line-color'] = /road|highway|street/i.test(layer.id) ?
          (/case|casing/i.test(layer.id) ? '#102332' : /major|pri|trunk|highway/i.test(layer.id) ? '#377891' : '#254b63') :
          /water/i.test(layer.id) ? '#17455b' : '#25374c';
      }
      if (layer.type === 'symbol') {
        if (/poi|transit/i.test(layer.id)) layer.layout = { ...layer.layout, visibility: 'none' };
        if (layer.layout && layer.layout['text-field'] != null) {
          layer.paint['text-color'] = '#9cafc5';
          layer.paint['text-halo-color'] = '#040b13';
          layer.paint['text-halo-width'] = 1;
          layer.layout['text-rotation-alignment'] = 'viewport';
        }
      }
    }
    const buildings = style.layers.find(layer => layer.type === 'fill' && /building/i.test(layer['source-layer'] || ''));
    if (buildings) {
      const extrusion = {
        id: 'orbit-buildings', type: 'fill-extrusion', source: buildings.source,
        'source-layer': buildings['source-layer'], minzoom: 14.5,
        paint: {
          'fill-extrusion-color': '#193b50', 'fill-extrusion-opacity': 0.8,
          'fill-extrusion-height': ['max', 3, ['to-number', ['coalesce', ['get', 'height'], ['get', 'render_height'], 6], 6]],
          'fill-extrusion-base': ['max', 0, ['to-number', ['coalesce', ['get', 'min_height'], ['get', 'render_min_height'], 0], 0]],
        },
      };
      const labels = style.layers.findIndex(layer => layer.type === 'symbol');
      style.layers.splice(labels < 0 ? style.layers.length : labels, 0, extrusion);
    }
    style.light = { anchor: 'viewport', color: '#b8ddff', intensity: 0.4, position: [1.5, 210, 40] };
    return style;
  }

  class OrbitMap {
    constructor(container, onState = () => {}, name = 'Bruney') {
      this.container = container; this.onState = onState;
      this.name = name; this.paused = false;
      this.map = null; this.marker = null; this.surface = null; this.callout = null;
      this.target = null; this.center = null; this.active = false;
      this.bearing = 0; this.frame = null; this.lastFrame = 0;
      this.loading = null; this.generation = 0; this.fallback = false;
      this.onVisibility = () => document.hidden ? this.pause() : this.start();
      document.addEventListener('visibilitychange', this.onVisibility);
      if (global.ResizeObserver) {
        this.resizeObserver = new ResizeObserver(() => this.resize());
        this.resizeObserver.observe(container);
      }
    }

    async setLocation(location) {
      if (!Number.isFinite(location.lat) || !Number.isFinite(location.lon)) return;
      this.target = [location.lon, Math.max(-85, Math.min(85, location.lat))];
      if (!this.center) this.center = this.target.slice();
      this.active = true;
      if (!this.map && !this.loading) {
        const generation = this.generation;
        this.onState('loading');
        this.loading = this.initialize(generation).catch(() => {
          if (generation === this.generation && this.active) this.onState('unavailable');
        }).finally(() => { if (generation === this.generation) this.loading = null; });
      }
      if (this.loading) await this.loading;
      if (this.active && this.target && this.map) { this.resize(); this.start(); }
    }

    createSurface() {
      this.surface = document.createElement('div');
      this.surface.className = 'orbit-map-surface';
      const credits = document.createElement('details');
      credits.className = 'orbit-map-credit';
      credits.innerHTML = '<summary aria-label="Map credits" title="Map credits">i</summary><span class="orbit-map-credit-text"><a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener noreferrer">© OpenStreetMap</a> · <a href="https://carto.com/attributions" target="_blank" rel="noopener noreferrer">© CARTO</a></span>';
      this.callout = document.createElement('div');
      this.callout.className = 'orbit-map-callout';
      this.callout.setAttribute('aria-label', `${this.name} location`);
      this.callout.innerHTML = '<svg viewBox="0 0 120 40" aria-hidden="true"><path d="M0 40 L22 12 H118"/></svg><span class="orbit-map-callout-name"></span>';
      this.callout.querySelector('.orbit-map-callout-name').textContent = this.name;
      this.container.replaceChildren(this.surface, this.callout, credits);
      this.positionCallout();
    }

    async initialize(generation) {
      try {
        await loadLibrary('maplibre');
        if (!this.active || generation !== this.generation) return;
        const style = await loadNightStyle();
        if (!this.active || generation !== this.generation) return;
        this.createSurface();
        this.map = new global.maplibregl.Map({
          container: this.surface, style, center: this.center, zoom: 16.8,
          pitch: 58, bearing: this.bearing, interactive: false,
          padding: this.cameraPadding(),
          attributionControl: false, renderWorldCopies: false,
          canvasContextAttributes: { antialias: true }, maxTileCacheSize: 96,
        });
        const marker = document.createElement('div');
        marker.className = 'orbit-marker';
        marker.innerHTML = '<span class="orbit-marker-ring"></span><span class="orbit-marker-core"></span>';
        this.marker = new global.maplibregl.Marker({ element: marker, anchor: 'center',
          pitchAlignment: 'viewport', rotationAlignment: 'viewport', opacity: 1, opacityWhenCovered: 1 })
          .setLngLat(this.center).addTo(this.map);
        this.map.on('load', () => { if (this.active) this.onState('ready'); });
        this.map.on('idle', () => { if (this.active) this.onState('ready'); });
        this.map.on('error', () => { if (this.active) this.onState('unavailable'); });
        this.fallback = false;
      } catch {
        if (!this.active || generation !== this.generation) return;
        if (this.map) { this.map.remove(); this.map = null; }
        await loadLibrary('leaflet');
        if (!this.active || generation !== this.generation) return;
        this.createSurface(); this.surface.classList.add('is-fallback');
        this.map = global.L.map(this.surface, { zoomControl: false, attributionControl: false,
          dragging: false, scrollWheelZoom: false, doubleClickZoom: false, touchZoom: false, keyboard: false })
          .setView([this.center[1], this.center[0]], 16);
        global.L.tileLayer('https://basemaps.cartocdn.com/dark_all/{z}/{x}/{y}.png', { maxZoom: 19 }).addTo(this.map);
        this.marker = global.L.marker([this.center[1], this.center[0]], {
          interactive: false, icon: global.L.divIcon({ className: 'orbit-marker',
            html: '<span class="orbit-marker-ring"></span><span class="orbit-marker-core"></span>',
            iconSize: [32, 32], iconAnchor: [16, 16] }),
        }).addTo(this.map);
        this.fallback = true; this.onState('ready');
      }
    }

    start() {
      if (this.frame != null || this.paused || !this.active || !this.map || !this.target || document.hidden) return;
      this.lastFrame = 0;
      const step = now => {
        this.frame = null;
        if (!this.active || !this.map || !this.target || document.hidden) return;
        if (this.lastFrame && now - this.lastFrame < 1000 / 30) {
          this.frame = requestAnimationFrame(step); return;
        }
        const dt = this.lastFrame ? Math.min(0.1, (now - this.lastFrame) / 1000) : 0;
        this.lastFrame = now;
        this.bearing = (this.bearing + dt * 4) % 360;
        const amount = 1 - Math.exp(-dt * 3);
        const padding = this.cameraPadding();
        this.positionCallout(padding);
        const longitudeDelta = ((this.target[0] - this.center[0] + 540) % 360) - 180;
        this.center[0] = ((this.center[0] + longitudeDelta * amount + 540) % 360) - 180;
        this.center[1] += (this.target[1] - this.center[1]) * amount;
        if (this.fallback) {
          if (!this.lastFallbackCenter || Math.abs(this.lastFallbackCenter[0] - this.center[0]) > 1e-7 ||
              Math.abs(this.lastFallbackCenter[1] - this.center[1]) > 1e-7) {
            this.map.setView([this.center[1], this.center[0]], 16, { animate: false });
            this.marker.setLatLng([this.center[1], this.center[0]]);
            this.lastFallbackCenter = this.center.slice();
          }
          const shift = (padding.top - padding.bottom) / 2;
          this.surface.style.transform = `translateY(${shift}px) perspective(700px) rotateX(38deg) rotateZ(${-this.bearing}deg)`;
        } else {
          this.map.jumpTo({ center: this.center, bearing: this.bearing, pitch: 58, zoom: 16.8, padding });
          this.marker.setLngLat(this.center);
        }
        this.frame = requestAnimationFrame(step);
      };
      this.frame = requestAnimationFrame(step);
    }

    cameraPadding() {
      const requested = Number(this.container.dataset.focusY ?? 0.5);
      const focus = Number.isFinite(requested) ? Math.max(0.1, Math.min(0.9, requested)) : 0.5;
      const height = this.container.clientHeight;
      const viewport = this.container.closest('[data-map-viewport]');
      const overlap = viewport && viewport.clientHeight > 0 ? Math.max(0, height - viewport.clientHeight) : 0;
      const target = overlap + (height - overlap) * focus;
      return { top: Math.max(0, 2 * target - height),
        bottom: Math.max(0, height - 2 * target), left: 0, right: 0 };
    }

    positionCallout(padding = this.cameraPadding()) {
      if (!this.callout) return;
      const top = `${(this.container.clientHeight + padding.top - padding.bottom) / 2}px`;
      if (this.callout.style.top !== top) this.callout.style.top = top;
    }

    resize() {
      if (!this.map || !this.active) return;
      if (this.fallback) this.map.invalidateSize({ animate: false }); else this.map.resize();
      this.positionCallout();
    }

    pause() {
      if (this.frame != null) cancelAnimationFrame(this.frame);
      this.frame = null;
    }

    setPaused(paused) {
      this.paused = paused;
      if (paused) this.pause(); else this.start();
    }

    clear() {
      this.active = false; this.generation++; this.pause();
      this.target = null; this.center = null; this.loading = null;
      this.lastFallbackCenter = null;
      if (this.marker && this.marker.remove) this.marker.remove();
      if (this.map) this.map.remove();
      this.marker = null; this.map = null; this.surface = null; this.callout = null;
      this.container.replaceChildren();
    }
  }

  class OutdoorTemperature {
    constructor(onValue) {
      this.onValue = onValue; this.location = null; this.sensor = null;
      this.cache = null; this.request = null; this.generation = 0;
      this.lastAttempt = null; this.lastOutput = null;
    }

    emit(tempC, source, status = 'ready') {
      const key = `${tempC}:${source}:${status}`;
      if (key !== this.lastOutput) { this.lastOutput = key; this.onValue({ tempC, source, status }); }
    }

    setLocation(location) {
      this.location = { lat: location.lat, lon: location.lon, at: Date.now() };
      this.tick();
    }

    keepAlive() {
      if (this.location) this.location.at = Date.now();
    }

    setSensor(env) {
      if (!Number.isFinite(env.tempC)) return;
      this.sensor = { tempC: env.tempC, at: Date.now(), source: env.source === 'simulator' ? 'simulator' : 'sensor' };
      this.generation++;
      if (this.request) this.request.abort();
      this.request = null;
      this.emit(env.tempC, this.sensor.source);
    }

    tick() {
      const now = Date.now();
      if (this.sensor && now - this.sensor.at < 120000) { this.emit(this.sensor.tempC, this.sensor.source); return; }
      if (!this.location || now - this.location.at >= 30000) { this.emit(null, 'none'); return; }
      const latitude = Number(this.location.lat.toFixed(2));
      const longitude = Number(this.location.lon.toFixed(2));
      const key = `${latitude},${longitude}`;
      const cached = this.cache && this.cache.key === key && now - this.cache.at < 15 * 60000;
      if (cached) this.emit(this.cache.tempC, 'weather');
      if (cached && now - this.cache.at < 10 * 60000) return;
      if (this.request || (this.lastAttempt != null && now - this.lastAttempt < 60000)) return;
      this.lastAttempt = now;
      const generation = this.generation;
      const controller = new AbortController(); this.request = controller;
      const timer = setTimeout(() => controller.abort(), 10000);
      if (!cached) this.emit(null, 'weather', 'loading');
      const url = new URL('https://api.open-meteo.com/v1/forecast');
      url.search = new URLSearchParams({ latitude, longitude, current: 'temperature_2m',
        temperature_unit: 'celsius', forecast_days: '1' }).toString();
      fetch(url, { signal: controller.signal }).then(response => {
        if (!response.ok) throw new Error('Weather unavailable');
        return response.json();
      }).then(data => {
        const tempC = data.current && data.current.temperature_2m;
        if (!Number.isFinite(tempC) || tempC < -90 || tempC > 65) throw new Error('Invalid outdoor temperature');
        if (generation !== this.generation || !this.location || Date.now() - this.location.at >= 30000) return;
        this.cache = { key, tempC, at: Date.now() };
        const currentKey = `${Number(this.location.lat.toFixed(2))},${Number(this.location.lon.toFixed(2))}`;
        if (currentKey === key) this.emit(tempC, 'weather');
      }).catch(() => {
        if (generation === this.generation && this.location && !cached) this.emit(null, 'weather', 'unavailable');
      }).finally(() => {
        clearTimeout(timer);
        if (this.request === controller) this.request = null;
      });
    }

    clear() {
      this.generation++;
      if (this.request) this.request.abort();
      this.request = null; this.location = null; this.sensor = null; this.cache = null;
      this.lastAttempt = null;
      this.emit(null, 'none');
    }
  }

  global.LiveEnvironment = { OrbitMap, OutdoorTemperature, createNightStyle };
})(globalThis);
