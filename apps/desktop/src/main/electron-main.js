'use strict';

const path = require('path');
const fs = require('fs');
const crypto = require('crypto');
const { execFile } = require('child_process');
const { pathToFileURL } = require('url');
const { app, BrowserWindow, Tray, Menu, ipcMain, dialog, shell, clipboard, Notification, nativeImage } = require('electron');
const QRCode = require('qrcode');
const { ArcDropEngine } = require('./lan-engine');

const IMG_EXTS = new Set(['.jpg', '.jpeg', '.png', '.webp', '.gif', '.bmp', '.heic']);
const VID_EXTS = new Set(['.mp4', '.mkv', '.mov', '.avi', '.webm', '.3gp', '.m4v']);
const thumbMissCache = new Map();
let activePdfJobs = 0;
const pdfWaitQueue = [];

function runPdfJob(fn) {
  return new Promise((resolve) => {
    const start = () => {
      activePdfJobs += 1;
      Promise.resolve().then(fn).then(resolve, () => resolve('')).finally(() => {
        activePdfJobs -= 1;
        const next = pdfWaitQueue.shift();
        if (next) next();
      });
    };
    if (activePdfJobs < 2) start();
    else pdfWaitQueue.push(start);
  });
}

function renderPdfThumbWin(srcPath, dstPath) {
  if (process.platform !== 'win32') return Promise.resolve('');
  const psScript = [
    "$ErrorActionPreference = 'Stop'",
    'Add-Type -AssemblyName System.Runtime.WindowsRuntime',
    '$null = [Windows.Storage.StorageFile,Windows.Storage,ContentType=WindowsRuntime]',
    '$null = [Windows.Data.Pdf.PdfDocument,Windows.Data.Pdf,ContentType=WindowsRuntime]',
    '$null = [Windows.Data.Pdf.PdfPageRenderOptions,Windows.Data.Pdf,ContentType=WindowsRuntime]',
    '$null = [Windows.Storage.Streams.InMemoryRandomAccessStream,Windows.Storage.Streams,ContentType=WindowsRuntime]',
    "$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]",
    "$asTaskAction = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncAction' })[0]",
    'function AwaitOp($op, $t) { $m = $asTaskGeneric.MakeGenericMethod($t); $task = $m.Invoke($null, @($op)); $task.Wait(); $task.Result }',
    'function AwaitAct($act) { $task = $asTaskAction.Invoke($null, @($act)); $task.Wait() }',
    '$sf = AwaitOp ([Windows.Storage.StorageFile]::GetFileFromPathAsync($env:ARCDROP_SRC)) ([Windows.Storage.StorageFile])',
    '$doc = AwaitOp ([Windows.Data.Pdf.PdfDocument]::LoadFromFileAsync($sf)) ([Windows.Data.Pdf.PdfDocument])',
    '$page = $doc.GetPage(0)',
    '$opts = New-Object Windows.Data.Pdf.PdfPageRenderOptions',
    '$opts.DestinationWidth = 180',
    '$ms = New-Object Windows.Storage.Streams.InMemoryRandomAccessStream',
    'AwaitAct ($page.RenderToStreamAsync($ms, $opts))',
    '$page.Dispose()',
    '$stream = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($ms.GetInputStreamAt(0))',
    '$fs = [System.IO.File]::Create($env:ARCDROP_DST)',
    '$stream.CopyTo($fs)',
    '$fs.Dispose()',
    'exit 0'
  ].join('; ');
  return new Promise((resolve) => {
    execFile(
      'powershell.exe',
      ['-NoProfile', '-NonInteractive', '-WindowStyle', 'Hidden', '-Command', psScript],
      {
        env: { ...process.env, ARCDROP_SRC: srcPath, ARCDROP_DST: dstPath },
        timeout: 12000,
        windowsHide: true
      },
      () => {
        try {
          if (fs.existsSync(dstPath) && fs.statSync(dstPath).size > 0) {
            resolve(pathToFileURL(dstPath).href);
            return;
          }
        } catch { /* ignore */ }
        resolve('');
      }
    );
  });
}

