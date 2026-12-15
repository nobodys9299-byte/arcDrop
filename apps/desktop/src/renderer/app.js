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
    pickFolder: async () => null,
    sendFiles: async () => {
      throw new Error('Launch with Electron (npm start) to send local files from disk.');
    },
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
    openFolder: (dirPath) => post('open-folder', { dirPath }),
    revealFile: (filePath) => post('open-folder', { dirPath: filePath }),
    openFile: () => {},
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

  // Nearby Peers
  const grid = $('peersGrid');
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
        <div class="peer-actions">
          <button class="btn-primary" data-send-peer="${escapeHtml(p.id)}">${stagedPaths.length ? `Send ${stagedPaths.length} File${stagedPaths.length === 1 ? '' : 's'}` : 'Send Files'}</button>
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
          showToast(err.message, 'error');
        }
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

  // Transfers with live speed pill, ETA & progress bar
  const panel = $('transfersPanel');
  if (transfers.length === 0) {
    panel.classList.add('hidden');
  } else {
    panel.classList.remove('hidden');
    $('transfersList').innerHTML = transfers.slice(0, 6).map((t) => {
      const pct = Math.round((t.progress || 0) * 100);
      const speedText = t.speedBps ? `${formatBytes(t.speedBps)}/s` : 'Calculating…';
      const remaining = Math.max(0, (t.totalBytes || 0) - (t.transferredBytes || 0));
      const eta = t.status === 'active' ? formatEta(remaining, t.speedBps) : '';
      const cls = t.status === 'completed' ? 'done' : t.status === 'failed' ? 'failed' : '';
      const label = t.direction === 'send' ? `To ${t.peerName}` : `From ${t.peerName}`;
      const bytesText = t.totalBytes > 0 ? `${formatBytes(t.transferredBytes || 0)} / ${formatBytes(t.totalBytes)}` : formatBytes(t.transferredBytes || 0);
      const badgeText = t.status === 'completed' ? `Done • ${speedText}` : t.status === 'failed' ? 'Failed' : speedText;
      return `
        <div class="transfer-row">
          <div class="transfer-head">
            <span class="transfer-name">${escapeHtml(t.fileName)}</span>
            <span class="speed-pill ${cls}">${escapeHtml(badgeText)}</span>
          </div>
          <div class="progress-track"><div class="progress-fill ${cls}" style="width:${pct}%"></div></div>
          <div class="transfer-foot">
            <span class="transfer-meta">${escapeHtml(label)} • ${bytesText}</span>
            <span class="transfer-meta">${pct}%${eta ? ` • ${eta}` : ''}</span>
          </div>
        </div>
      `;
    }).join('');
  }

  // Clipboard target dropdown + feed
  const targetSel = $('clipTarget');
  const prevTarget = targetSel.value;
  if (peers.length === 0) {
    targetSel.innerHTML = `<option value="">No nearby devices</option>`;
  } else {
    targetSel.innerHTML = peers.map((p) => `<option value="${escapeHtml(p.id)}">${escapeHtml(p.name)} (${escapeHtml(p.type)})</option>`).join('');
    if (peers.some((p) => p.id === prevTarget)) targetSel.value = prevTarget;
  }

  $('clipboardList').innerHTML = clipboard.length === 0
    ? `<div class="empty-state"><h4>No snippets yet</h4><p>Text or links beamed between devices will show up here.</p></div>`
    : clipboard.map((c) => `
      <div class="list-row">
        <div class="list-main">
          <div class="list-title">${escapeHtml(c.text)}</div>
          <div class="list-sub">From ${escapeHtml(c.fromName)} • ${new Date(c.receivedAt).toLocaleTimeString()}</div>
        </div>
        <div class="list-actions">
          ${c.isUrl ? `<button class="btn-secondary" data-open-url="${escapeHtml(c.text)}">Open</button>` : ''}
          <button class="btn-ghost" data-copy="${escapeHtml(c.text)}">Copy</button>
        </div>
      </div>
    `).join('');

  $('clipboardList').querySelectorAll('[data-copy]').forEach((b) => {
    b.addEventListener('click', () => { api.copyText(b.getAttribute('data-copy')); showToast('Copied to clipboard', 'success'); });
  });
  $('clipboardList').querySelectorAll('[data-open-url]').forEach((b) => {
    b.addEventListener('click', () => api.openUrl(b.getAttribute('data-open-url')));
  });

  // History with Open & Folder buttons (replaces separate Inbox view)
  $('historyList').innerHTML = history.length === 0
    ? `<div class="empty-state"><h4>No transfers recorded</h4><p>Sent and received files will appear here with quick Open and Folder buttons.</p></div>`
    : history.map((h) => `
      <div class="list-row">
        <span class="dir-badge ${h.direction === 'send' ? 'out' : 'in'}">${h.direction === 'send' ? 'SENT' : 'RECV'}</span>
        <div class="list-main">
          <div class="list-title">${escapeHtml(h.fileName)}</div>
          <div class="list-sub">${formatBytes(h.size)} • ${h.direction === 'send' ? 'To' : 'From'} ${escapeHtml(h.peerName)} • ${new Date(h.timestamp).toLocaleString()} ${h.sha256 ? `• SHA ${escapeHtml(h.sha256.slice(0, 8))}` : ''}</div>
        </div>
        ${h.path ? `
          <div class="list-actions">
            <button class="btn-secondary" data-open-file="${escapeHtml(h.path)}">Open</button>
            <button class="btn-ghost" data-reveal-file="${escapeHtml(h.path)}">Folder</button>
          </div>
        ` : ''}
      </div>
    `).join('');
  $('historyList').querySelectorAll('[data-open-file]').forEach((b) => b.addEventListener('click', () => api.openFile(b.getAttribute('data-open-file'))));
  $('historyList').querySelectorAll('[data-reveal-file]').forEach((b) => b.addEventListener('click', () => api.revealFile(b.getAttribute('data-reveal-file'))));

  // Trusted devices
  $('trustedList').innerHTML = trustedDevices.length === 0
    ? `<div class="setting-desc">No paired devices yet. Scan the QR code from ArcDrop Mobile or TV to trust a device.</div>`
    : trustedDevices.map((d) => `
      <div class="list-row">
        <div class="list-main">
          <div class="list-title">${escapeHtml(d.name)}</div>
          <div class="list-sub">${escapeHtml(d.type.toUpperCase())} • Fingerprint ${escapeHtml(d.fingerprint || '')}</div>
        </div>
        <button class="btn-ghost" data-remove-trusted="${escapeHtml(d.id)}">Revoke</button>
      </div>
    `).join('');
  $('trustedList').querySelectorAll('[data-remove-trusted]').forEach((b) => {
    b.addEventListener('click', () => api.removeTrusted(b.getAttribute('data-remove-trusted')));
  });

  // Pending incoming prompt
  if (pendingRequests.length > 0) {
    const req = pendingRequests[0];
    if (activeIncomingId !== req.sessionId) {
      activeIncomingId = req.sessionId;
      $('incomingFrom').textContent = `${req.from.name} (${req.from.type}) wants to send ${req.files.length} file(s) • ${formatBytes(req.totalBytes)}`;
      $('incomingFiles').innerHTML = req.files.map((f) => `
        <div class="incoming-file-row">
          <span>${escapeHtml(f.name)}</span>
          <span style="color:var(--text-muted)">${formatBytes(f.size)}</span>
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
$('btnClearStaged').addEventListener('click', () => setStaged([]));
async function openReceiveModal(peer) {
  activeReceivePeerId = peer.id;
  activeReceiveItems = [];
  $('receiveModalTitle').textContent = `Receive from ${peer.name}`;
  $('receiveFilesList').innerHTML = `<div class="setting-desc">Loading files from ${escapeHtml(peer.name)}…</div>`;
  $('btnReceiveAll').classList.add('hidden');
  $('receiveModal').classList.remove('hidden');
  try {
    const items = await api.listPeerFiles(peer.id);
    activeReceiveItems = items;
    if (items.length === 0) {
      $('receiveFilesList').innerHTML = `<div class="setting-desc">No files ready on ${escapeHtml(peer.name)} yet. Open ArcDrop TV → Inbox → Add Files to Share.</div>`;
      return;
    }
    $('btnReceiveAll').classList.remove('hidden');
    $('btnReceiveAll').textContent = `Receive All (${items.length})`;
    $('receiveFilesList').innerHTML = items.map((f, idx) => `
      <div class="incoming-file-row" style="align-items:center;gap:10px">
        <div style="min-width:0;flex:1">
          <div style="font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${escapeHtml(f.name)}</div>
          <div style="color:var(--text-muted);font-size:11.5px">${formatBytes(f.size)}</div>
        </div>
        <button class="btn-primary" style="padding:6px 12px;font-size:12px" data-pull-idx="${idx}">Get</button>
      </div>
    `).join('');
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
  const list = activeReceiveItems;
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
    showToast('Download folder updated', 'success');
  }
});
$('btnRotatePin').addEventListener('click', async () => {
  await api.updateSettings({ rotatePin: true });
  showToast('Pairing PIN rotated', 'success');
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
