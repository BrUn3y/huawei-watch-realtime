'use strict';

const VISION_URL = '/video-filter';
const FILTER_FRAME_INTERVAL = 1000 / 15;
const SEGMENTATION_FRAME_SIZE = 320;
const DISPLAY_FRAME_SIZE = 1280;
const CONTOUR_CONFIDENCE = .67;

class ConcertVideoFilter {
  constructor(video, panel, { zoneColor, readPulse, followSubject = false }) {
    this.video = video;
    this.panel = panel;
    this.scene = panel.querySelector('.concert-scene');
    this.canvas = panel.querySelector('.concert-silhouette');
    this.status = panel.querySelector('[role="status"]');
    this.zoneColor = zoneColor;
    this.readPulse = readPulse;
    this.followSubject = followSubject;
    this.reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');
    this.active = false;
    this.generation = 0;
    this.renderFrame = this.renderFrame.bind(this);
  }

  update(active) {
    if (active === this.active) return;
    this.active = active;
    const generation = ++this.generation;
    // El panel opaco cubre la fuente sin ocultar el elemento que decodifica el video.
    this.video.setAttribute('aria-hidden', String(active));
    this.panel.hidden = !active;

    if (!active) {
      cancelAnimationFrame(this.frameRequest);
      this.clearFrame();
      this.cropPosition = null;
      this.panel.style.removeProperty('--concert-position');
      return;
    }

    this.showStatus('Preparando silueta…');
    this.loadModel().then(() => {
      if (generation !== this.generation) return;
      this.lastVideoTime = -1;
      this.lastFrameAt = -Infinity;
      this.pulsePhase = 0;
      this.pulseAmount = 0;
      this.frameRequest = requestAnimationFrame(this.renderFrame);
    }).catch((error) => {
      if (generation === this.generation) this.showError(error);
    });
  }

  loadModel() {
    this.modelPromise ??= (async () => {
      this.input = document.createElement('canvas');
      this.inputContext = this.input.getContext('2d');
      this.maskCanvas = document.createElement('canvas');
      this.maskContext = this.maskCanvas.getContext('2d');
      this.sceneContext = this.scene.getContext('2d');
      this.context = this.canvas.getContext('2d');
      const { FilesetResolver, ImageSegmenter } = await import(`${VISION_URL}/vision_bundle.mjs`);
      const files = await FilesetResolver.forVisionTasks(`${VISION_URL}/wasm`);
      this.segmenter = await ImageSegmenter.createFromOptions(files, {
        baseOptions: { modelAssetPath: `${VISION_URL}/selfie_segmenter.tflite` },
        runningMode: 'VIDEO',
        outputCategoryMask: false,
        outputConfidenceMasks: true,
      });
    })().catch((error) => {
      this.modelPromise = null;
      throw error;
    });
    return this.modelPromise;
  }

  renderFrame(now) {
    const { currentTime, readyState, videoWidth, videoHeight } = this.video;
    if (readyState >= HTMLMediaElement.HAVE_CURRENT_DATA && videoWidth && videoHeight &&
        currentTime !== this.lastVideoTime && now - this.lastFrameAt >= FILTER_FRAME_INTERVAL - 1) {
      const elapsed = Math.min(150, now - this.lastFrameAt);
      this.lastVideoTime = currentTime;
      this.lastFrameAt = now;
      const longestSide = Math.max(videoWidth, videoHeight);
      const scale = Math.min(1, SEGMENTATION_FRAME_SIZE / longestSide);
      const displayScale = Math.min(1, DISPLAY_FRAME_SIZE / longestSide);
      const width = Math.max(1, Math.round(videoWidth * scale));
      const height = Math.max(1, Math.round(videoHeight * scale));
      const sceneWidth = Math.max(1, Math.round(videoWidth * displayScale));
      const sceneHeight = Math.max(1, Math.round(videoHeight * displayScale));
      if (width !== this.input.width || height !== this.input.height) {
        this.input.width = width;
        this.input.height = height;
      }
      if (sceneWidth !== this.scene.width || sceneHeight !== this.scene.height) {
        this.scene.width = sceneWidth;
        this.scene.height = sceneHeight;
      }
      if (sceneWidth !== this.canvas.width || sceneHeight !== this.canvas.height) {
        this.canvas.width = sceneWidth;
        this.canvas.height = sceneHeight;
        this.context.imageSmoothingQuality = 'high';
      }
      try {
        this.sceneContext.drawImage(this.video, 0, 0, sceneWidth, sceneHeight);
        this.inputContext.drawImage(this.scene, 0, 0, width, height);
        this.segmenter.segmentForVideo(this.input, now, ({ confidenceMasks }) => {
          this.drawSilhouette(confidenceMasks[0], this.advancePulse(elapsed));
        });
        this.status.hidden = true;
      } catch (error) {
        this.showError(error);
        return;
      }
    }
    this.frameRequest = requestAnimationFrame(this.renderFrame);
  }

  advancePulse(elapsed) {
    if (this.reducedMotion.matches) return .5;
    const { sample, receivedAt } = this.readPulse();
    const fresh = sample && receivedAt && Date.now() - Math.min(sample.ts, receivedAt) < 6000;
    const bpm = fresh ? sample.bpm : 0;
    this.pulsePhase = (this.pulsePhase + bpm * elapsed / 60000) % 1;
    const blend = 1 - Math.exp(-elapsed / 420);
    this.pulseAmount += ((bpm > 0 ? 1 : 0) - this.pulseAmount) * blend;
    return .5 + .5 * Math.sin(2 * Math.PI * this.pulsePhase) * this.pulseAmount;
  }