async function resolveLocalThumbUrl(filePath) {
  if (!filePath || typeof filePath !== 'string') return '';
  let stat;
  try {
    stat = fs.statSync(filePath);
    if (!stat.isFile()) return '';
  } catch {
    return '';
  }
  const ext = path.extname(filePath).toLowerCase();
  const isImg = IMG_EXTS.has(ext);
  const isVid = VID_EXTS.has(ext);
  const isPdf = ext === '.pdf';
  if (!isImg && !isVid && !isPdf) return '';

  const thumbDir = path.join(app.getPath('userData'), 'thumbs');
  fs.mkdirSync(thumbDir, { recursive: true });
  const key = crypto.createHash('sha1').update(`${filePath}|${stat.mtimeMs}|${stat.size}`).digest('hex');
  const cacheExt = isPdf ? '.png' : '.jpg';
  const cachePath = path.join(thumbDir, `${key}${cacheExt}`);
  if (fs.existsSync(cachePath)) {
    try {
      if (fs.statSync(cachePath).size > 0) return pathToFileURL(cachePath).href;
    } catch { /* ignore */ }
  }
  if (thumbMissCache.has(key) && Date.now() - thumbMissCache.get(key) < 60_000) {
    return '';
  }

  // PDF: render page 0 natively via Windows WinRT PdfDocument
  if (isPdf) {
    const url = await runPdfJob(() => renderPdfThumbWin(filePath, cachePath));
    if (url) return url;
  }

  // Images & Videos (plus PDF fallback on macOS / Shell handler): Electron nativeImage.createThumbnailFromPath
  try {
    if (typeof nativeImage.createThumbnailFromPath === 'function') {
      const thumb = await nativeImage.createThumbnailFromPath(filePath, { width: 180, height: 180 });
      if (thumb && !thumb.isEmpty()) {
        fs.writeFileSync(cachePath, isPdf ? thumb.toPNG() : thumb.toJPEG(80));
        return pathToFileURL(cachePath).href;
      }
    }
  } catch { /* fallback below */ }

  // Direct file:// fallback for standard images
  if (isImg) {
    return pathToFileURL(filePath).href;
  }

  thumbMissCache.set(key, Date.now());
  return '';
}

let mainWindow = null;
let tray = null;
let engine = null;
let isQuitting = false;

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore();
      mainWindow.show();
      mainWindow.focus();
    }
  });
}

function sendToRenderer(channel, data) {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send(channel, data);
  }
}

function showNotification(title, body, onClick) {
  if (!Notification.isSupported()) return;
  const note = new Notification({
    title,
    body,
    icon: path.join(__dirname, '../../assets/icon.png')
  });
  if (onClick) note.on('click', onClick);
  note.show();
}

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1120,
    height: 760,
    minWidth: 900,
    minHeight: 620,
    frame: false,
    titleBarStyle: 'hidden',
    backgroundColor: '#090B12',
    icon: path.join(__dirname, '../../assets/icon.ico'),
    show: false,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false
    }
  });

  mainWindow.loadFile(path.join(__dirname, '../renderer/index.html'));
  mainWindow.once('ready-to-show', () => mainWindow.show());
  mainWindow.on('close', (e) => {
    if (!isQuitting) {
      e.preventDefault();
      mainWindow.hide();
    }
  });
}

function createTray() {
  const iconPath = path.join(__dirname, '../../assets/tray.png');
  const icon = nativeImage.createFromPath(iconPath);
  tray = new Tray(icon);
  tray.setToolTip('ArcDrop — Ready to receive');
  const menu = Menu.buildFromTemplate([
    {
      label: 'Open ArcDrop',
      click: () => {
        if (mainWindow) {
          mainWindow.show();
          mainWindow.focus();
        }
      }
    },
    {
      label: 'Open Received Folder',
      click: () => {
        if (engine) shell.openPath(engine.state.downloadDir);
      }
    },
    { type: 'separator' },
    {
      label: 'Quit ArcDrop',
      click: async () => {
        isQuitting = true;
        if (engine) await engine.stop();
        app.quit();
      }
    }
  ]);
  tray.setContextMenu(menu);
  tray.on('double-click', () => {
    if (mainWindow) {
      mainWindow.show();
      mainWindow.focus();
    }
  });
}

