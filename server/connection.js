'use strict';

const os = require('os');
const QRCode = require('qrcode');

/** Usa la IP de red cuando el dashboard se abre en localhost: el celular
 * no puede llegar al servidor con la dirección de loopback de la Mac. */
async function connectionDetails(origin, interfaces = os.networkInterfaces()) {
  const page = new URL(origin);
  if (!['http:', 'https:'].includes(page.protocol) || page.username || page.password) {
    throw new Error('Origen inválido');
  }
  const local = page.hostname === 'localhost' || page.hostname.endsWith('.localhost') ||
    /^127\.\d+\.\d+\.\d+$/.test(page.hostname) || page.hostname === '[::1]';
  let hosts = [page.host];
  if (local) {
    hosts = [...new Set(Object.entries(interfaces)
      // Prioriza Wi-Fi/Ethernet frente a interfaces de túneles/VPN.
      .sort(([a], [b]) => Number(!/^(en|eth|wlan|wi-?fi)/i.test(a)) -
        Number(!/^(en|eth|wlan|wi-?fi)/i.test(b)))
      .flatMap(([, addresses]) => addresses || [])
      .filter((address) => address.family === 'IPv4' && !address.internal &&
        !address.address.startsWith('169.254.'))
      .map((address) => `${address.address}${page.port ? ':' + page.port : ''}`))];
  }
  const protocol = page.protocol === 'https:' ? 'wss:' : 'ws:';
  return {
    local,
    connections: await Promise.all(hosts.map(async (host) => {
      const url = `${protocol}//${host}`;
      const svg = await QRCode.toString(url, {
        type: 'svg', errorCorrectionLevel: 'M', margin: 4,
        color: { dark: '#000000', light: '#ffffff' },
      });
      return { url, qr: `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}` };
    })),
  };
}

module.exports = { connectionDetails };
