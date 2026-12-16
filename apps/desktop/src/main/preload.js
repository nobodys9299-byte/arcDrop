'use strict';

const { contextBridge, ipcRenderer, webUtils } = require('electron');

contextBridge.exposeInMainWorld('arcdrop', {
  isElectron: true,
  getPathForFile: (file) => {
    try {
      return webUtils.getPathForFile(file);
    } catch {
      return file?.path || '';
    }
  },
  getState: () => ipcRenderer.invoke('arcdrop:get-state'),
  getQr: (uri) => ipcRenderer.invoke('arcdrop:get-qr', uri),
  discover: () => ipcRenderer.invoke('arcdrop:discover'),
  pickFiles: () => ipcRenderer.invoke('arcdrop:pick-files'),
  pickSendFolder: () => ipcRenderer.invoke('arcdrop:pick-send-folder'),
  pickFolder: () => ipcRenderer.invoke('arcdrop:pick-folder'),
  sendFiles: (payload) => ipcRenderer.invoke('arcdrop:send-files', payload),
  cancelTransfer: (id) => ipcRenderer.invoke('arcdrop:cancel-transfer', id),
  cancelAllTransfers: () => ipcRenderer.invoke('arcdrop:cancel-all'),
  retryTransfer: (id) => ipcRenderer.invoke('arcdrop:retry-transfer', id),
  retryAllFailed: () => ipcRenderer.invoke('arcdrop:retry-all'),
  clearCompletedTransfers: () => ipcRenderer.invoke('arcdrop:clear-completed-transfers'),
  deleteHistoryItem: (id) => ipcRenderer.invoke('arcdrop:delete-history-item', id),
  listPeerFiles: (peerId) => ipcRenderer.invoke('arcdrop:list-peer-files', peerId),
  receivePeerFiles: (payload) => ipcRenderer.invoke('arcdrop:receive-peer-files', payload),
  sendClipboard: (payload) => ipcRenderer.invoke('arcdrop:send-clipboard', payload),
  pair: (payload) => ipcRenderer.invoke('arcdrop:pair', payload),
  probe: (payload) => ipcRenderer.invoke('arcdrop:probe', payload),
  respondSession: (payload) => ipcRenderer.invoke('arcdrop:respond-session', payload),
  updateSettings: (patch) => ipcRenderer.invoke('arcdrop:update-settings', patch),
  removeTrusted: (deviceId) => ipcRenderer.invoke('arcdrop:remove-trusted', deviceId),
  clearHistory: () => ipcRenderer.invoke('arcdrop:clear-history'),
  clearClipboard: () => ipcRenderer.invoke('arcdrop:clear-clipboard'),
  deleteClipboardItem: (id) => ipcRenderer.invoke('arcdrop:delete-clipboard-item', id),
  openFolder: (dirPath) => ipcRenderer.invoke('arcdrop:open-folder', dirPath),
  revealFile: (filePath) => ipcRenderer.invoke('arcdrop:reveal-file', filePath),
  openFile: (filePath) => ipcRenderer.invoke('arcdrop:open-file', filePath),
  getThumb: (filePath) => ipcRenderer.invoke('arcdrop:get-thumb', filePath),
  openUrl: (url) => ipcRenderer.invoke('arcdrop:open-url', url),
  copyText: (text) => ipcRenderer.invoke('arcdrop:copy-text', text),
  winControl: (action) => ipcRenderer.invoke('arcdrop:win-control', action),
  onState: (cb) => ipcRenderer.on('arcdrop:state', (_e, data) => cb(data)),
  onToast: (cb) => ipcRenderer.on('arcdrop:toast', (_e, data) => cb(data))
});