function registerIpc() {
  ipcMain.handle('arcdrop:get-state', () => engine.getSnapshot());
  ipcMain.handle('arcdrop:get-qr', async (_e, uri) => {
    return QRCode.toDataURL(String(uri || engine.getSelfInfo(true).pairUri), {
      margin: 1,
      width: 320,
      color: { dark: '#090B12', light: '#FFFFFF' }
    });
  });
  ipcMain.handle('arcdrop:discover', () => {
    engine.triggerDiscovery();
    return true;
  });
  ipcMain.handle('arcdrop:pick-files', async () => {
    const res = await dialog.showOpenDialog(mainWindow, {
      title: 'Select files to send',
      properties: ['openFile', 'multiSelections']
    });
    return res.canceled ? [] : res.filePaths;
  });
  ipcMain.handle('arcdrop:pick-send-folder', async () => {
    const res = await dialog.showOpenDialog(mainWindow, {
      title: 'Select folder to send',
      properties: ['openDirectory']
    });
    return res.canceled ? [] : res.filePaths;
  });
  ipcMain.handle('arcdrop:pick-folder', async () => {
    const res = await dialog.showOpenDialog(mainWindow, {
      title: 'Choose download folder',
      properties: ['openDirectory', 'createDirectory']
    });
    return res.canceled ? null : res.filePaths[0];
  });
  ipcMain.handle('arcdrop:send-files', async (_e, { peerId, filePaths, pin }) => {
    return engine.sendFiles(peerId, filePaths, { pin });
  });
  ipcMain.handle('arcdrop:cancel-transfer', (_e, transferId) => {
    return engine.cancelTransfer(transferId);
  });
  ipcMain.handle('arcdrop:cancel-all', () => {
    return engine.cancelAllTransfers();
  });
  ipcMain.handle('arcdrop:retry-transfer', async (_e, transferId) => {
    return engine.retryTransfer(transferId);
  });
  ipcMain.handle('arcdrop:retry-all', async () => {
    return engine.retryAllFailed();
  });
  ipcMain.handle('arcdrop:clear-completed-transfers', () => {
    engine.clearCompletedTransfers();
    return true;
  });
  ipcMain.handle('arcdrop:delete-history-item', (_e, id) => {
    engine.deleteHistoryItem(id);
    return true;
  });
  ipcMain.handle('arcdrop:list-peer-files', async (_e, peerId) => {
    return engine.listPeerFiles(peerId);
  });
  ipcMain.handle('arcdrop:receive-peer-files', async (_e, { peerId, items }) => {
    return engine.receiveFilesFromPeer(peerId, items);
  });
  ipcMain.handle('arcdrop:send-clipboard', async (_e, { peerId, text }) => {
    return engine.sendClipboard(peerId, text);
  });
  ipcMain.handle('arcdrop:pair', async (_e, { host, port, pin }) => {
    return engine.pairWithHost(host, Number(port) || 45820, pin);
  });
  ipcMain.handle('arcdrop:probe', async (_e, { host, port }) => {
    return engine.probeHost(host, Number(port) || 45820);
  });
  ipcMain.handle('arcdrop:respond-session', (_e, { sessionId, accept, trust }) => {
    return engine.respondToSession(sessionId, Boolean(accept), Boolean(trust));
  });
  ipcMain.handle('arcdrop:update-settings', (_e, patch) => {
    return engine.updateSettings(patch);
  });
  ipcMain.handle('arcdrop:remove-trusted', (_e, deviceId) => {
    engine.removeTrustedDevice(deviceId);
    return true;
  });
  ipcMain.handle('arcdrop:clear-history', () => {
    engine.clearHistory();
    return true;
  });
  ipcMain.handle('arcdrop:clear-clipboard', () => {
    engine.clearClipboard();
    return true;
  });
  ipcMain.handle('arcdrop:delete-clipboard-item', (_e, id) => {
    engine.deleteClipboardItem(id);
    return true;
  });
  ipcMain.handle('arcdrop:open-folder', (_e, dirPath) => {
    return shell.openPath(dirPath || engine.state.downloadDir);
  });
  ipcMain.handle('arcdrop:reveal-file', (_e, filePath) => {
    shell.showItemInFolder(filePath);
    return true;
  });
  ipcMain.handle('arcdrop:open-file', (_e, filePath) => {
    return shell.openPath(filePath);
  });
  ipcMain.handle('arcdrop:get-thumb', async (_e, filePath) => {
    return resolveLocalThumbUrl(filePath);
  });
  ipcMain.handle('arcdrop:open-url', (_e, url) => {
    if (/^https?:\/\//i.test(String(url || ''))) {
      shell.openExternal(String(url));
      return true;
    }
    return false;
  });
  ipcMain.handle('arcdrop:copy-text', (_e, text) => {
    clipboard.writeText(String(text || ''));
    return true;
  });
  ipcMain.handle('arcdrop:win-control', (_e, action) => {
    if (!mainWindow) return;
    if (action === 'minimize') mainWindow.minimize();
    if (action === 'maximize') {
      if (mainWindow.isMaximized()) mainWindow.unmaximize();
      else mainWindow.maximize();
    }
    if (action === 'close') mainWindow.hide();
  });
}

app.whenReady().then(async () => {
  engine = new ArcDropEngine();
  engine.on('state', (snapshot) => sendToRenderer('arcdrop:state', snapshot));
  engine.on('toast', (toast) => sendToRenderer('arcdrop:toast', toast));
  engine.on('incoming-request', (req) => {
    showNotification(
      `Incoming from ${req.from.name}`,
      `${req.files.length} file(s) waiting for your approval`,
      () => { mainWindow?.show(); mainWindow?.focus(); }
    );
  });
  engine.on('file-received', (item) => {
    showNotification(
      'ArcDrop — File received',
      `${item.name} from ${item.fromName}`,
      () => shell.showItemInFolder(item.path)
    );
  });
  engine.on('clipboard-received', (item) => {
    sendToRenderer('arcdrop:toast', {
      kind: 'info',
      message: `Text received from ${item.fromName}`
    });
    showNotification(
      `Text from ${item.fromName}`,
      item.text.slice(0, 120),
      () => { clipboard.writeText(item.text); }
    );
  });

  await engine.start();
  registerIpc();
  createWindow();
  createTray();
});

app.on('before-quit', async () => {
  isQuitting = true;
  if (engine) await engine.stop();
});
