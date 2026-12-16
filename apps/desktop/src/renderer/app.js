'use strict';

function createBridge() {
  if (window.arcdrop) return window.arcdrop;
  // Fallback HTTP/SSE bridge when running via `npm run serve`
  const post = async (action, body = {}) => {
    const res = await fetch(`/api/ui/${action}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || 'Request failed');
    return data;
  };
  let sharedEs = null;
  const getEs = () => {
    if (!sharedEs) sharedEs = new EventSource('/api/ui/events');
    return sharedEs;
  };
  return {
    isElectron: false,
    getPathForFile: (f) => f?.name || '',
    getState: async () => (await fetch('/api/ui/state')).json(),
    getQr: async (uri) => {
      const data = await (await fetch(`/api/ui/qr?uri=${encodeURIComponent(uri || '')}`)).json();
      return data.dataUrl;
    },
    discover: () => post('discover'),
    pickFiles: async () => {
      showToast('Use Electron desktop app (npm start) for native file picker.', 'info');
      return [];
    },
    pickSendFolder: async () => [],
    pickFolder: async () => null,
    sendFiles: async () => {
      throw new Error('Launch with Electron (npm start) to send local files from disk.');
    },
    cancelTransfer: (id) => post('cancel-transfer', { id }),
    cancelAllTransfers: () => post('cancel-all'),
    retryTransfer: (id) => post('retry-transfer', { id }),
    retryAllFailed: () => post('retry-all'),
    clearCompletedTransfers: () => post('clear-completed-transfers'),
    deleteHistoryItem: (id) => post('delete-history-item', { id }),
    listPeerFiles: async (peerId) => (await post('list-peer-files', { peerId })).items || [],
    receivePeerFiles: (payload) => post('receive-peer-files', payload),
    sendClipboard: (payload) => post('send-clipboard', payload),
    pair: (payload) => post('pair', payload),
    probe: (payload) => post('probe', payload),
    respondSession: (payload) => post('respond-session', payload),
    updateSettings: (patch) => post('update-settings', patch),
    removeTrusted: (deviceId) => post('remove-trusted', { deviceId }),
    clearHistory: () => post('clear-history'),
    clearClipboard: () => post('clear-clipboard'),
    deleteClipboardItem: (id) => post('delete-clipboard-item', { id }),
    openFolder: (dirPath) => post('open-folder', { dirPath }),
    revealFile: (filePath) => post('open-folder', { dirPath: filePath }),
    openFile: () => {},
    getThumb: async () => '',
    openUrl: (url) => window.open(url, '_blank', 'noopener'),
    copyText: (text) => navigator.clipboard?.writeText(text),
    winControl: () => {},
    onState: (cb) => getEs().addEventListener('state', (e) => cb(JSON.parse(e.data))),
    onToast: (cb) => getEs().addEventListener('toast', (e) => cb(JSON.parse(e.data)))
  };
}

const api = createBridge();

let state = null;
let stagedPaths = [];
let activeIncomingId = null;
let activeReceivePeerId = null;
let activeReceiveItems = [];
let receiveFilter = 'All';
let activeTextPeerId = null;
let showAllTransfers = false;
let historyFilter = 'all';
let lastPeersSig = '';
let lastTransfersStructSig = '';
let lastTransfersHeaderSig = '';
let lastClipSig = '';
let lastHistorySig = '';
const historyThumbCache = new Map();
const historyThumbPending = new Set();

function fileCategoryOf(name, mime = '') {
  const ext = String(name || '').split('.').pop().toLowerCase();
  if (/^image\//i.test(mime) || ['jpg', 'jpeg', 'png', 'webp', 'gif', 'heic', 'bmp'].includes(ext)) return 'Images';
  if (/^video\//i.test(mime) || ['mp4', 'mkv', 'mov', 'avi', 'webm', '3gp'].includes(ext)) return 'Videos';
  if (ext === 'pdf' || /^application\/pdf$/i.test(mime)) return 'PDF';
  return 'Other';
}

function localPathToFileUrl(filePath) {
  if (!filePath) return '';
  let norm = String(filePath).replace(/\\/g, '/');
  if (/^[a-zA-Z]:\//.test(norm)) norm = '/' + norm;
  return 'file://' + encodeURI(norm).replace(/#/g, '%23').replace(/\?/g, '%3F');
}

function cleanError(msg) {
  return String(msg || 'Something went wrong').replace(/^Error invoking remote method '[^']+':\s*(Error:\s*)?/i, '');
}

const $ = (id) => document.getElementById(id);

function formatBytes(bytes) {
  const n = Number(bytes || 0);
  if (n < 1024) return `${n} B`;
  const units = ['KB', 'MB', 'GB', 'TB'];
  let val = n / 1024;
  let i = 0;
  while (val >= 1024 && i < units.length - 1) { val /= 1024; i += 1; }
  return `${val.toFixed(val >= 100 ? 0 : val >= 10 ? 1 : 2)} ${units[i]}`;
}

function formatEta(remainingBytes, speedBps) {
  if (!speedBps || speedBps <= 0 || !remainingBytes || remainingBytes <= 0) return '';
  const sec = Math.max(1, Math.round(remainingBytes / speedBps));
  if (sec < 60) return `${sec}s left`;
  if (sec < 3600) return `${Math.floor(sec / 60)}m ${sec % 60}s left`;
  return `${Math.floor(sec / 3600)}h ${Math.floor((sec % 3600) / 60)}m left`;
}

function fileThumbHtml(name, mime = '', thumbUrl = '', filePath = '') {
  const ext = String(name || '').split('.').pop().toLowerCase();
  let label = 'FILE';
  let color = '#6366F1';
  if (/^image\//.test(mime) || ['jpg', 'jpeg', 'png', 'webp', 'gif', 'heic', 'bmp'].includes(ext)) { label = 'IMG'; color = '#06B6D4'; }
  else if (/^video\//.test(mime) || ['mp4', 'mkv', 'mov', 'avi', 'webm', '3gp', 'm4v'].includes(ext)) { label = 'VID'; color = '#8B5CF6'; }
  else if (/^audio\//.test(mime) || ['mp3', 'wav', 'm4a', 'flac', 'ogg'].includes(ext)) { label = 'AUD'; color = '#EC4899'; }
  else if (ext === 'pdf' || mime === 'application/pdf') { label = 'PDF'; color = '#F43F5E'; }
  else if (['doc', 'docx', 'txt', 'md'].includes(ext)) { label = 'DOC'; color = '#3B82F6'; }
  else if (['xls', 'xlsx', 'csv'].includes(ext)) { label = 'XLS'; color = '#10B981'; }
  else if (['zip', 'rar', '7z', 'tar', 'gz'].includes(ext)) { label = 'ZIP'; color = '#F59E0B'; }
  else if (ext === 'apk') { label = 'APK'; color = '#22C55E'; }
  const dataAttr = filePath ? ` data-thumb-path="${escapeHtml(filePath)}" data-thumb-label="${label}" data-thumb-color="${color}"` : '';
  if (thumbUrl) {
    const corner = label === 'VID'
      ? `<span style="position:absolute;right:2px;bottom:2px;background:rgba(0,0,0,0.72);color:#fff;font-size:7px;font-weight:800;padding:1px 3px;border-radius:4px;line-height:1">▶</span>`
      : label === 'PDF'
        ? `<span style="position:absolute;right:2px;bottom:2px;background:rgba(0,0,0,0.72);color:#FF8A9B;font-size:7px;font-weight:800;padding:1px 3px;border-radius:4px;line-height:1">PDF</span>`
        : '';
    return `<div${dataAttr} style="position:relative;width:44px;height:44px;border-radius:10px;overflow:hidden;flex-shrink:0;border:1px solid ${color}66;background:${color}22"><img src="${escapeHtml(thumbUrl)}" alt="" style="width:100%;height:100%;object-fit:cover;display:block" />${corner}</div>`;
  }
  return `<div${dataAttr} style="position:relative;width:44px;height:44px;border-radius:10px;flex-shrink:0;display:flex;align-items:center;justify-content:center;font-size:10.5px;font-weight:800;color:${color};background:${color}22;border:1px solid ${color}55;overflow:hidden">${label}</div>`;
}

function hydrateHistoryThumbs() {
  if (!api.isElectron || typeof api.getThumb !== 'function') return;
  $('historyList').querySelectorAll('[data-thumb-path]').forEach((box) => {
    const fp = box.getAttribute('data-thumb-path');
    if (!fp || historyThumbCache.has(fp) || historyThumbPending.has(fp)) return;
    historyThumbPending.add(fp);
    api.getThumb(fp).then((url) => {
      historyThumbPending.delete(fp);
      historyThumbCache.set(fp, url || '');
      if (!url) return;
      document.querySelectorAll('#historyList [data-thumb-path]').forEach((el) => {
        if (el.getAttribute('data-thumb-path') !== fp) return;
        const lbl = el.getAttribute('data-thumb-label') || 'FILE';
        const clr = el.getAttribute('data-thumb-color') || '#6366F1';
        el.style.borderColor = `${clr}66`;
        el.style.background = `${clr}22`;
        const img = document.createElement('img');
        img.src = url;
        img.alt = '';
        img.style.cssText = 'width:100%;height:100%;object-fit:cover;display:block';
        img.addEventListener('error', () => {
          el.textContent = lbl;
          el.style.display = 'flex';
          el.style.alignItems = 'center';
          el.style.justifyContent = 'center';
          el.style.color = clr;
        });
        el.textContent = '';
        el.appendChild(img);
        if (lbl === 'VID' || lbl === 'PDF') {
          const badge = document.createElement('span');
          badge.textContent = lbl === 'VID' ? '▶' : 'PDF';
          badge.style.cssText = `position:absolute;right:2px;bottom:2px;background:rgba(0,0,0,0.72);color:${lbl === 'VID' ? '#fff' : '#FF8A9B'};font-size:7px;font-weight:800;padding:1px 3px;border-radius:4px;line-height:1`;
          el.appendChild(badge);
        }
      });
    }).catch(() => {
      historyThumbPending.delete(fp);
      historyThumbCache.set(fp, '');
    });
  });
}

function escapeHtml(str) {
  return String(str || '').replace(/[&<>"']/g, (c) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[c]));
}

function deviceIconSvg(type) {
  if (type === 'tv') {
    return `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><rect x="2" y="4" width="20" height="13" rx="2"/><path d="M8 21h8M12 17v4"/></svg>`;
  }
  if (type === 'mobile') {
    return `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><rect x="6" y="2" width="12" height="20" rx="2.5"/><path d="M11 18h2"/></svg>`;
  }
  return `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><rect x="3" y="4" width="18" height="12" rx="2"/><path d="M2 20h20"/></svg>`;
}

function showToast(message, kind = 'info') {
  const stack = $('toastStack');
  const el = document.createElement('div');
  el.className = `toast ${kind}`;
  el.textContent = message;
  stack.appendChild(el);
  setTimeout(() => el.remove(), 3400);
}

function setStaged(paths) {
  const unique = Array.from(new Set(paths.filter(Boolean)));
  stagedPaths = unique;
  const strip = $('stagedStrip');
  if (unique.length === 0) {
    strip.classList.add('hidden');
    return;
  }
  strip.classList.remove('hidden');
  $('stagedCount').textContent = `${unique.length} file${unique.length === 1 ? '' : 's'} ready`;
  $('stagedPills').innerHTML = unique.slice(0, 4).map((p) => {
    const base = p.split(/[\\/]/).pop();
    return `<span class="file-pill">${escapeHtml(base)}</span>`;
  }).join('') + (unique.length > 4 ? `<span class="file-pill">+${unique.length - 4} more</span>` : '');
}

async function openPairModal() {
  $('pairModal').classList.remove('hidden');
  $('pairMsg').textContent = '';
  if (!state?.self) return;
  $('modalPin').textContent = state.self.pin;
  $('modalAddr').textContent = `${state.self.host}:${state.self.port}`;
  try {
    const qrData = await api.getQr(state.self.pairUri);
    if (qrData) {
      $('qrContainer').innerHTML = `<img src="${qrData}" alt="ArcDrop Pairing QR" />`;
    } else {
      $('qrContainer').innerHTML = `<span class="qr-fallback">Use IP & PIN:<br>${escapeHtml(state.self.host)}:${state.self.port}<br>PIN ${escapeHtml(state.self.pin)}</span>`;
    }
  } catch {
    $('qrContainer').innerHTML = `<span class="qr-fallback">PIN ${escapeHtml(state.self.pin)}</span>`;
  }
}

function applyTheme(theme) {
  const valid = ['dark', 'light', 'amoled'].includes(theme) ? theme : 'dark';
  document.documentElement.setAttribute('data-theme', valid);
  try { localStorage.setItem('arcdrop-theme', valid); } catch { /* ignore */ }
  document.querySelectorAll('[data-theme-choice]').forEach((b) => {
    b.classList.toggle('active', b.getAttribute('data-theme-choice') === valid);
  });
}

try {
  applyTheme(localStorage.getItem('arcdrop-theme') || 'dark');
} catch {
  applyTheme('dark');
}

function render(snapshot) {
  state = snapshot;
  const { self, peers, trustedDevices, pendingRequests, transfers, history, inbox, clipboard } = snapshot;
  if (self.theme) applyTheme(self.theme);

  // Titlebar + sidebar self card
  $('statusText').textContent = self.accepting ? `${self.host}:${self.port}` : 'Receiving paused';
  $('selfName').textContent = self.name;
  $('selfAddr').textContent = `${self.host}:${self.port}`;
  $('selfPin').textContent = self.pin;
  $('peerCountBadge').textContent = String(peers.length);

  // Settings sync (avoid stomping while typing)
  if (document.activeElement !== $('setDeviceName')) {
    $('setDeviceName').value = self.name;
  }
  $('setAccepting').checked = Boolean(self.accepting);
  $('setAutoAccept').checked = Boolean(self.autoAccept);
  $('setDownloadDir').value = self.downloadDir || '';
  $('settingsPin').textContent = self.pin;

  // Nearby Peers (only rebuild DOM when peers or staged count actually change — zero flicker!)
  const grid = $('peersGrid');
  const peersSig = `${stagedPaths.length}|` + peers.map((p) => `${p.id}:${p.name}:${p.type}:${p.host}:${p.port}:${p.trusted}`).join(',');
  if (peersSig !== lastPeersSig) {
    lastPeersSig = peersSig;
    if (peers.length === 0) {
      grid.innerHTML = `
        <div class="empty-state">
          <h4>Looking for nearby ArcDrop devices…</h4>
          <p>Open <strong>ArcDrop Mobile</strong> or <strong>ArcDrop TV</strong> on the same Wi-Fi network, or pair directly using the QR code or IP address.</p>
          <button class="btn-secondary" id="emptyPairBtn">Show QR / Pair Manually</button>
        </div>`;
      const btn = document.getElementById('emptyPairBtn');
      if (btn) btn.addEventListener('click', openPairModal);
    } else {
      grid.innerHTML = peers.map((p) => `
        <div class="peer-card" data-peer-id="${escapeHtml(p.id)}">
          <div class="peer-top">
            <div class="peer-avatar ${escapeHtml(p.type)}">${deviceIconSvg(p.type)}</div>
            <div style="min-width:0">
              <div class="peer-name">${escapeHtml(p.name)}</div>
              <div class="peer-meta">
                <span>${escapeHtml(p.type.toUpperCase())}</span>
                ${p.trusted ? '<span class="trust-pill">Trusted</span>' : ''}
              </div>
            </div>
          </div>
          <div class="peer-meta" style="font-size:11.5px">${escapeHtml(p.host)}:${p.port} • ${escapeHtml(p.fingerprint || '')}</div>
          <div class="peer-actions" style="flex-wrap:wrap">
            <button class="btn-primary" data-send-peer="${escapeHtml(p.id)}">${stagedPaths.length ? `Send ${stagedPaths.length} item${stagedPaths.length === 1 ? '' : 's'}` : 'Send Files'}</button>
            <button class="btn-ghost" data-text-peer="${escapeHtml(p.id)}">Text</button>
            ${p.type === 'tv' ? `<button class="btn-secondary" data-receive-peer="${escapeHtml(p.id)}">Receive</button>` : ''}
          </div>
        </div>
      `).join('');

      grid.querySelectorAll('[data-send-peer]').forEach((btn) => {
        btn.addEventListener('click', async () => {
          const peerId = btn.getAttribute('data-send-peer');
          let files = stagedPaths;
          if (files.length === 0) {
            files = await api.pickFiles();
          }
          if (!files || files.length === 0) return;
          try {
            await api.sendFiles({ peerId, filePaths: files });
            setStaged([]);
          } catch (err) {
            showToast(cleanError(err.message), 'error');
          }
        });
      });

      grid.querySelectorAll('[data-text-peer]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const peerId = btn.getAttribute('data-text-peer');
          const peer = peers.find((p) => p.id === peerId);
          if (!peer) return;
          activeTextPeerId = peer.id;
          $('textModalTitle').textContent = `Send Text to ${peer.name}`;
          $('quickTextInput').value = '';
          $('textModal').classList.remove('hidden');
          $('quickTextInput').focus();
        });
      });

      grid.querySelectorAll('[data-receive-peer]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const peerId = btn.getAttribute('data-receive-peer');
          const peer = peers.find((p) => p.id === peerId);
          if (peer) openReceiveModal(peer);
        });
      });

      grid.querySelectorAll('.peer-card').forEach((card) => {
        card.addEventListener('dragover', (e) => {
          e.preventDefault();
          card.classList.add('drag-over');
        });
        card.addEventListener('dragleave', () => card.classList.remove('drag-over'));
        card.addEventListener('drop', async (e) => {
          e.preventDefault();
          e.stopPropagation();
          card.classList.remove('drag-over');
          const peerId = card.getAttribute('data-peer-id');
          const dropped = Array.from(e.dataTransfer.files || []).map((f) => api.getPathForFile(f)).filter(Boolean);
          if (dropped.length === 0) return;
          try {
            await api.sendFiles({ peerId, filePaths: dropped });
          } catch (err) {
            showToast(err.message, 'error');
          }
        });
      });
    }

    // Clipboard target dropdown (kept in sync only when peers change)
    const targetSel = $('clipTarget');
    const prevTarget = targetSel.value;
    if (peers.length === 0) {
      targetSel.innerHTML = `<option value="">No nearby devices</option>`;
    } else {
      targetSel.innerHTML = peers.map((p) => `<option value="${escapeHtml(p.id)}">${escapeHtml(p.name)} (${escapeHtml(p.type)})</option>`).join('');
      if (peers.some((p) => p.id === prevTarget)) targetSel.value = prevTarget;
    }
  }

  // Transfers with in-place DOM updates — zero flicker even during multi-file high-speed transfers!
  const panel = $('transfersPanel');
  if (transfers.length === 0) {
    panel.classList.add('hidden');
    lastTransfersStructSig = '';
    lastTransfersHeaderSig = '';
  } else {
    panel.classList.remove('hidden');
    const activeCount = transfers.filter((t) => t.status === 'active').length;
    const queuedCount = transfers.filter((t) => t.status === 'queued').length;
    const failedCount = transfers.filter((t) => (t.status === 'failed' || t.status === 'cancelled') && t.retryAvailable).length;
    const doneCount = transfers.filter((t) => t.status === 'completed').length;
    const nextHeading = queuedCount > 0
      ? `Transfers & Speed (${transfers.length}) • ${queuedCount} queued`
      : `Transfers & Speed (${transfers.length})`;
    if ($('transfersHeading').textContent !== nextHeading) {
      $('transfersHeading').textContent = nextHeading;
    }
    const headerSig = `${transfers.length}|${showAllTransfers}|${activeCount > 0 || queuedCount > 0}|${failedCount}|${doneCount > 0}`;
    if (headerSig !== lastTransfersHeaderSig) {
      lastTransfersHeaderSig = headerSig;
      const headerBtns = [];
      if (transfers.length > 5) headerBtns.push(`<button class="btn-secondary" id="btnViewAllHeaderTx" style="color:var(--cyan)">${showAllTransfers ? 'Show Less' : `View All (${transfers.length})`}</button>`);
      if (activeCount > 0 || queuedCount > 0) headerBtns.push(`<button class="btn-ghost" id="btnCancelAllTx" style="color:var(--danger)">Cancel All</button>`);
      if (failedCount > 0) headerBtns.push(`<button class="btn-secondary" id="btnRetryAllTx">Resend All (${failedCount})</button>`);
      if (doneCount > 0) headerBtns.push(`<button class="btn-ghost" id="btnClearDoneTx">Clear Done</button>`);
      $('transfersHeaderActions').innerHTML = headerBtns.join('');
      document.getElementById('btnViewAllHeaderTx')?.addEventListener('click', () => { showAllTransfers = !showAllTransfers; lastTransfersStructSig = ''; render(state); });
      document.getElementById('btnCancelAllTx')?.addEventListener('click', () => api.cancelAllTransfers());
      document.getElementById('btnRetryAllTx')?.addEventListener('click', () => api.retryAllFailed().catch((e) => showToast(cleanError(e.message), 'error')));
      document.getElementById('btnClearDoneTx')?.addEventListener('click', () => api.clearCompletedTransfers());
    }

    const visible = showAllTransfers ? transfers : transfers.slice(0, 5);
    const structSig = `${showAllTransfers}|${transfers.length > 5}|` + visible.map((t) => `${t.id}:${t.status}:${Boolean(t.retryAvailable)}`).join(',');
    if (structSig !== lastTransfersStructSig) {
      lastTransfersStructSig = structSig;
      const rowsHtml = visible.map((t) => {
        const pct = Math.round((t.progress || 0) * 100);
        const speedText = t.speedBps ? `${formatBytes(t.speedBps)}/s` : 'Starting…';
        const remaining = Math.max(0, (t.totalBytes || 0) - (t.transferredBytes || 0));
        const eta = t.status === 'active' ? formatEta(remaining, t.speedBps) : '';
        const cls = t.status === 'completed' ? 'done' : (t.status === 'failed' || t.status === 'cancelled') ? 'failed' : '';
        const label = t.direction === 'send' ? `To ${t.peerName}` : `From ${t.peerName}`;
        const bytesText = t.totalBytes > 0 ? `${formatBytes(t.transferredBytes || 0)} / ${formatBytes(t.totalBytes)}` : formatBytes(t.transferredBytes || 0);
        const badgeText = t.status === 'completed' ? `Done • ${speedText}` : t.status === 'queued' ? 'Queued' : t.status === 'cancelled' ? 'Cancelled' : t.status === 'failed' ? 'Failed' : speedText;
        const actionBtn = (t.status === 'active' || t.status === 'queued')
          ? `<button class="btn-ghost" style="padding:4px 10px;font-size:11.5px;color:var(--danger)" data-cancel-tx="${escapeHtml(t.id)}">Cancel</button>`
          : ((t.status === 'failed' || t.status === 'cancelled') && t.retryAvailable
            ? `<button class="btn-secondary" style="padding:4px 10px;font-size:11.5px;color:var(--cyan)" data-retry-tx="${escapeHtml(t.id)}">${t.direction === 'send' ? 'Resend' : 'Retry'}</button>`
            : '');
        return `
          <div class="transfer-row" data-tx-id="${escapeHtml(t.id)}">
            <div class="transfer-head">
              <span class="transfer-name">${escapeHtml(t.fileName)}</span>
              <div style="display:flex;align-items:center;gap:8px">
                <span class="speed-pill ${cls}" data-tx-badge>${escapeHtml(badgeText)}</span>
                ${actionBtn}
              </div>
            </div>
            <div class="progress-track"><div class="progress-fill ${cls}" data-tx-bar style="width:${pct}%"></div></div>
            <div class="transfer-foot">
              <span class="transfer-meta" data-tx-bytes>${escapeHtml(label)} • ${bytesText}</span>
              <span class="transfer-meta" data-tx-pct>${pct}%${eta ? ` • ${eta}` : ''}</span>
            </div>
          </div>
        `;
      }).join('');
      const toggleBtn = transfers.length > 5
        ? `<button class="btn-ghost full-width" id="btnToggleAllTx" style="margin-top:6px">${showAllTransfers ? 'Show fewer' : `Show all ${transfers.length} files`}</button>`
        : '';
      $('transfersList').innerHTML = rowsHtml + toggleBtn;
      $('transfersList').querySelectorAll('[data-cancel-tx]').forEach((b) => b.addEventListener('click', () => api.cancelTransfer(b.getAttribute('data-cancel-tx'))));
      $('transfersList').querySelectorAll('[data-retry-tx]').forEach((b) => b.addEventListener('click', () => api.retryTransfer(b.getAttribute('data-retry-tx')).catch((e) => showToast(cleanError(e.message), 'error'))));
      document.getElementById('btnToggleAllTx')?.addEventListener('click', () => { showAllTransfers = !showAllTransfers; lastTransfersStructSig = ''; render(state); });
    } else {
      // Smooth in-place progress update without touching DOM structure or re-triggering animations
      for (const t of visible) {
        const row = $('transfersList').querySelector(`[data-tx-id="${CSS.escape(t.id)}"]`);
        if (!row) continue;
        const pct = Math.round((t.progress || 0) * 100);
        const speedText = t.speedBps ? `${formatBytes(t.speedBps)}/s` : 'Starting…';
        const remaining = Math.max(0, (t.totalBytes || 0) - (t.transferredBytes || 0));
        const eta = t.status === 'active' ? formatEta(remaining, t.speedBps) : '';
        const label = t.direction === 'send' ? `To ${t.peerName}` : `From ${t.peerName}`;
        const bytesText = t.totalBytes > 0 ? `${formatBytes(t.transferredBytes || 0)} / ${formatBytes(t.totalBytes)}` : formatBytes(t.transferredBytes || 0);
        const badgeText = t.status === 'completed' ? `Done • ${speedText}` : t.status === 'queued' ? 'Queued' : t.status === 'cancelled' ? 'Cancelled' : t.status === 'failed' ? 'Failed' : speedText;
        const bar = row.querySelector('[data-tx-bar]');
        if (bar) bar.style.width = `${pct}%`;
        const badge = row.querySelector('[data-tx-badge]');
        if (badge && badge.textContent !== badgeText) badge.textContent = badgeText;
        const bytesEl = row.querySelector('[data-tx-bytes]');
        const nextBytes = `${label} • ${bytesText}`;
        if (bytesEl && bytesEl.textContent !== nextBytes) bytesEl.textContent = nextBytes;
        const pctEl = row.querySelector('[data-tx-pct]');
        const nextPct = `${pct}%${eta ? ` • ${eta}` : ''}`;
        if (pctEl && pctEl.textContent !== nextPct) pctEl.textContent = nextPct;
      }
    }
  }

  // Clipboard feed (only rebuild when clipboard actually changed)
  const clipSig = clipboard.map((c) => `${c.id}:${c.direction || 'receive'}`).join(',');
  if (clipSig !== lastClipSig) {
    lastClipSig = clipSig;
    $('clipboardList').innerHTML = clipboard.length === 0
      ? `<div class="empty-state"><h4>No snippets yet</h4><p>Sent and received text or links appear here with different colors.</p></div>`
      : clipboard.map((c) => {
        const isSent = c.direction === 'send';
        const dirBadge = isSent
          ? `<span class="dir-badge clip-sent">SENT</span>`
          : `<span class="dir-badge clip-recv">RECV</span>`;
        const rowCls = isSent ? 'list-row clip-row-sent' : 'list-row clip-row-recv';
        const metaLabel = isSent ? `To ${escapeHtml(c.fromName || 'Device')}` : `From ${escapeHtml(c.fromName || 'Device')}`;
        return `
        <div class="${rowCls}">
          ${dirBadge}
          <div class="list-main">
            <div class="list-title" style="white-space:pre-wrap;word-break:break-word">${escapeHtml(c.text)}</div>
            <div class="list-sub">${metaLabel} • ${new Date(c.receivedAt).toLocaleTimeString()}</div>
          </div>
          <div class="list-actions">
            ${c.isUrl ? `<button class="btn-secondary" data-open-url="${escapeHtml(c.text)}">Open</button>` : ''}
            <button class="btn-secondary" data-copy="${escapeHtml(c.text)}">Copy</button>
            <button class="btn-ghost" style="color:var(--danger)" data-del-clip="${escapeHtml(c.id)}" title="Delete">×</button>
          </div>
        </div>
      `;
      }).join('');

    $('clipboardList').querySelectorAll('[data-copy]').forEach((b) => {
      b.addEventListener('click', () => { api.copyText(b.getAttribute('data-copy')); showToast('Copied to clipboard', 'success'); });
    });
    $('clipboardList').querySelectorAll('[data-open-url]').forEach((b) => {
      b.addEventListener('click', () => api.openUrl(b.getAttribute('data-open-url')));
    });
    $('clipboardList').querySelectorAll('[data-del-clip]').forEach((b) => {
      b.addEventListener('click', () => api.deleteClipboardItem(b.getAttribute('data-del-clip')));
    });
  }

  // History with thumbnails (only rebuild when history or filter actually changed — zero flicker!)
  const filteredHistory = history.filter((h) => historyFilter === 'all' ? true : h.direction === historyFilter);
  const histSig = `${historyFilter}|` + filteredHistory.map((h) => `${h.id}:${h.status}`).join(',');
  if (histSig !== lastHistorySig) {
    lastHistorySig = histSig;
    $('historyList').innerHTML = filteredHistory.length === 0
      ? `<div class="empty-state"><h4>No transfers recorded</h4><p>Sent, received, and stopped files appear here with Open and Folder buttons.</p></div>`
      : filteredHistory.map((h) => {
        const cat = fileCategoryOf(h.fileName, h.mime || '');
        const wantsThumb = api.isElectron && h.path && (cat === 'Images' || cat === 'Videos' || cat === 'PDF');
        const cached = wantsThumb && historyThumbCache.has(h.path) ? historyThumbCache.get(h.path) : '';
        const initialUrl = cached || (wantsThumb && cat === 'Images' && !historyThumbCache.has(h.path) ? localPathToFileUrl(h.path) : '');
        return `
        <div class="list-row">
          ${fileThumbHtml(h.fileName, h.mime || '', initialUrl, wantsThumb ? h.path : '')}
          <span class="dir-badge ${h.direction === 'send' ? 'out' : 'in'}">${h.direction === 'send' ? 'SENT' : 'RECV'}</span>
          <div class="list-main">
            <div class="list-title">${escapeHtml(h.fileName)}</div>
            <div class="list-sub">${formatBytes(h.size)} • ${h.direction === 'send' ? 'To' : 'From'} ${escapeHtml(h.peerName)} • ${escapeHtml((h.status || 'completed').toUpperCase())} • ${new Date(h.timestamp).toLocaleString()}</div>
          </div>
          <div class="list-actions">
            ${h.path ? `<button class="btn-secondary" data-open-file="${escapeHtml(h.path)}">Open</button><button class="btn-ghost" data-reveal-file="${escapeHtml(h.path)}">Folder</button>` : ''}
            <button class="btn-ghost" style="color:var(--danger)" data-del-hist="${escapeHtml(h.id)}">×</button>
          </div>
        </div>
      `;
      }).join('');
    $('historyList').querySelectorAll('[data-open-file]').forEach((b) => b.addEventListener('click', () => api.openFile(b.getAttribute('data-open-file'))));
    $('historyList').querySelectorAll('[data-reveal-file]').forEach((b) => b.addEventListener('click', () => api.revealFile(b.getAttribute('data-reveal-file'))));
    $('historyList').querySelectorAll('[data-del-hist]').forEach((b) => b.addEventListener('click', () => api.deleteHistoryItem(b.getAttribute('data-del-hist'))));
    $('historyList').querySelectorAll('img').forEach((img) => {
      img.addEventListener('error', () => {
        const box = img.parentElement;
        if (!box) return;
        const lbl = box.getAttribute('data-thumb-label') || 'IMG';
        const clr = box.getAttribute('data-thumb-color') || '#06B6D4';
        box.style.display = 'flex';
        box.style.alignItems = 'center';
        box.style.justifyContent = 'center';
        box.style.fontSize = '10.5px';
        box.style.fontWeight = '800';
        box.style.color = clr;
        box.textContent = lbl;
      });
    });
    hydrateHistoryThumbs();
  }

  // Pending incoming prompt
  if (pendingRequests.length > 0) {
    const req = pendingRequests[0];
    if (activeIncomingId !== req.sessionId) {
      activeIncomingId = req.sessionId;
      $('incomingFrom').textContent = `${req.from.name} (${req.from.type}) wants to send ${req.files.length} file(s) • ${formatBytes(req.totalBytes)}`;
      $('incomingFiles').innerHTML = req.files.map((f) => `
        <div class="incoming-file-row" style="align-items:center;gap:10px">
          ${fileThumbHtml(f.name, f.mime || '')}
          <span style="flex:1;min-width:0;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;font-weight:600">${escapeHtml(f.name)}</span>
          <span style="color:var(--text-muted);flex-shrink:0">${formatBytes(f.size)}</span>
        </div>
      `).join('');
      $('incomingTrust').checked = true;
      $('incomingModal').classList.remove('hidden');
    }
  } else {
    activeIncomingId = null;
    $('incomingModal').classList.add('hidden');
  }
}

// Navigation
document.querySelectorAll('.nav-item').forEach((btn) => {
  btn.addEventListener('click', () => {
    document.querySelectorAll('.nav-item').forEach((b) => b.classList.remove('active'));
    document.querySelectorAll('.view').forEach((v) => v.classList.remove('active'));
    btn.classList.add('active');
    $(`view-${btn.getAttribute('data-view')}`).classList.add('active');
  });
});

// Window controls
if (!api.isElectron) {
  $('winControls').classList.add('hidden');
} else {
  document.querySelectorAll('[data-win]').forEach((b) => {
    b.addEventListener('click', () => api.winControl(b.getAttribute('data-win')));
  });
}

// Actions
$('btnShowQrTop').addEventListener('click', openPairModal);
$('btnPinQuick').addEventListener('click', openPairModal);
$('btnManualPair').addEventListener('click', openPairModal);
$('btnClosePairModal').addEventListener('click', () => $('pairModal').classList.add('hidden'));
$('btnRefreshRadar').addEventListener('click', () => { api.discover(); showToast('Scanning local Wi-Fi…', 'info'); });
$('btnPickFiles').addEventListener('click', async () => setStaged([...stagedPaths, ...(await api.pickFiles())]));
$('btnPickFolderSend').addEventListener('click', async () => setStaged([...stagedPaths, ...(await api.pickSendFolder())]));
$('btnClearStaged').addEventListener('click', () => setStaged([]));

$('btnCloseTextModal').addEventListener('click', () => $('textModal').classList.add('hidden'));
$('btnCancelTextModal').addEventListener('click', () => $('textModal').classList.add('hidden'));
$('btnConfirmQuickText').addEventListener('click', async () => {
  const text = $('quickTextInput').value.trim();
  if (!text || !activeTextPeerId) return showToast('Enter text or link first', 'error');
  try {
    await api.sendClipboard({ peerId: activeTextPeerId, text });
    $('textModal').classList.add('hidden');
  } catch (err) {
    showToast(cleanError(err.message), 'error');
  }
});

document.querySelectorAll('[data-hfilter]').forEach((btn) => {
  btn.addEventListener('click', () => {
    historyFilter = btn.getAttribute('data-hfilter');
    document.querySelectorAll('[data-hfilter]').forEach((b) => {
      b.className = b === btn ? 'btn-secondary' : 'btn-ghost';
    });
    if (state) render(state);
  });
});
function renderReceiveModalList() {
  const peer = state?.peers?.find((p) => p.id === activeReceivePeerId);
  if (!peer) return;
  const counts = { All: activeReceiveItems.length, Images: 0, Videos: 0, PDF: 0, Other: 0 };
  for (const it of activeReceiveItems) counts[fileCategoryOf(it.name, it.mime || '')] += 1;
  document.querySelectorAll('[data-rfilter]').forEach((btn) => {
    const cat = btn.getAttribute('data-rfilter');
    btn.className = cat === receiveFilter ? 'btn-secondary' : 'btn-ghost';
    btn.textContent = `${cat} (${counts[cat] || 0})`;
  });
  const filtered = receiveFilter === 'All'
    ? activeReceiveItems
    : activeReceiveItems.filter((it) => fileCategoryOf(it.name, it.mime || '') === receiveFilter);
  if (filtered.length === 0) {
    $('btnReceiveAll').classList.add('hidden');
    $('receiveFilesList').innerHTML = `<div class="setting-desc">No ${escapeHtml(receiveFilter)} files found on ${escapeHtml(peer.name)}.</div>`;
    return;
  }
  $('btnReceiveAll').classList.remove('hidden');
  $('btnReceiveAll').textContent = receiveFilter === 'All' ? `Receive All (${filtered.length})` : `Receive ${receiveFilter} (${filtered.length})`;
  $('receiveFilesList').innerHTML = filtered.map((f) => {
    const origIdx = activeReceiveItems.indexOf(f);
    return `
      <div class="incoming-file-row" style="align-items:center;gap:10px">
        ${fileThumbHtml(f.name, f.mime || '', f.thumbUrl || '')}
        <div style="min-width:0;flex:1">
          <div style="font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${escapeHtml(f.name)}</div>
          <div style="color:var(--text-muted);font-size:11.5px">${formatBytes(f.size)}</div>
        </div>
        <button class="btn-primary" style="padding:6px 12px;font-size:12px" data-pull-idx="${origIdx}">Get</button>
      </div>
    `;
  }).join('');
  $('receiveFilesList').querySelectorAll('[data-pull-idx]').forEach((b) => {
    b.addEventListener('click', async () => {
      const item = activeReceiveItems[Number(b.getAttribute('data-pull-idx'))];
      if (!item) return;
      $('receiveModal').classList.add('hidden');
      try {
        await api.receivePeerFiles({ peerId: peer.id, items: [item] });
      } catch (err) {
        showToast(err.message, 'error');
      }
    });
  });
}

document.querySelectorAll('[data-rfilter]').forEach((btn) => {
  btn.addEventListener('click', () => {
    receiveFilter = btn.getAttribute('data-rfilter');
    renderReceiveModalList();
  });
});

async function openReceiveModal(peer) {
  activeReceivePeerId = peer.id;
  activeReceiveItems = [];
  receiveFilter = 'All';
  $('receiveModalTitle').textContent = `Receive from ${peer.name}`;
  $('receiveFilesList').innerHTML = `<div class="setting-desc">Loading files from ${escapeHtml(peer.name)}…</div>`;
  $('btnReceiveAll').classList.add('hidden');
  $('receiveModal').classList.remove('hidden');
  try {
    const items = await api.listPeerFiles(peer.id);
    activeReceiveItems = items;
    if (items.length === 0) {
      $('receiveFilesList').innerHTML = `<div class="setting-desc">No files ready on ${escapeHtml(peer.name)} yet. Open ArcDrop TV → History → Add Files.</div>`;
      return;
    }
    renderReceiveModalList();
  } catch (err) {
    $('receiveFilesList').innerHTML = `<div class="form-msg err">${escapeHtml(err.message)}</div>`;
  }
}

$('btnCloseReceiveModal').addEventListener('click', () => $('receiveModal').classList.add('hidden'));
$('btnCancelReceive').addEventListener('click', () => $('receiveModal').classList.add('hidden'));
$('btnRefreshTvFiles').addEventListener('click', () => {
  const peer = state?.peers?.find((p) => p.id === activeReceivePeerId);
  if (peer) openReceiveModal(peer);
});
$('btnReceiveAll').addEventListener('click', async () => {
  if (!activeReceivePeerId || activeReceiveItems.length === 0) return;
  const pid = activeReceivePeerId;
  const list = receiveFilter === 'All'
    ? activeReceiveItems
    : activeReceiveItems.filter((it) => fileCategoryOf(it.name, it.mime || '') === receiveFilter);
  if (list.length === 0) return;
  $('receiveModal').classList.add('hidden');
  try {
    await api.receivePeerFiles({ peerId: pid, items: list });
  } catch (err) {
    showToast(err.message, 'error');
  }
});

$('btnOpenFolderSide').addEventListener('click', () => api.openFolder());
$('btnOpenHistoryFolder').addEventListener('click', () => api.openFolder());
$('btnClearHistory').addEventListener('click', () => api.clearHistory());
$('btnClearClipboard').addEventListener('click', () => api.clearClipboard());

// Drop zone
const dz = $('dropZone');
dz.addEventListener('dragover', (e) => { e.preventDefault(); dz.classList.add('drag-over'); });
dz.addEventListener('dragleave', () => dz.classList.remove('drag-over'));
dz.addEventListener('drop', (e) => {
  e.preventDefault();
  dz.classList.remove('drag-over');
  const paths = Array.from(e.dataTransfer.files || []).map((f) => api.getPathForFile(f)).filter(Boolean);
  if (paths.length) setStaged([...stagedPaths, ...paths]);
});

// Clipboard send
$('btnSendClip').addEventListener('click', async () => {
  const text = $('clipInput').value.trim();
  const peerId = $('clipTarget').value;
  if (!text) return showToast('Enter text or a link first', 'error');
  if (!peerId) return showToast('Select a nearby device first', 'error');
  try {
    await api.sendClipboard({ peerId, text });
    $('clipInput').value = '';
  } catch (err) {
    showToast(err.message, 'error');
  }
});

// Settings
$('btnSaveName').addEventListener('click', async () => {
  await api.updateSettings({ name: $('setDeviceName').value });
  showToast('Device name updated', 'success');
});
$('setAccepting').addEventListener('change', (e) => api.updateSettings({ accepting: e.target.checked }));
$('setAutoAccept').addEventListener('change', (e) => api.updateSettings({ autoAccept: e.target.checked }));
$('btnChangeFolder').addEventListener('click', async () => {
  const dir = await api.pickFolder();
  if (dir) {
    await api.updateSettings({ downloadDir: dir });
    showToast('Download folder set (saves inside ArcDrop subfolder)', 'success');
  }
});

// Theme selector & quick cycle
document.querySelectorAll('[data-theme-choice]').forEach((btn) => {
  btn.addEventListener('click', async () => {
    const mode = btn.getAttribute('data-theme-choice');
    applyTheme(mode);
    await api.updateSettings({ theme: mode });
  });
});
$('btnCycleTheme').addEventListener('click', async () => {
  const order = ['dark', 'light', 'amoled'];
  const cur = document.documentElement.getAttribute('data-theme') || 'dark';
  const next = order[(order.indexOf(cur) + 1) % order.length];
  applyTheme(next);
  await api.updateSettings({ theme: next });
  showToast(`Theme: ${next.toUpperCase()}`, 'info');
});

// Manual pair form
$('btnSubmitPair').addEventListener('click', async () => {
  const host = $('pairHost').value.trim();
  const port = Number($('pairPort').value.trim() || 45820);
  const pin = $('pairPin').value.trim();
  const msg = $('pairMsg');
  msg.className = 'form-msg';
  if (!host || !pin) {
    msg.className = 'form-msg err';
    msg.textContent = 'Enter IP address and 4-digit PIN.';
    return;
  }
  msg.textContent = 'Pairing…';
  try {
    const dev = await api.pair({ host, port, pin });
    msg.textContent = `Paired with ${dev.name}!`;
    setTimeout(() => $('pairModal').classList.add('hidden'), 650);
  } catch (err) {
    msg.className = 'form-msg err';
    msg.textContent = err.message;
  }
});

// Incoming accept / decline
$('btnAcceptIncoming').addEventListener('click', async () => {
  if (!activeIncomingId) return;
  await api.respondSession({ sessionId: activeIncomingId, accept: true, trust: $('incomingTrust').checked });
  $('incomingModal').classList.add('hidden');
});
$('btnDeclineIncoming').addEventListener('click', async () => {
  if (!activeIncomingId) return;
  await api.respondSession({ sessionId: activeIncomingId, accept: false, trust: false });
  $('incomingModal').classList.add('hidden');
});

api.onState(render);
api.onToast((t) => showToast(t.message, t.kind));
api.getState().then(render);
