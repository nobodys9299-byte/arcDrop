'use strict';

/**
 * Standalone local server mode so ArcDrop Desktop can run via pure Node.js
 * (`npm run serve`) without Electron, serving the identical UI on localhost.
 */
const fs = require('fs');
const http = require('http');
const path = require('path');
const { exec } = require('child_process');
const { ArcDropEngine } = require('./lan-engine');

const UI_PORT = Number(process.env.ARCDROP_UI_PORT || 45828);
const RENDERER_DIR = path.join(__dirname, '../renderer');
const ASSETS_DIR = path.join(__dirname, '../../assets');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json'
};

let qrLib = null;
try {
  qrLib = require('qrcode');
} catch {
  qrLib = null;
}

async function main() {
  const engine = new ArcDropEngine();
  await engine.start();

  const sseClients = new Set();
  const broadcast = (event, data) => {
    const payload = `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
    for (const res of sseClients) {
      res.write(payload);
    }
  };
  engine.on('state', (s) => broadcast('state', s));
  engine.on('toast', (t) => broadcast('toast', t));

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || '/', `http://127.0.0.1:${UI_PORT}`);
    if (url.pathname === '/api/ui/events') {
      res.writeHead(200, {
        'Content-Type': 'text/event-stream',
        'Cache-Control': 'no-cache',
        Connection: 'keep-alive'
      });
      res.write(`event: state\ndata: ${JSON.stringify(engine.getSnapshot())}\n\n`);
      sseClients.add(res);
      req.on('close', () => sseClients.delete(res));
      return;
    }

    if (url.pathname === '/api/ui/state') {
      return sendJson(res, 200, engine.getSnapshot());
    }

    if (url.pathname === '/api/ui/qr') {
      const uri = url.searchParams.get('uri') || engine.getSelfInfo(true).pairUri;
      if (qrLib) {
        const dataUrl = await qrLib.toDataURL(uri, {
          margin: 1,
          width: 320,
          color: { dark: '#090B12', light: '#FFFFFF' }
        });
        return sendJson(res, 200, { dataUrl });
      }
      return sendJson(res, 200, { dataUrl: null, uri });
    }

    if (req.method === 'POST' && url.pathname.startsWith('/api/ui/')) {
      const body = await readBody(req);
      const action = url.pathname.replace('/api/ui/', '');
      try {
        switch (action) {
          case 'discover': engine.triggerDiscovery(); return sendJson(res, 200, { ok: true });
          case 'list-peer-files': return sendJson(res, 200, { items: await engine.listPeerFiles(body.peerId) });
          case 'receive-peer-files': return sendJson(res, 200, { items: await engine.receiveFilesFromPeer(body.peerId, body.items) });
          case 'pair': return sendJson(res, 200, await engine.pairWithHost(body.host, Number(body.port) || 45820, body.pin));
          case 'probe': return sendJson(res, 200, await engine.probeHost(body.host, Number(body.port) || 45820));
          case 'send-clipboard': return sendJson(res, 200, await engine.sendClipboard(body.peerId, body.text));
          case 'respond-session': return sendJson(res, 200, { ok: engine.respondToSession(body.sessionId, Boolean(body.accept), Boolean(body.trust)) });
          case 'update-settings': return sendJson(res, 200, engine.updateSettings(body));
          case 'remove-trusted': engine.removeTrustedDevice(body.deviceId); return sendJson(res, 200, { ok: true });
          case 'clear-history': engine.clearHistory(); return sendJson(res, 200, { ok: true });
          case 'delete-history-item': engine.deleteHistoryItem(body.id); return sendJson(res, 200, { ok: true });
          case 'cancel-transfer': return sendJson(res, 200, { ok: engine.cancelTransfer(body.id) });
          case 'cancel-all': return sendJson(res, 200, { count: engine.cancelAllTransfers() });
          case 'retry-transfer': return sendJson(res, 200, await engine.retryTransfer(body.id));
          case 'retry-all': await engine.retryAllFailed(); return sendJson(res, 200, { ok: true });
          case 'clear-completed-transfers': engine.clearCompletedTransfers(); return sendJson(res, 200, { ok: true });
          case 'clear-clipboard': engine.clearClipboard(); return sendJson(res, 200, { ok: true });
          case 'delete-clipboard-item': engine.deleteClipboardItem(body.id); return sendJson(res, 200, { ok: true });
          case 'open-folder': {
            const target = body.dirPath || engine.state.downloadDir;
            if (process.platform === 'win32') exec(`explorer "${target}"`);
            return sendJson(res, 200, { ok: true });
          }
          default: return sendJson(res, 404, { error: 'Unknown action' });
        }
      } catch (err) {
        return sendJson(res, 400, { error: err.message });
      }
    }

    // Serve static assets
    if (url.pathname.startsWith('/assets/')) {
      const safe = path.normalize(url.pathname.replace('/assets/', '')).replace(/^(\.\.(\/|\\|$))+/, '');
      const full = path.join(ASSETS_DIR, safe);
      if (fs.existsSync(full) && fs.statSync(full).isFile()) {
        res.writeHead(200, { 'Content-Type': MIME[path.extname(full)] || 'application/octet-stream' });
        return fs.createReadStream(full).pipe(res);
      }
    }

    const reqPath = url.pathname === '/' ? '/index.html' : url.pathname;
    const safe = path.normalize(reqPath).replace(/^(\.\.(\/|\\|$))+/, '');
    const full = path.join(RENDERER_DIR, safe);
    if (fs.existsSync(full) && fs.statSync(full).isFile()) {
      res.writeHead(200, { 'Content-Type': MIME[path.extname(full)] || 'application/octet-stream' });
      return fs.createReadStream(full).pipe(res);
    }

    res.writeHead(404);
    res.end('Not found');
  });

  server.listen(UI_PORT, '127.0.0.1', () => {
    const self = engine.getSelfInfo(true);
    console.log(`ArcDrop Desktop running!`);
    console.log(`  LAN endpoint : http://${self.host}:${self.port}`);
    console.log(`  Pairing PIN  : ${self.pin}`);
    console.log(`  UI preview   : http://127.0.0.1:${UI_PORT}`);
  });
}

function sendJson(res, status, data) {
  const b = Buffer.from(JSON.stringify(data), 'utf8');
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': b.length });
  res.end(b);
}

function readBody(req) {
  return new Promise((resolve) => {
    const chunks = [];
    req.on('data', c => chunks.push(c));
    req.on('end', () => {
      try {
        resolve(chunks.length ? JSON.parse(Buffer.concat(chunks).toString('utf8')) : {});
      } catch {
        resolve({});
      }
    });
  });
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
