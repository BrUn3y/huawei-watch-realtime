'use strict';

(() => {
  if (!['localhost', '127.0.0.1', '[::1]'].includes(location.hostname)) return;

  const button = document.getElementById('instagramBtn');
  const dialog = document.getElementById('instagramDialog');
  const form = document.getElementById('instagramForm');
  const urlInput = document.getElementById('instagramUrl');
  const keyInput = document.getElementById('instagramKey');
  const start = document.getElementById('instagramStart');
  const stop = document.getElementById('instagramStop');
  const status = document.getElementById('instagramStatus');
  const mimeType = 'video/webm;codecs=vp8';
  const supported = typeof navigator.mediaDevices?.getDisplayMedia === 'function' &&
    typeof window.MediaStreamTrack?.prototype.getCaptureHandle === 'function' &&
    window.MediaRecorder?.isTypeSupported(mimeType);
  let current;

  function render() {
    const active = Boolean(current);
    button.toggleAttribute('data-active', active);
    start.disabled = active || !supported;
    stop.hidden = !active;
    urlInput.disabled = active;
    keyInput.disabled = active;
  }

  function finish(session, message) {
    if (!session || current !== session) return;
    current = undefined;
    if (session.recorder?.state === 'recording') session.recorder.stop();
    session.capture?.getTracks().forEach((track) => track.stop());
    session.socket?.close();
    status.textContent = message;
    render();
  }

  function isLiveTab(track) {
    const handle = track?.getCaptureHandle();
    return track?.getSettings().displaySurface === 'browser' &&
      handle?.origin === location.origin && handle.handle === 'wristwave-live';
  }

  button.hidden = false;
  render();
  button.addEventListener('click', () => {
    if (!supported) status.textContent = 'Abre el dashboard local en Chrome o Edge para compartir la pestaña.';
    dialog.showModal();
  });
  document.getElementById('instagramClose').addEventListener('click', () => dialog.close());
  stop.addEventListener('click', () => finish(current, 'Envío detenido.'));

  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    if (current || !supported) return;
    const url = urlInput.value.trim();
    const key = keyInput.value.trim();
    if (!url || !key) return;
    const session = {};
    current = session;
    render();
    status.textContent = 'Selecciona la pestaña Heart Rate en el selector del navegador.';

    try {
      session.capture = await navigator.mediaDevices.getDisplayMedia({
        video: { displaySurface: 'browser', frameRate: { ideal: 30, max: 30 } },
        audio: false,
        selfBrowserSurface: 'exclude',
        surfaceSwitching: 'exclude',
        monitorTypeSurfaces: 'exclude',
      });
      if (current !== session) {
        session.capture.getTracks().forEach((track) => track.stop());
        return;
      }
      const [track] = session.capture.getVideoTracks();
      if (!isLiveTab(track)) {
        finish(session, 'En una ventana normal de Chrome o Edge, elige la pestaña Heart Rate de este servidor.');
        return;
      }
      track.addEventListener('ended', () => finish(session, 'Se dejó de compartir la pestaña.'));
      track.addEventListener('capturehandlechange', () => {
        if (!isLiveTab(track)) finish(session, 'El envío se detuvo porque cambió la pestaña compartida.');
      });

      const recorder = session.recorder = new MediaRecorder(session.capture, { mimeType, videoBitsPerSecond: 3500000 });
      const endpoint = new URL('/instagram-stream', location.href);
      endpoint.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
      const socket = session.socket = new WebSocket(endpoint);
      status.textContent = 'Conectando con Instagram…';

      socket.addEventListener('open', () => {
        if (current !== session) return;
        socket.send(JSON.stringify({ type: 'start', url, key }));
        keyInput.value = '';
      });
      socket.addEventListener('message', (event) => {
        if (current !== session) return;
        const message = JSON.parse(event.data);
        if (message.type === 'ready') {
          try { recorder.start(250); } catch { finish(session, 'El navegador no pudo iniciar la captura.'); }
        }
        if (message.type === 'sending') {
          status.textContent = 'Señal enviada. Revisa la vista previa e inicia el vivo en Instagram Live Producer.';
        }
        if (message.type === 'error') finish(session, message.message);
      });
      socket.addEventListener('close', () => finish(session, 'Se cerró la conexión con el servidor de transmisión.'));
      recorder.addEventListener('error', () => finish(session, 'El navegador dejó de capturar la pestaña.'));
      recorder.addEventListener('dataavailable', ({ data }) => {
        if (current !== session || !data.size || socket.readyState !== WebSocket.OPEN) return;
        if (socket.bufferedAmount + data.size > 4 * 1024 * 1024) {
          finish(session, 'El servidor dejó de recibir el video a tiempo.');
          return;
        }
        socket.send(data);
      });
    } catch (error) {
      finish(session, error.name === 'NotAllowedError'
        ? 'Se canceló la selección de pestaña.' : 'El navegador no pudo capturar la vista en vivo.');
    }
  });
})();
