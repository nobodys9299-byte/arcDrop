'use strict';

const crypto = require('crypto');
const dgram = require('dgram');
const EventEmitter = require('events');
const fs = require('fs');
const http = require('http');
const os = require('os');
const path = require('path');

const {
  sanitizeFilename,
  resolveUniquePath,
  safeEqual,
  generatePin,
  generateToken,
  fingerprintOf,
  getLocalAddresses,
  guessMime,
  buildPairUri
} = require('./utils');

const PROTO = 'arcdrop/1';
const MULTICAST_GROUP = '239.255.42.99';
const DISCOVERY_PORT = 45821;
const DEFAULT_HTTP_PORT = 45820;
const ANNOUNCE_INTERVAL_MS = 2200;
const PEER_TIMEOUT_MS = 35000;
const MAX_FILE_SIZE = 20 * 1024 * 1024 * 1024; // 20 GB
const MAX_JSON_BODY = 2 * 1024 * 1024; // 2 MB

function getDefaultDownloadDir() {
  const downloads = path.join(os.homedir(), 'Downloads', 'ArcDrop');
  return downloads;
}

class ArcDropEngine extends EventEmitter {
  constructor(options = {}) {
    super();
    this.dataDir = options.dataDir || path.join(os.homedir(), '.arcdrop');
    this.stateFile = path.join(this.dataDir, 'state.json');
    this.preferredPort = options.httpPort ?? DEFAULT_HTTP_PORT;
    this.discoveryPort = options.discoveryPort ?? DISCOVERY_PORT;
    this.disableDiscovery = Boolean(options.disableDiscovery);
    this.deviceType = options.deviceType || 'desktop';
    this.platformName = options.platformName || (process.platform === 'win32' ? 'windows' : process.platform === 'darwin' ? 'macos' : 'linux');

    fs.mkdirSync(this.dataDir, { recursive: true });
    this.state = this._loadState(options);
    fs.mkdirSync(this.state.downloadDir, { recursive: true });

    this.httpPort = this.preferredPort;
    this.httpServer = null;
    this.httpAgent = new http.Agent({ keepAlive: true, maxSockets: 6 });
    this.udpSocket = null;
    this.announceTimer = null;
    this.pruneTimer = null;

    this.peers = new Map(); // id -> peer object
    this.sessions = new Map(); // sessionId -> incoming session
    this.transfers = new Map(); // transferId -> active/recent transfer item
    this._lastTransferEmitMs = 0;
    this.transferSeq = 0;
    this.transferSeqMap = new Map();
    this.cancelledQueued = new Set();
    this.cancelledQueuedUploads = new Set();
    this.outgoingQueue = [];
    this.queueRunning = false;
    this.activeControls = new Map(); // transferId -> { abort() }
    this.retryMeta = new Map(); // transferId -> retry descriptor
    this.sharedFiles = new Map(); // fileId -> { fullPath, name, size, mime, fromName, receivedAt, sha256 }
    this.started = false;
  }

  _expandPaths(inputPaths = []) {
    const files = [];
    const seen = new Set();
    const walk = (target) => {
      if (!target) return;
      let stat;
      try { stat = fs.statSync(target); } catch { return; }
      if (stat.isFile()) {
        const abs = path.resolve(target);
        if (!seen.has(abs)) {
          seen.add(abs);
          files.push(abs);
        }
      } else if (stat.isDirectory()) {
        let entries = [];
        try { entries = fs.readdirSync(target, { withFileTypes: true }); } catch { return; }
        for (const ent of entries) {
          if (ent.name.startsWith('.')) continue;
          walk(path.join(target, ent.name));
        }
      }
    };
    for (const p of inputPaths) walk(p);
    return files;
  }

  cancelTransfer(transferId) {
    const t = this.transfers.get(transferId);
    if (t && t.status === 'queued') {
      this.cancelledQueued.add(transferId);
      if (transferId.startsWith('in-')) this.cancelledQueuedUploads.add(transferId);
      t.status = 'cancelled';
      t.error = 'Cancelled';
      t.retryAvailable = this.retryMeta.has(transferId);
      t.updatedAt = Date.now();
      this._emitState();
      return true;
    }
    const ctrl = this.activeControls.get(transferId);
    if (ctrl) {
      try { ctrl.abort(); } catch { /* ignore */ }
    }
    if (t && t.status === 'active') {
      t.status = 'cancelled';
      t.error = 'Cancelled';
      t.retryAvailable = this.retryMeta.has(transferId);
      t.updatedAt = Date.now();
      this._emitState();
      return true;
    }
    return false;
  }

  cancelAllTransfers() {
    let count = 0;
    for (const [id, t] of this.transfers.entries()) {
      if (t.status === 'active' || t.status === 'queued') {
        this.cancelTransfer(id);
        count += 1;
      }
    }
    return count;
  }

  clearCompletedTransfers() {
    for (const [id, t] of this.transfers.entries()) {
      if (t.status === 'completed') {
        this.transfers.delete(id);
        this.transferSeqMap.delete(id);
        this.retryMeta.delete(id);
      }
    }
    this._emitState();
  }

  deleteHistoryItem(id) {
    this.state.history = this.state.history.filter(h => h.id !== id);
    this._saveState();
    this._emitState();
  }

  async retryTransfer(transferId) {
    const meta = this.retryMeta.get(transferId);
    if (!meta) throw new Error('Original file is no longer available to resend');
    this.transfers.delete(transferId);
    this.retryMeta.delete(transferId);
    this._emitState();
    if (meta.kind === 'send') {
      return this.sendFiles(meta.peerId, [meta.filePath]);
    }
    if (meta.kind === 'receive') {
      return this.receiveFilesFromPeer(meta.peerId, [meta.remoteItem]);
    }
  }

  async retryAllFailed() {
    const jobs = [];
    for (const [id, t] of Array.from(this.transfers.entries())) {
      if ((t.status === 'failed' || t.status === 'cancelled') && this.retryMeta.has(id)) {
        jobs.push({ id, meta: this.retryMeta.get(id) });
        this.transfers.delete(id);
        this.retryMeta.delete(id);
      }
    }
    this._emitState();
    for (const j of jobs) {
      try {
        if (j.meta.kind === 'send') await this.sendFiles(j.meta.peerId, [j.meta.filePath]);
        if (j.meta.kind === 'receive') await this.receiveFilesFromPeer(j.meta.peerId, [j.meta.remoteItem]);
      } catch { /* individual error already surfaced in transfer row */ }
    }
  }

  _loadState(options) {
    let loaded = {};
    if (fs.existsSync(this.stateFile)) {
      try {
        loaded = JSON.parse(fs.readFileSync(this.stateFile, 'utf8'));
      } catch {
        loaded = {};
      }
    }
    const id = loaded.id || crypto.randomUUID();
    const defaultName = options.deviceName || os.hostname() || 'ArcDrop PC';
    const baseDir = options.downloadDir ? path.resolve(options.downloadDir) : (loaded.downloadDir || getDefaultDownloadDir());
    return {
      id,
      name: loaded.name || defaultName,
      pin: loaded.pin || generatePin(),
      accepting: loaded.accepting !== undefined ? Boolean(loaded.accepting) : true,
      autoAccept: loaded.autoAccept !== undefined ? Boolean(loaded.autoAccept) : false,
      theme: ['dark', 'light', 'amoled'].includes(loaded.theme) ? loaded.theme : 'dark',
      downloadDir: baseDir,
      trustedDevices: loaded.trustedDevices || {}, // id -> { id, name, type, token, fingerprint, pairedAt }
      history: Array.isArray(loaded.history) ? loaded.history.slice(0, 120) : [],
      inbox: Array.isArray(loaded.inbox) ? loaded.inbox.slice(0, 200) : [],
      clipboard: Array.isArray(loaded.clipboard) ? loaded.clipboard.slice(0, 50) : []
    };
  }