  drawSilhouette(mask, pulse) {
    const { width, height } = mask;
    if (!this.frame || width !== this.maskCanvas.width || height !== this.maskCanvas.height) {
      this.maskCanvas.width = width;
      this.maskCanvas.height = height;
      this.frame = this.maskContext.createImageData(width, height);
    }

    const confidence = mask.getAsFloat32Array();
    const [red, green, blue] = this.zoneColor();
    const [rimRed, rimGreen, rimBlue] = [red, green, blue].map((value) => value + (255 - value) * .55);
    const { data } = this.frame;
    let top = height;
    let bottom = 0;
    const minRowPixels = Math.max(4, width * .035);
    for (let y = 0; y < height; y++) {
      const row = y * width;
      const rowAbove = y > 0 ? row - width : row;
      const rowBelow = y + 1 < height ? row + width : row;
      const depth = y / height;
      const fill = .73 - depth * .36 + pulse * .05;
      const bodyRed = red * fill;
      const bodyGreen = green * fill;
      const bodyBlue = blue * fill;
      let personPixels = 0;
      for (let x = 0; x < width; x++) {
        const pixel = row + x;
        const offset = pixel * 4;
        const opacity = Math.min(1, Math.max(0, (confidence[pixel] - .45) / .30));
        data[offset + 3] = opacity * opacity * (3 - 2 * opacity) * 255;
        if (opacity === 0) continue;
        if (opacity > .8) personPixels++;
        const edge = Math.min(confidence[rowAbove + x], confidence[rowBelow + x],
          confidence[row + Math.max(0, x - 1)], confidence[row + Math.min(width - 1, x + 1)]);
        const edgeOpacity = Math.min(1, Math.max(0, (edge - .45) / .30));
        const rim = Math.min(1, Math.max(0, (opacity - edgeOpacity) * 1.5));
        data[offset] = bodyRed + (rimRed - bodyRed) * rim;
        data[offset + 1] = bodyGreen + (rimGreen - bodyGreen) * rim;
        data[offset + 2] = bodyBlue + (rimBlue - bodyBlue) * rim;
      }
      if (personPixels >= minRowPixels) {
        top = Math.min(top, y);
        bottom = y;
      }
    }
    this.maskContext.putImageData(this.frame, 0, 0);
    this.context.clearRect(0, 0, this.canvas.width, this.canvas.height);
    this.context.drawImage(this.maskCanvas, 0, 0, this.canvas.width, this.canvas.height);

    if (bottom - top >= height * .12) {
      const color = [red, green, blue].map(Math.round).join(' ');
      this.drawBacklight(confidence, top, bottom, color, pulse);
    }
  }

  drawBacklight(confidence, top, bottom, color, pulse) {
    const { width, height } = this.maskCanvas;
    const span = bottom - top;
    const y = Math.round(top + span * .26);
    const head = confidence.subarray(y * width, (y + 1) * width);
    const isPerson = (value) => value >= CONTOUR_CONFIDENCE;
    const left = head.findIndex(isPerson);
    if (left < 0) return;
    const right = head.findLastIndex(isPerson);
    const centerX = (left + right) * .5;
    if (this.followSubject && !this.reducedMotion.matches) this.frameSubject(centerX, top);
    const scaleX = this.scene.width / width;
    const scaleY = this.scene.height / height;
    const spread = .96 + .08 * pulse;
    const radiusX = Math.max((right - left) * .96, span * .37) * scaleX * spread;
    const radiusY = span * .54 * scaleY * spread;
    const opacity = .6 + .24 * pulse;
    const context = this.sceneContext;
    context.save();
    context.translate(centerX * scaleX, y * scaleY);
    context.scale(radiusX, radiusY);
    context.globalCompositeOperation = 'screen';
    const aura = context.createRadialGradient(0, 0, 0, 0, 0, 1);
    aura.addColorStop(0, `rgb(${color} / ${opacity})`);
    aura.addColorStop(.44, `rgb(${color} / ${opacity * .55})`);
    aura.addColorStop(.72, `rgb(${color} / ${opacity * .20})`);
    aura.addColorStop(1, `rgb(${color} / 0)`);
    context.fillStyle = aura;
    context.fillRect(-1, -1, 2, 2);
    context.restore();
  }

  frameSubject(x, top) {
    const { width, height } = this.maskCanvas;
    const { clientWidth, clientHeight } = this.panel;
    const scale = Math.max(clientWidth / width, clientHeight / height);
    const position = (focus, anchor, crop) => crop > .5
      ? Math.min(1, Math.max(0, (focus - anchor) / crop)) : .5;
    const target = [
      position(x * scale, clientWidth * .5, width * scale - clientWidth),
      position(top * scale, clientHeight * .27, height * scale - clientHeight),
    ];
    // Suavizar el recorte para que la cámara no salte al moverse la figura.
    if (this.cropPosition) {
      this.cropPosition = this.cropPosition.map((value, index) => value + (target[index] - value) * .13);
    } else {
      this.cropPosition = target;
    }
    this.panel.style.setProperty('--concert-position', this.cropPosition.map((value) => `${(value * 100).toFixed(1)}%`).join(' '));
  }

  clearFrame() {
    this.sceneContext?.clearRect(0, 0, this.scene.width, this.scene.height);
    this.context?.clearRect(0, 0, this.canvas.width, this.canvas.height);
  }

  showStatus(message) {
    this.status.textContent = message;
    this.status.hidden = false;
  }

  showError(error) {
    this.clearFrame();
    this.showStatus('No se pudo aplicar el filtro de silueta.');
    console.warn('Filtro de silueta:', error);
  }
}