  _saveState() {
    try {
      const tmp = `${this.stateFile}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify({
        ...this.state,
        history: this.state.history.slice(0, 120),
        inbox: this.state.inbox.slice(0, 200),
        clipboard: this.state.clipboard.slice(0, 50)
      }, null, 2), 'utf8');
      fs.renameSync(tmp, this.stateFile);
    } catch (err) {
      this.emit('error-log', err.message);
    }
  }

  getSelfInfo(includeSecret = false) {
    const addrs = getLocalAddresses();
    const primaryHost = addrs[0]?.address || '127.0.0.1';
    const fp = fingerprintOf(this.state.id);
    const info = {
      proto: PROTO,
      id: this.state.id,
      name: this.state.name,
      type: this.deviceType,
      platform: this.platformName,
      version: '1.0.0',
      port: this.httpPort,
      host: primaryHost,
      hosts: addrs.map(a => a.address),
      fingerprint: fp,
      accepting: this.state.accepting,
      autoAccept: this.state.autoAccept,
      theme: this.state.theme
    };
    if (includeSecret) {
      info.pin = this.state.pin;
      info.downloadDir = this.state.downloadDir;
      info.pairUri = buildPairUri({
        host: primaryHost,
        port: this.httpPort,
        id: this.state.id,
        pin: this.state.pin,
        name: this.state.name,
        type: this.deviceType,
        fingerprint: fp
      });
    }
    return info;
  }

  getSnapshot() {
    return {
      self: this.getSelfInfo(true),
      peers: Array.from(this.peers.values()).sort((a, b) => a.name.localeCompare(b.name)),
      trustedDevices: Object.values(this.state.trustedDevices).map(({ token, ...rest }) => rest),
      pendingRequests: Array.from(this.sessions.values())
        .filter(s => s.status === 'pending')
        .map(s => ({
          sessionId: s.sessionId,
          from: s.from,
          files: s.files,
          totalBytes: s.totalBytes,
          createdAt: s.createdAt
        })),
      transfers: Array.from(this.transfers.values()).sort((a, b) => {
        const rank = (s) => s === 'active' ? 0 : s === 'queued' ? 1 : (s === 'failed' || s === 'cancelled') ? 2 : 3;
        const ra = rank(a.status);
        const rb = rank(b.status);
        if (ra !== rb) return ra - rb;
        if (a.status === 'queued') {
          return (this.transferSeqMap.get(a.id) || 0) - (this.transferSeqMap.get(b.id) || 0);
        }
        return b.updatedAt - a.updatedAt;
      }).slice(0, 60),
      history: this.state.history,
      inbox: this.state.inbox,
      clipboard: this.state.clipboard
    };
  }

  _emitState() {
    this.emit('state', this.getSnapshot());
  }

  updateSettings(patch = {}) {
    if (typeof patch.name === 'string' && patch.name.trim()) {
      this.state.name = patch.name.trim().slice(0, 48);
    }
    if (typeof patch.accepting === 'boolean') {
      this.state.accepting = patch.accepting;
    }
    if (typeof patch.autoAccept === 'boolean') {
      this.state.autoAccept = patch.autoAccept;
    }
    if (['dark', 'light', 'amoled'].includes(patch.theme)) {
      this.state.theme = patch.theme;
    }
    if (typeof patch.downloadDir === 'string' && patch.downloadDir.trim()) {
      let target = path.resolve(patch.downloadDir.trim());
      if (path.basename(target).toLowerCase() !== 'arcdrop') {
        target = path.join(target, 'ArcDrop');
      }
      fs.mkdirSync(target, { recursive: true });
      this.state.downloadDir = target;
    }
    if (patch.rotatePin) {
      this.state.pin = generatePin();
    }
    this._saveState();
    this._broadcastPacket('announce');
    this._emitState();
    return this.getSelfInfo(true);
  }

  removeTrustedDevice(deviceId) {
    if (this.state.trustedDevices[deviceId]) {
      delete this.state.trustedDevices[deviceId];
      this._saveState();
      this._emitState();
    }
  }

  clearHistory() {
    this.state.history = [];
    this._saveState();
    this._emitState();
  }

  clearClipboard() {
    this.state.clipboard = [];
    this._saveState();
    this._emitState();
  }

  deleteClipboardItem(id) {
    this.state.clipboard = this.state.clipboard.filter(c => c.id !== id);
    this._saveState();
    this._emitState();
  }

  async start() {
    if (this.started) return;
    await this._startHttpServer();
    if (!this.disableDiscovery) {
      this._startDiscovery();
    }
    this.pruneTimer = setInterval(() => this._prunePeers(), 2500);
    this.started = true;
    this._emitState();
  }

  async stop() {
    if (!this.started) return;
    this.started = false;
    if (this.announceTimer) {
      clearInterval(this.announceTimer);
      this.announceTimer = null;
    }
    if (this.pruneTimer) {
      clearInterval(this.pruneTimer);
      this.pruneTimer = null;
    }
    if (this.udpSocket) {
      try {
        this._broadcastPacket('bye');
      } catch { /* ignore */ }
      await new Promise(resolve => {
        this.udpSocket.close(() => resolve());
      });
      this.udpSocket = null;
    }
    if (this.httpServer) {
      await new Promise(resolve => this.httpServer.close(() => resolve()));
      this.httpServer = null;
    }
  }

  _startHttpServer() {
    return new Promise((resolve, reject) => {
      const server = http.createServer((req, res) => {
        this._handleHttpRequest(req, res).catch(err => {
          if (!res.headersSent) {
            this._sendJson(res, 500, { ok: false, error: err.message || 'Internal error' });
          } else {
            res.destroy();
          }
        });
      });
      server.on('connection', (socket) => {
        try { socket.setNoDelay(true); } catch { /* ignore */ }
      });

      const tryListen = (port) => {
        server.once('error', (err) => {
          if (err.code === 'EADDRINUSE' && port < this.preferredPort + 10) {
            tryListen(port + 1);
          } else {
            reject(err);
          }
        });
        server.listen(port, '0.0.0.0', () => {
          this.httpPort = server.address().port;
          this.httpServer = server;
          resolve();
        });
      };

      tryListen(this.preferredPort);
    });
  }

  _startDiscovery() {
    const socket = dgram.createSocket({ type: 'udp4', reuseAddr: true });
    socket.on('error', (err) => {
      this.emit('error-log', `Discovery UDP warning: ${err.message}`);
    });
    socket.on('message', (msg, rinfo) => {
      this._handleUdpMessage(msg, rinfo);
    });
    socket.bind(this.discoveryPort, () => {
      try {
        socket.setBroadcast(true);
      } catch { /* ignore */ }
      try {
        socket.addMembership(MULTICAST_GROUP);
      } catch { /* ignore if no multicast route */ }
      this.udpSocket = socket;
      this._broadcastPacket('discover');
      this._broadcastPacket('announce');
      setTimeout(() => this._broadcastPacket('discover'), 300);
      this.announceTimer = setInterval(() => this._broadcastPacket('announce'), ANNOUNCE_INTERVAL_MS);
    });
  }

  _broadcastPacket(kind) {
    if (!this.udpSocket) return;
    const packet = Buffer.from(JSON.stringify({
      proto: PROTO,
      kind,
      id: this.state.id,
      name: this.state.name,
      type: this.deviceType,
      platform: this.platformName,
      version: '1.0.0',
      port: this.httpPort,
      fingerprint: fingerprintOf(this.state.id),
      accepting: this.state.accepting,
      ts: Date.now()
    }));

    const targets = new Set([MULTICAST_GROUP, '255.255.255.255']);
    for (const a of getLocalAddresses()) {
      if (a.broadcast) targets.add(a.broadcast);
    }
    for (const target of targets) {
      try {
        this.udpSocket.send(packet, 0, packet.length, this.discoveryPort, target);
      } catch { /* ignore */ }
    }
  }

  triggerDiscovery() {
    this._broadcastPacket('discover');
    this._broadcastPacket('announce');
    setTimeout(() => this._broadcastPacket('discover'), 300);
  }

  _handleUdpMessage(msg, rinfo) {
    let data;
    try {
      data = JSON.parse(msg.toString('utf8'));
    } catch {
      return;
    }
    if (!data || data.proto !== PROTO || !data.id || data.id === this.state.id) return;

    if (data.kind === 'bye') {
      if (this.peers.delete(data.id)) {
        this._emitState();
      }
      return;
    }

    const peer = {
      id: String(data.id),
      name: String(data.name || 'Device').slice(0, 48),
      type: ['mobile', 'tv', 'desktop'].includes(data.type) ? data.type : 'desktop',
      platform: String(data.platform || 'unknown'),
      host: rinfo.address,
      port: Number(data.port) || DEFAULT_HTTP_PORT,
      fingerprint: String(data.fingerprint || fingerprintOf(data.id)),
      accepting: data.accepting !== false,
      trusted: Boolean(this.state.trustedDevices[data.id]),
      lastSeen: Date.now()
    };

    const existing = this.peers.get(peer.id);
    const changed = !existing ||
      existing.name !== peer.name ||
      existing.host !== peer.host ||
      existing.port !== peer.port ||
      existing.accepting !== peer.accepting ||
      existing.trusted !== peer.trusted;

    this.peers.set(peer.id, peer);
    if (data.kind === 'discover') {
      this._broadcastPacket('announce');
    }
    if (changed) {
      this._emitState();
    }
  }

  _prunePeers() {
    const now = Date.now();
    let removed = false;
    for (const [id, peer] of this.peers.entries()) {
      if (peer.manual) continue;
      if (now - peer.lastSeen > PEER_TIMEOUT_MS) {
        this.peers.delete(id);
        removed = true;
      }
    }
    if (removed) this._emitState();
  }

  addOrUpdatePeer(peer) {
    if (!peer || !peer.id || peer.id === this.state.id) return;
    this.peers.set(peer.id, {
      id: peer.id,
      name: String(peer.name || 'Device').slice(0, 48),
      type: ['mobile', 'tv', 'desktop'].includes(peer.type) ? peer.type : 'mobile',
      platform: String(peer.platform || 'unknown'),
      host: peer.host,
      port: Number(peer.port) || DEFAULT_HTTP_PORT,
      fingerprint: peer.fingerprint || fingerprintOf(peer.id),
      accepting: peer.accepting !== false,
      trusted: Boolean(this.state.trustedDevices[peer.id]),
      manual: true,
      lastSeen: Date.now()
    });
    this._emitState();
  }

  _sendJson(res, status, payload) {
    const body = Buffer.from(JSON.stringify(payload), 'utf8');
    res.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': body.length,
      'X-ArcDrop-Proto': PROTO,
      'Cache-Control': 'no-store'
    });
    res.end(body);
  }

  _readJson(req) {
    return new Promise((resolve, reject) => {
      let total = 0;
      const chunks = [];
      req.on('data', (chunk) => {
        total += chunk.length;
        if (total > MAX_JSON_BODY) {
          reject(new Error('JSON payload too large'));
          req.destroy();
          return;
        }
        chunks.push(chunk);
      });
      req.on('end', () => {
        if (chunks.length === 0) return resolve({});
        try {
          resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
        } catch {
          reject(new Error('Invalid JSON payload'));
        }
      });
      req.on('error', reject);
    });
  }

  _isAuthorized(fromId, pin, token) {
    if (pin && safeEqual(pin, this.state.pin)) return true;
    const trusted = fromId ? this.state.trustedDevices[fromId] : null;
    if (trusted && token && safeEqual(token, trusted.token)) return true;
    return false;
  }

  _isTokenValid(token) {
    if (!token) return false;
    return Object.values(this.state.trustedDevices).some(d => safeEqual(token, d.token));
  }

  async _handleHttpRequest(req, res) {
    const url = new URL(req.url || '/', `http://127.0.0.1:${this.httpPort}`);
    const pathname = url.pathname;
    const method = (req.method || 'GET').toUpperCase();

    if (method === 'OPTIONS') {
      res.writeHead(204, {
        'Access-Control-Allow-Origin': '*',
        'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
        'Access-Control-Allow-Headers': 'Content-Type, X-ArcDrop-Token'
      });
      return res.end();
    }

    if (method === 'GET' && pathname === '/api/v1/info') {
      return this._sendJson(res, 200, this.getSelfInfo(false));
    }

    if (method === 'POST' && pathname === '/api/v1/pair') {
      const body = await this._readJson(req);
      if (!safeEqual(body.pin, this.state.pin)) {
        return this._sendJson(res, 403, { ok: false, error: 'Invalid pairing PIN' });
      }
      const dev = body.device || {};
      if (!dev.id) {
        return this._sendJson(res, 400, { ok: false, error: 'Missing device id' });
      }
      const token = generateToken();
      this.state.trustedDevices[dev.id] = {
        id: String(dev.id),
        name: String(dev.name || 'Device').slice(0, 48),
        type: ['mobile', 'tv', 'desktop'].includes(dev.type) ? dev.type : 'mobile',
        platform: String(dev.platform || 'unknown'),
        fingerprint: String(dev.fingerprint || fingerprintOf(dev.id)),
        token,
        pairedAt: Date.now()
      };
      this._saveState();
      if (this.peers.has(dev.id)) {
        this.peers.get(dev.id).trusted = true;
      }
      this.emit('toast', { kind: 'success', message: `Paired with ${dev.name || 'device'}` });
      this._emitState();
      return this._sendJson(res, 200, { ok: true, token, device: this.getSelfInfo(false) });
    }

    if (method === 'POST' && pathname === '/api/v1/send-request') {
      if (!this.state.accepting) {
        return this._sendJson(res, 200, { status: 'rejected', reason: 'Receiver paused incoming files' });
      }
      const body = await this._readJson(req);
      const sessionId = String(body.sessionId || crypto.randomUUID());
      const from = body.from || {};
      const files = Array.isArray(body.files) ? body.files.map((f, idx) => ({
        id: String(f.id || `f${idx + 1}`),
        name: sanitizeFilename(f.name),
        size: Math.max(0, Number(f.size) || 0),
        mime: String(f.mime || guessMime(f.name)),
        sha256: String(f.sha256 || '')
      })) : [];
      if (files.length === 0) {
        return this._sendJson(res, 400, { status: 'rejected', reason: 'No files provided' });
      }
      const oversized = files.find(f => f.size > MAX_FILE_SIZE);
      if (oversized) {
        return this._sendJson(res, 413, { status: 'rejected', reason: 'File exceeds 20 GB limit' });
      }
      const totalBytes = files.reduce((acc, f) => acc + f.size, 0);
      const remoteHost = (req.socket.remoteAddress || '').replace(/^::ffff:/, '');
      const senderInfo = {
        id: String(from.id || remoteHost),
        name: String(from.name || remoteHost || 'Nearby Device').slice(0, 48),
        type: ['mobile', 'tv', 'desktop'].includes(from.type) ? from.type : 'mobile',
        platform: String(from.platform || 'unknown'),
        host: remoteHost,
        port: Number(from.port) || DEFAULT_HTTP_PORT,
        fingerprint: String(from.fingerprint || '')
      };

      const authorized = this._isAuthorized(senderInfo.id, body.pin, body.token);
      const autoAccept = authorized || this.state.autoAccept;
      const uploadToken = generateToken();
      const session = {
        sessionId,
        from: senderInfo,
        files,
        totalBytes,
        status: autoAccept ? 'accepted' : 'pending',
        uploadToken,
        receivedCount: 0,
        createdAt: Date.now()
      };
      this.sessions.set(sessionId, session);

      if (autoAccept) {
        this._enqueueIncomingPreview(session);
        this.emit('incoming-accepted', session);
        this._emitState();
        return this._sendJson(res, 200, { status: 'accepted', sessionId, uploadToken });
      }

      this.emit('incoming-request', {
        sessionId,
        from: senderInfo,
        files,
        totalBytes,
        createdAt: session.createdAt
      });
      this._emitState();
      return this._sendJson(res, 200, { status: 'pending', sessionId });
    }

    const sessionMatch = pathname.match(/^\/api\/v1\/session\/([^/]+)$/);
    if (method === 'GET' && sessionMatch) {
      const session = this.sessions.get(decodeURIComponent(sessionMatch[1]));
      if (!session) {
        return this._sendJson(res, 404, { status: 'rejected', reason: 'Session not found' });
      }
      if (session.status === 'accepted') {
        return this._sendJson(res, 200, { status: 'accepted', uploadToken: session.uploadToken });
      }
      return this._sendJson(res, 200, { status: session.status, reason: session.reason });
    }

    const completeMatch = pathname.match(/^\/api\/v1\/session\/([^/]+)\/complete$/);
    if (method === 'POST' && completeMatch) {
      const session = this.sessions.get(decodeURIComponent(completeMatch[1]));
      if (session) {
        session.status = 'completed';
        const prefix = `in-${session.sessionId}-`;
        const now = Date.now();
        for (const [id, t] of this.transfers.entries()) {
          if (id.startsWith(prefix) && t.status === 'queued') {
            t.status = 'cancelled';
            t.error = 'Skipped';
            t.updatedAt = now;
          }
        }
        this.emit('toast', {
          kind: 'success',
          message: `Received ${session.receivedCount} file(s) from ${session.from.name}`
        });
        this._emitState();
      }
      return this._sendJson(res, 200, { ok: true });
    }

    if (method === 'POST' && pathname === '/api/v1/upload') {
      const sessionId = url.searchParams.get('sessionId') || '';
      const fileId = url.searchParams.get('fileId') || crypto.randomUUID();
      const rawName = url.searchParams.get('name') || 'file';
      const declaredSize = Math.max(0, Number(url.searchParams.get('size') || req.headers['content-length'] || 0));
      const mime = url.searchParams.get('mime') || guessMime(rawName);
      const token = url.searchParams.get('token') || req.headers['x-arcdrop-token'] || '';

      const session = this.sessions.get(sessionId);
      if (!session || session.status !== 'accepted' || !safeEqual(token, session.uploadToken)) {
        return this._sendJson(res, 403, { ok: false, error: 'Unauthorized upload session' });
      }
      if (declaredSize > MAX_FILE_SIZE) {
        return this._sendJson(res, 413, { ok: false, error: 'File exceeds limit' });
      }

      const transferId = `in-${sessionId}-${fileId}`;
      if (this.cancelledQueuedUploads.delete(transferId)) {
        return this._sendJson(res, 409, { ok: false, error: 'Cancelled by receiver' });
      }
      fs.mkdirSync(this.state.downloadDir, { recursive: true });
      const { fullPath, savedName } = resolveUniquePath(this.state.downloadDir, rawName);
      const partPath = `${fullPath}.part`;
      const hash = crypto.createHash('sha256');
      const startedAt = Date.now();
      let receivedBytes = 0;
      let lastProgressEmit = 0;

      const transfer = {
        id: transferId,
        direction: 'receive',
        peerName: session.from.name,
        peerType: session.from.type,
        fileName: savedName,
        totalBytes: declaredSize,
        transferredBytes: 0,
        speedBps: 0,
        progress: 0,
        status: 'active',
        updatedAt: startedAt
      };
      this.transfers.set(transferId, transfer);
      this._emitState();

      let cancelled = false;
      this.activeControls.set(transferId, {
        abort: () => {
          cancelled = true;
          try { req.destroy(new Error('Cancelled by user')); } catch { /* ignore */ }
        }
      });

      await new Promise((resolve, reject) => {
        const out = fs.createWriteStream(partPath, { highWaterMark: 4 * 1024 * 1024 });
        let failed = false;

        const fail = (err) => {
          if (failed) return;
          failed = true;
          this.activeControls.delete(transferId);
          out.destroy();
          fs.unlink(partPath, () => {});
          transfer.status = cancelled ? 'cancelled' : 'failed';
          transfer.error = cancelled ? 'Cancelled' : err.message;
          transfer.updatedAt = Date.now();
          this._emitState();
          reject(err);
        };

        req.on('data', (chunk) => {
          if (cancelled) return fail(new Error('Cancelled by user'));
          receivedBytes += chunk.length;
          if (receivedBytes > MAX_FILE_SIZE) {
            req.destroy();
            return fail(new Error('Stream exceeded 20 GB limit'));
          }
          hash.update(chunk);
          const now = Date.now();
          if (now - lastProgressEmit >= 220) {
            const elapsed = Math.max(0.05, (now - startedAt) / 1000);
            const speedBps = Math.round(receivedBytes / elapsed);
            transfer.transferredBytes = receivedBytes;
            transfer.speedBps = speedBps;
            transfer.etaSeconds = declaredSize > receivedBytes && speedBps > 0 ? Math.max(1, Math.round((declaredSize - receivedBytes) / speedBps)) : 0;
            transfer.progress = declaredSize > 0 ? Math.min(0.99, receivedBytes / declaredSize) : 0.5;
            transfer.updatedAt = now;
            lastProgressEmit = now;
            this._emitState();
          }
        });

        req.on('aborted', () => fail(new Error('Upload aborted by sender')));
        req.on('error', fail);
        out.on('error', fail);
        out.on('finish', () => {
          if (failed) return;
          this.activeControls.delete(transferId);
          fs.rename(partPath, fullPath, (renameErr) => {
            if (renameErr) return fail(renameErr);
            resolve();
          });
        });
        req.pipe(out);
      });

      const sha256 = hash.digest('hex');
      const now = Date.now();
      const elapsed = Math.max(0.05, (now - startedAt) / 1000);
      transfer.transferredBytes = receivedBytes;
      transfer.totalBytes = declaredSize || receivedBytes;
      transfer.speedBps = Math.round(receivedBytes / elapsed);
      transfer.progress = 1;
      transfer.status = 'completed';
      transfer.savedPath = fullPath;
      transfer.updatedAt = now;

      const inboxItem = {
        id: crypto.randomUUID(),
        name: savedName,
        size: receivedBytes,
        mime,
        sha256,
        path: fullPath,
        fromName: session.from.name,
        fromType: session.from.type,
        receivedAt: now
      };
      this.sharedFiles.set(inboxItem.id, inboxItem);
      this.state.inbox.unshift(inboxItem);
      this.state.history.unshift({
        id: inboxItem.id,
        direction: 'receive',
        fileName: savedName,
        size: receivedBytes,
        mime,
        peerName: session.from.name,
        peerType: session.from.type,
        path: fullPath,
        sha256,
        status: 'completed',
        timestamp: now
      });
      this.state.history = this.state.history.slice(0, 120);
      this.state.inbox = this.state.inbox.slice(0, 200);
      session.receivedCount += 1;
      this._saveState();
      this.emit('file-received', inboxItem);
      this._emitState();

      return this._sendJson(res, 200, {
        ok: true,
        fileId,
        savedName,
        size: receivedBytes,
        sha256,
        path: fullPath
      });
    }

    if (method === 'POST' && pathname === '/api/v1/clipboard') {
      const body = await this._readJson(req);
      const text = String(body.text || '').trim();
      if (!text) {
        return this._sendJson(res, 400, { ok: false, error: 'Empty text' });
      }
      const from = body.from || {};
      const item = {
        id: crypto.randomUUID(),
        direction: 'receive',
        text: text.slice(0, 16000),
        fromName: String(from.name || 'Nearby Device').slice(0, 48),
        fromType: ['mobile', 'tv', 'desktop'].includes(from.type) ? from.type : 'mobile',
        isUrl: /^https?:\/\/\S+$/i.test(text),
        receivedAt: Date.now()
      };
      this.state.clipboard.unshift(item);
      this.state.clipboard = this.state.clipboard.slice(0, 80);
      this._saveState();
      this.emit('clipboard-received', item);
      this._emitState();
      return this._sendJson(res, 200, { ok: true, id: item.id });
    }

    if (method === 'GET' && pathname === '/api/v1/inbox') {
      const token = url.searchParams.get('token') || req.headers['x-arcdrop-token'] || '';
      if (!this.state.accepting || (!this.state.autoAccept && !this._isTokenValid(token))) {
        return this._sendJson(res, 403, { ok: false, error: 'Pair with PIN first to receive files' });
      }
      return this._sendJson(res, 200, {
        items: this.state.inbox.map(({ path: _p, ...rest }) => ({
          ...rest,
          hasThumb: /^image\//i.test(rest.mime || '')
        }))
      });
    }

    const thumbMatch = pathname.match(/^\/api\/v1\/thumb\/([^/]+)$/);
    if (method === 'GET' && thumbMatch) {
      const id = decodeURIComponent(thumbMatch[1]);
      const item = this.state.inbox.find(i => i.id === id);
      if (!item || !item.path || !fs.existsSync(item.path) || !/^image\//i.test(item.mime || '')) {
        return this._sendJson(res, 404, { ok: false });
      }
      res.writeHead(200, { 'Content-Type': item.mime || 'image/jpeg', 'Cache-Control': 'max-age=300' });
      fs.createReadStream(item.path).pipe(res);
      return;
    }

    const dlMatch = pathname.match(/^\/api\/v1\/download\/([^/]+)$/);
    if (method === 'GET' && dlMatch) {
      const token = url.searchParams.get('token') || req.headers['x-arcdrop-token'] || '';
      if (!this.state.accepting || (!this.state.autoAccept && !this._isTokenValid(token))) {
        return this._sendJson(res, 403, { ok: false, error: 'Pair with PIN first to receive files' });
      }
      const id = decodeURIComponent(dlMatch[1]);
      const item = this.state.inbox.find(i => i.id === id);
      if (!item || !item.path || !fs.existsSync(item.path)) {
        return this._sendJson(res, 404, { ok: false, error: 'File not found' });
      }
      const stat = fs.statSync(item.path);
      res.writeHead(200, {
        'Content-Type': item.mime || guessMime(item.name),
        'Content-Length': stat.size,
        'Content-Disposition': `attachment; filename="${sanitizeFilename(item.name)}"`
      });
      const rs = fs.createReadStream(item.path, { highWaterMark: 4 * 1024 * 1024 });
      rs.on('end', () => {
        const fromName = req.headers['x-arcdrop-from-name'] ? decodeURIComponent(String(req.headers['x-arcdrop-from-name'])) : 'Nearby Device';
        const fromType = req.headers['x-arcdrop-from-type'] ? String(req.headers['x-arcdrop-from-type']) : 'mobile';
        this.state.history.unshift({
          id: crypto.randomUUID(),
          direction: 'send',
          fileName: item.name,
          size: stat.size,
          mime: item.mime || guessMime(item.name),
          peerName: fromName,
          peerType: fromType,
          path: item.path,
          sha256: item.sha256 || '',
          status: 'completed',
          timestamp: Date.now()
        });
        this.state.history = this.state.history.slice(0, 120);
        this._saveState();
        this._emitState();
      });
      rs.pipe(res);
      return;
    }

    return this._sendJson(res, 404, { ok: false, error: 'Not found' });
  }

  _enqueueIncomingPreview(session) {
    const now = Date.now();
    for (const f of (session.files || [])) {
      const transferId = `in-${session.sessionId}-${f.id}`;
      if (this.transfers.has(transferId)) continue;
      this.transferSeqMap.set(transferId, ++this.transferSeq);
      this.transfers.set(transferId, {
        id: transferId,
        direction: 'receive',
        peerName: session.from.name,
        peerType: session.from.type,
        fileName: f.name,
        totalBytes: f.size,
        transferredBytes: 0,
        speedBps: 0,
        etaSeconds: 0,
        progress: 0,
        status: 'queued',
        retryAvailable: false,
        updatedAt: now
      });
    }
  }

  respondToSession(sessionId, accept, trustSender = false) {
    const session = this.sessions.get(sessionId);
    if (!session || session.status !== 'pending') return false;
    session.status = accept ? 'accepted' : 'rejected';
    session.reason = accept ? undefined : 'Declined by receiver';
    if (accept) {
      this._enqueueIncomingPreview(session);
    }
    if (accept && trustSender && session.from?.id) {
      this.state.trustedDevices[session.from.id] = {
        id: session.from.id,
        name: session.from.name,
        type: session.from.type,
        platform: session.from.platform,
        fingerprint: session.from.fingerprint || fingerprintOf(session.from.id),
        token: generateToken(),
        pairedAt: Date.now()
      };
      this._saveState();
      if (this.peers.has(session.from.id)) {
        this.peers.get(session.from.id).trusted = true;
      }
    }
    this._emitState();
    return true;
  }

  _httpRequestJson(host, port, method, urlPath, payload, timeoutMs = 10000) {
    return new Promise((resolve, reject) => {
      const body = payload !== undefined ? Buffer.from(JSON.stringify(payload), 'utf8') : null;
      const req = http.request({
        hostname: host,
        port,
        path: urlPath,
        method,
        timeout: timeoutMs,
        headers: body ? {
          'Content-Type': 'application/json; charset=utf-8',
          'Content-Length': body.length
        } : {}
      }, (res) => {
        const chunks = [];
        res.on('data', c => chunks.push(c));
        res.on('end', () => {
          const text = Buffer.concat(chunks).toString('utf8');
          try {
            const parsed = text ? JSON.parse(text) : {};
            resolve({ status: res.statusCode, data: parsed });
          } catch {
            resolve({ status: res.statusCode, data: { raw: text } });
          }
        });
      });
      req.on('timeout', () => {
        req.destroy(new Error('Request timed out'));
      });
      req.on('error', reject);
      if (body) req.write(body);
      req.end();
    });
  }

  async pairWithHost(host, port, pin) {
    const infoRes = await this._httpRequestJson(host, port, 'GET', '/api/v1/info', undefined, 5000);
    if (infoRes.status !== 200 || infoRes.data.proto !== PROTO) {
      throw new Error('Device did not respond as ArcDrop');
    }
    const pairRes = await this._httpRequestJson(host, port, 'POST', '/api/v1/pair', {
      pin: String(pin || '').trim(),
      device: this.getSelfInfo(false)
    }, 8000);
    if (pairRes.status !== 200 || !pairRes.data.ok) {
      throw new Error(pairRes.data?.error || 'Pairing rejected (check PIN)');
    }
    const dev = pairRes.data.device || infoRes.data;
    this.state.trustedDevices[dev.id] = {
      id: dev.id,
      name: dev.name,
      type: dev.type,
      platform: dev.platform,
      fingerprint: dev.fingerprint || fingerprintOf(dev.id),
      token: pairRes.data.token,
      pairedAt: Date.now()
    };
    this._saveState();
    this.addOrUpdatePeer({ ...dev, host, port });
    this.emit('toast', { kind: 'success', message: `Paired with ${dev.name}` });
    return this.peers.get(dev.id);
  }

  async probeHost(host, port = DEFAULT_HTTP_PORT) {
    const res = await this._httpRequestJson(host, Number(port), 'GET', '/api/v1/info', undefined, 4000);
    if (res.status !== 200 || res.data.proto !== PROTO) {
      throw new Error('Not an ArcDrop device');
    }
    const peer = { ...res.data, host, port: Number(port) };
    this.addOrUpdatePeer(peer);
    return this.peers.get(peer.id);
  }

  async listPeerFiles(peerId) {
    const peer = this.peers.get(peerId);
    if (!peer) throw new Error('Peer is no longer reachable');
    const trusted = this.state.trustedDevices[peerId];
    const qs = trusted?.token ? `?token=${encodeURIComponent(trusted.token)}` : '';
    const res = await new Promise((resolve, reject) => {
      const req = http.request({
        hostname: peer.host,
        port: peer.port,
        path: `/api/v1/inbox${qs}`,
        method: 'GET',
        timeout: 8000,
        headers: trusted?.token ? { 'X-ArcDrop-Token': trusted.token } : {}
      }, (resp) => {
        const chunks = [];
        resp.on('data', c => chunks.push(c));
        resp.on('end', () => {
          try {
            const parsed = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
            resolve({ status: resp.statusCode, data: parsed });
          } catch {
            resolve({ status: resp.statusCode, data: {} });
          }
        });
      });
      req.on('timeout', () => req.destroy(new Error('Request timed out')));
      req.on('error', reject);
      req.end();
    });
    if (res.status !== 200) {
      throw new Error(res.data?.error || `Could not load files (HTTP ${res.status})`);
    }
    const items = Array.isArray(res.data.items) ? res.data.items : [];
    const tokQs = trusted?.token ? `?token=${encodeURIComponent(trusted.token)}` : '';
    return items.map((it) => ({
      ...it,
      thumbUrl: it.hasThumb ? `http://${peer.host}:${peer.port}/api/v1/thumb/${encodeURIComponent(it.id)}${tokQs}` : ''
    }));
  }

  receiveFilesFromPeer(peerId, items = []) {
    const peer = this.peers.get(peerId);
    if (!peer) return Promise.reject(new Error('Peer is no longer reachable'));
    if (!Array.isArray(items) || items.length === 0) return Promise.reject(new Error('No files selected'));
    const trusted = this.state.trustedDevices[peerId];
    const now = Date.now();
    return new Promise((resolve, reject) => {
      const batch = {
        kind: 'receive',
        peer,
        total: items.length,
        remaining: items.length,
        saved: [],
        lastError: null,
        resolve,
        reject
      };
      for (const item of items) {
        const transferId = `pull-${crypto.randomUUID()}`;
        this.transferSeqMap.set(transferId, ++this.transferSeq);
        this.transfers.set(transferId, {
          id: transferId,
          direction: 'receive',
          peerName: peer.name,
          peerType: peer.type,
          fileName: item.name || 'file',
          totalBytes: Math.max(0, Number(item.size) || 0),
          transferredBytes: 0,
          speedBps: 0,
          etaSeconds: 0,
          progress: 0,
          status: 'queued',
          retryAvailable: true,
          updatedAt: now
        });
        this.retryMeta.set(transferId, { kind: 'receive', peerId: peer.id, remoteItem: item });
        this.outgoingQueue.push({
          kind: 'receive',
          transferId,
          peer,
          item,
          token: trusted?.token || '',
          batch
        });
      }
      this._emitState();
      this._drainOutgoingQueue();
    });
  }

  _downloadSingleFile(peer, item, token, existingTransferId) {
    return new Promise((resolve, reject) => {
      fs.mkdirSync(this.state.downloadDir, { recursive: true });
      const { fullPath, savedName } = resolveUniquePath(this.state.downloadDir, item.name || 'file');
      const partPath = `${fullPath}.part`;
      const transferId = existingTransferId || `pull-${crypto.randomUUID()}`;
      const startedAt = Date.now();
      let declaredSize = Math.max(0, Number(item.size) || 0);
      let receivedBytes = 0;
      let lastEmit = 0;

      const transfer = this.transfers.get(transferId) || {
        id: transferId,
        direction: 'receive',
        peerName: peer.name,
        peerType: peer.type,
        fileName: savedName,
        totalBytes: declaredSize,
        transferredBytes: 0,
        speedBps: 0,
        etaSeconds: 0,
        progress: 0,
        status: 'active',
        updatedAt: startedAt
      };
      transfer.fileName = savedName;
      transfer.status = 'active';
      transfer.updatedAt = startedAt;
      this.transfers.set(transferId, transfer);
      this.retryMeta.set(transferId, { kind: 'receive', peerId: peer.id, remoteItem: item });
      this._emitState();

      let cancelled = false;
      const qs = token ? `?token=${encodeURIComponent(token)}` : '';
      const req = http.request({
        hostname: peer.host,
        port: peer.port,
        path: `/api/v1/download/${encodeURIComponent(item.id)}${qs}`,
        method: 'GET',
        agent: this.httpAgent,
        headers: {
          ...(token ? { 'X-ArcDrop-Token': token } : {}),
          'X-ArcDrop-From-Name': encodeURIComponent(this.state.name),
          'X-ArcDrop-From-Type': this.deviceType
        }
      }, (res) => {
        if (res.statusCode !== 200) {
          res.resume();
          this.activeControls.delete(transferId);
          transfer.status = 'failed';
          transfer.error = `HTTP ${res.statusCode}`;
          transfer.retryAvailable = true;
          transfer.updatedAt = Date.now();
          this._emitState();
          return reject(new Error(`Download failed (HTTP ${res.statusCode})`));
        }
        if (declaredSize <= 0 && res.headers['content-length']) {
          declaredSize = Math.max(0, Number(res.headers['content-length']) || 0);
          transfer.totalBytes = declaredSize;
        }
        const hash = crypto.createHash('sha256');
        const out = fs.createWriteStream(partPath, { highWaterMark: 4 * 1024 * 1024 });
        let failed = false;
        const fail = (err) => {
          if (failed) return;
          failed = true;
          this.activeControls.delete(transferId);
          out.destroy();
          fs.unlink(partPath, () => {});
          transfer.status = cancelled ? 'cancelled' : 'failed';
          transfer.error = cancelled ? 'Cancelled' : err.message;
          transfer.retryAvailable = true;
          transfer.updatedAt = Date.now();
          this._emitState();
          reject(err);
        };
        res.on('data', (chunk) => {
          if (cancelled) return fail(new Error('Cancelled by user'));
          receivedBytes += chunk.length;
          hash.update(chunk);
          const now = Date.now();
          if (now - lastEmit >= 220) {
            const elapsed = Math.max(0.05, (now - startedAt) / 1000);
            const speedBps = Math.round(receivedBytes / elapsed);
            transfer.transferredBytes = receivedBytes;
            transfer.speedBps = speedBps;
            transfer.etaSeconds = declaredSize > receivedBytes && speedBps > 0 ? Math.max(1, Math.round((declaredSize - receivedBytes) / speedBps)) : 0;
            transfer.progress = declaredSize > 0 ? Math.min(0.99, receivedBytes / declaredSize) : 0.5;
            transfer.updatedAt = now;
            lastEmit = now;
            this._emitState();
          }
        });
        res.on('error', fail);
        out.on('error', fail);
        out.on('finish', () => {
          if (failed) return;
          this.activeControls.delete(transferId);
          fs.rename(partPath, fullPath, (renameErr) => {
            if (renameErr) return fail(renameErr);
            const sha256 = hash.digest('hex');
            const now = Date.now();
            const elapsed = Math.max(0.02, (now - startedAt) / 1000);
            transfer.transferredBytes = receivedBytes;
            transfer.totalBytes = declaredSize || receivedBytes;
            transfer.speedBps = Math.round(receivedBytes / elapsed);
            transfer.etaSeconds = 0;
            transfer.progress = 1;
            transfer.status = 'completed';
            transfer.savedPath = fullPath;
            transfer.updatedAt = now;

            const inboxItem = {
              id: crypto.randomUUID(),
              name: savedName,
              size: receivedBytes,
              mime: item.mime || guessMime(savedName),
              sha256,
              path: fullPath,
              fromName: peer.name,
              fromType: peer.type,
              receivedAt: now
            };
            this.state.inbox.unshift(inboxItem);
            this.state.history.unshift({
              id: inboxItem.id,
              direction: 'receive',
              fileName: savedName,
              size: receivedBytes,
              mime: inboxItem.mime,
              peerName: peer.name,
              peerType: peer.type,
              path: fullPath,
              sha256,
              status: 'completed',
              timestamp: now
            });
            this.state.history = this.state.history.slice(0, 120);
            this.state.inbox = this.state.inbox.slice(0, 200);
            this._saveState();
            this.emit('file-received', inboxItem);
            this._emitState();
            resolve(inboxItem);
          });
        });
        res.pipe(out);
      });
      this.activeControls.set(transferId, {
        abort: () => {
          cancelled = true;
          try { req.destroy(new Error('Cancelled by user')); } catch { /* ignore */ }
        }
      });
      req.on('socket', (sock) => {
        try { sock.setNoDelay(true); } catch { /* ignore */ }
      });
      req.on('error', (err) => {
        this.activeControls.delete(transferId);
        transfer.status = cancelled ? 'cancelled' : 'failed';
        transfer.error = cancelled ? 'Cancelled' : err.message;
        transfer.retryAvailable = true;
        transfer.updatedAt = Date.now();
        this._emitState();
        reject(err);
      });
      req.end();
    });
  }

  async sendClipboard(peerId, text) {
    const peer = this.peers.get(peerId);
    if (!peer) throw new Error('Peer is no longer reachable');
    const trusted = this.state.trustedDevices[peerId];
    const res = await this._httpRequestJson(peer.host, peer.port, 'POST', '/api/v1/clipboard', {
      from: this.getSelfInfo(false),
      text: String(text || ''),
      token: trusted?.token || undefined
    }, 8000);
    if (res.status !== 200 || !res.data.ok) {
      throw new Error(res.data?.error || 'Failed to send text');
    }
    const cleanText = String(text || '').trim().slice(0, 16000);
    if (cleanText) {
      this.state.clipboard.unshift({
        id: crypto.randomUUID(),
        direction: 'send',
        text: cleanText,
        fromName: peer.name,
        fromType: peer.type,
        isUrl: /^https?:\/\/\S+$/i.test(cleanText),
        receivedAt: Date.now()
      });
      this.state.clipboard = this.state.clipboard.slice(0, 80);
      this._saveState();
      this._emitState();
    }
    this.emit('toast', { kind: 'success', message: `Sent text to ${peer.name}` });
    return res.data;
  }

  sendFiles(peerId, filePaths, options = {}) {
    const peer = this.peers.get(peerId);
    if (!peer) return Promise.reject(new Error('Peer is no longer reachable'));
    const uniquePaths = this._expandPaths(filePaths);
    if (uniquePaths.length === 0) return Promise.reject(new Error('No files found inside selection'));

    const files = uniquePaths.map((fullPath, idx) => {
      const stat = fs.statSync(fullPath);
      return {
        id: `f${idx + 1}`,
        fullPath,
        name: sanitizeFilename(path.basename(fullPath)),
        size: stat.size,
        mime: guessMime(fullPath)
      };
    });

    const sessionId = crypto.randomUUID();
    const trusted = this.state.trustedDevices[peerId];
    const now = Date.now();
    return new Promise((resolve, reject) => {
      const batch = {
        kind: 'send',
        peer,
        files,
        sessionId,
        uploadToken: null,
        pin: options.pin || undefined,
        trustedToken: trusted?.token || undefined,
        remaining: files.length,
        results: [],
        failedReason: null,
        resolve,
        reject
      };
      for (const file of files) {
        const transferId = `out-${sessionId}-${file.id}`;
        this.transferSeqMap.set(transferId, ++this.transferSeq);
        this.transfers.set(transferId, {
          id: transferId,
          direction: 'send',
          peerName: peer.name,
          peerType: peer.type,
          fileName: file.name,
          totalBytes: file.size,
          transferredBytes: 0,
          speedBps: 0,
          etaSeconds: 0,
          progress: 0,
          status: 'queued',
          retryAvailable: true,
          updatedAt: now
        });
        this.retryMeta.set(transferId, { kind: 'send', peerId: peer.id, filePath: file.fullPath });
        this.outgoingQueue.push({ kind: 'send', transferId, batch, file });
      }
      this._emitState();
      this._drainOutgoingQueue();
    });
  }

  async _drainOutgoingQueue() {
    if (this.queueRunning) return;
    this.queueRunning = true;
    try {
      while (this.outgoingQueue.length > 0) {
        const job = this.outgoingQueue.shift();
        if (this.cancelledQueued.delete(job.transferId)) {
          await this._finishBatchSlot(job.batch);
          continue;
        }
        if (job.kind === 'send') {
          await this._executeSendJob(job);
        } else if (job.kind === 'receive') {
          await this._executeReceiveJob(job);
        }
      }
    } finally {
      this.queueRunning = false;
    }
  }

  async _executeSendJob(job) {
    const { batch, file, transferId } = job;
    const { peer, sessionId } = batch;
    const transfer = this.transfers.get(transferId);
    try {
      if (batch.failedReason) {
        if (transfer) {
          transfer.status = 'failed';
          transfer.error = batch.failedReason;
          transfer.retryAvailable = true;
          transfer.updatedAt = Date.now();
          this._emitState();
        }
        this.state.history.unshift({
          id: crypto.randomUUID(),
          direction: 'send',
          fileName: file.name,
          size: file.size,
          mime: file.mime,
          peerName: peer.name,
          peerType: peer.type,
          path: file.fullPath,
          sha256: '',
          status: 'failed',
          timestamp: Date.now()
        });
        this.state.history = this.state.history.slice(0, 120);
        this._saveState();
        this._emitState();
        return;
      }

      if (!batch.uploadToken) {
        const initRes = await this._httpRequestJson(peer.host, peer.port, 'POST', '/api/v1/send-request', {
          sessionId,
          from: this.getSelfInfo(false),
          pin: batch.pin,
          token: batch.trustedToken,
          files: batch.files.map(({ id, name, size, mime }) => ({ id, name, size, mime, sha256: '' }))
        }, 10000);
        let status = initRes.data?.status;
        let uploadToken = initRes.data?.uploadToken;
        let pairedToken = initRes.data?.pairedToken || null;
        const deadline = Date.now() + 65000;
        while (status === 'pending' && Date.now() < deadline) {
          await new Promise(r => setTimeout(r, 400));
          const poll = await this._httpRequestJson(peer.host, peer.port, 'GET', `/api/v1/session/${encodeURIComponent(sessionId)}`, undefined, 5000);
          status = poll.data?.status;
          uploadToken = poll.data?.uploadToken || uploadToken;
          pairedToken = poll.data?.pairedToken || pairedToken;
        }
        if (status !== 'accepted' || !uploadToken) {
          throw new Error(initRes.data?.reason || (status === 'pending' ? 'Request timed out' : 'Transfer declined'));
        }
        if (pairedToken) {
          this.state.trustedDevices[peer.id] = {
            id: peer.id,
            name: peer.name,
            type: peer.type,
            platform: peer.platform,
            fingerprint: peer.fingerprint || fingerprintOf(peer.id),
            token: pairedToken,
            pairedAt: Date.now()
          };
          peer.trusted = true;
          this._saveState();
        }
        batch.uploadToken = uploadToken;
      }

      if (this.cancelledQueued.delete(transferId)) {
        return;
      }

      const startedAt = Date.now();
      const activeTx = transfer || {
        id: transferId,
        direction: 'send',
        peerName: peer.name,
        peerType: peer.type,
        fileName: file.name,
        totalBytes: file.size,
        transferredBytes: 0,
        speedBps: 0,
        etaSeconds: 0,
        progress: 0,
        status: 'active',
        updatedAt: startedAt
      };
      activeTx.status = 'active';
      activeTx.updatedAt = startedAt;
      this.transfers.set(transferId, activeTx);
      this._emitState();

      const res = await this._uploadSingleFile(peer, sessionId, file, batch.uploadToken, activeTx, startedAt);
      batch.results.push(res);
      this.state.history.unshift({
        id: crypto.randomUUID(),
        direction: 'send',
        fileName: file.name,
        size: file.size,
        mime: file.mime,
        peerName: peer.name,
        peerType: peer.type,
        path: file.fullPath,
        sha256: res.sha256 || '',
        status: 'completed',
        timestamp: Date.now()
      });
      this.state.history = this.state.history.slice(0, 120);
      this._saveState();
      this._emitState();
    } catch (err) {
      if (!batch.uploadToken) {
        batch.failedReason = err.message || 'Transfer failed';
      }
      if (transfer && transfer.status !== 'cancelled') {
        transfer.status = 'failed';
        transfer.error = err.message || 'Transfer failed';
        transfer.retryAvailable = true;
        transfer.updatedAt = Date.now();
      }
      this.state.history.unshift({
        id: crypto.randomUUID(),
        direction: 'send',
        fileName: file.name,
        size: file.size,
        mime: file.mime,
        peerName: peer.name,
        peerType: peer.type,
        path: file.fullPath,
        sha256: '',
        status: transfer?.status === 'cancelled' ? 'cancelled' : 'failed',
        timestamp: Date.now()
      });
      this.state.history = this.state.history.slice(0, 120);
      this._saveState();
      this._emitState();
    } finally {
      await this._finishBatchSlot(batch);
    }
  }

  async _executeReceiveJob(job) {
    const { batch, peer, item, token, transferId } = job;
    try {
      const result = await this._downloadSingleFile(peer, item, token, transferId);
      batch.saved.push(result);
    } catch (err) {
      batch.lastError = err;
    } finally {
      await this._finishBatchSlot(batch);
    }
  }

  async _finishBatchSlot(batch) {
    batch.remaining -= 1;
    if (batch.remaining > 0) return;
    if (batch.kind === 'send') {
      if (batch.uploadToken) {
        await this._httpRequestJson(batch.peer.host, batch.peer.port, 'POST', `/api/v1/session/${encodeURIComponent(batch.sessionId)}/complete`, {}, 5000).catch(() => {});
      }
      if (batch.failedReason && batch.results.length === 0) {
        batch.reject(new Error(batch.failedReason));
        return;
      }
      if (batch.results.length === batch.files.length) {
        this.emit('toast', { kind: 'success', message: `Sent ${batch.results.length} file(s) to ${batch.peer.name}` });
      } else {
        this.emit('toast', { kind: 'error', message: `Sent ${batch.results.length}/${batch.files.length} — click Resend on stopped file(s)` });
      }
      batch.resolve(batch.results);
    } else if (batch.kind === 'receive') {
      if (batch.saved.length > 0) {
        this.emit('toast', { kind: 'success', message: `Received ${batch.saved.length} file(s) from ${batch.peer.name}` });
        batch.resolve(batch.saved);
      } else if (batch.lastError) {
        batch.reject(batch.lastError);
      } else {
        batch.resolve([]);
      }
    }
  }

  _uploadSingleFile(peer, sessionId, file, uploadToken, transfer, startedAt) {
    return new Promise((resolve, reject) => {
      let cancelled = false;
      const qs = new URLSearchParams({
        sessionId,
        fileId: file.id,
        name: file.name,
        size: String(file.size),
        mime: file.mime,
        token: uploadToken
      });
      const req = http.request({
        hostname: peer.host,
        port: peer.port,
        path: `/api/v1/upload?${qs.toString()}`,
        method: 'POST',
        agent: this.httpAgent,
        headers: {
          'Content-Type': file.mime,
          'Content-Length': file.size,
          'X-ArcDrop-Token': uploadToken
        }
      }, (res) => {
        const chunks = [];
        res.on('data', c => chunks.push(c));
        res.on('end', () => {
          this.activeControls.delete(transfer.id);
          try {
            const parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
            if (res.statusCode !== 200 || !parsed.ok) {
              transfer.status = cancelled ? 'cancelled' : 'failed';
              transfer.error = cancelled ? 'Cancelled' : (parsed.error || `HTTP ${res.statusCode}`);
              transfer.retryAvailable = true;
              transfer.updatedAt = Date.now();
              this._emitState();
              return reject(new Error(transfer.error));
            }
            const elapsed = Math.max(0.05, (Date.now() - startedAt) / 1000);
            transfer.transferredBytes = file.size;
            transfer.speedBps = Math.round(file.size / elapsed);
            transfer.etaSeconds = 0;
            transfer.progress = 1;
            transfer.status = 'completed';
            transfer.updatedAt = Date.now();
            this._emitState();
            resolve(parsed);
          } catch (err) {
            reject(err);
          }
        });
      });

      const stream = fs.createReadStream(file.fullPath, { highWaterMark: 4 * 1024 * 1024 });
      this.activeControls.set(transfer.id, {
        abort: () => {
          cancelled = true;
          try { stream.destroy(); } catch { /* ignore */ }
          try { req.destroy(new Error('Cancelled by user')); } catch { /* ignore */ }
        }
      });

      req.on('error', (err) => {
        this.activeControls.delete(transfer.id);
        transfer.status = cancelled ? 'cancelled' : 'failed';
        transfer.error = cancelled ? 'Cancelled' : err.message;
        transfer.retryAvailable = true;
        transfer.updatedAt = Date.now();
        this._emitState();
        reject(err);
      });

      let sent = 0;
      let lastEmit = 0;
      req.on('socket', (sock) => {
        try { sock.setNoDelay(true); } catch { /* ignore */ }
      });
      stream.on('data', (chunk) => {
        if (cancelled) return;
        sent += chunk.length;
        const now = Date.now();
        if (now - lastEmit >= 100) {
          const elapsed = Math.max(0.05, (now - startedAt) / 1000);
          const speedBps = Math.round(sent / elapsed);
          transfer.transferredBytes = sent;
          transfer.speedBps = speedBps;
          transfer.etaSeconds = file.size > sent && speedBps > 0 ? Math.max(1, Math.round((file.size - sent) / speedBps)) : 0;
          transfer.progress = file.size > 0 ? Math.min(0.99, sent / file.size) : 1;
          transfer.updatedAt = now;
          lastEmit = now;
          this._emitState();
        }
      });
      stream.on('error', (err) => {
        this.activeControls.delete(transfer.id);
        req.destroy(err);
        reject(err);
      });
      stream.pipe(req);
    });
  }
}

module.exports = {
  ArcDropEngine,
  PROTO,
  MULTICAST_GROUP,
  DISCOVERY_PORT,
  DEFAULT_HTTP_PORT
};
