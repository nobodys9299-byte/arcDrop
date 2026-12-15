'use strict';

const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');

const WINDOWS_RESERVED = /^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\..*)?$/i;

function sanitizeFilename(input) {
  let name = String(input || '').replace(/\0/g, '');
  // Strip any path segments across POSIX and Windows styles
  name = name.replace(/\\/g, '/');
  name = name.split('/').pop() || '';
  // Remove control chars and Windows forbidden filename chars
  name = name.replace(/[\x00-\x1f\x7f<>:"/\\|?*]/g, '_');
  name = name.replace(/^\.+/, '');
  name = name.replace(/[. ]+$/g, '').trim();
  if (!name || name === '.' || name === '..') {
    name = 'arcdrop-file';
  }
  if (WINDOWS_RESERVED.test(name)) {
    name = `_${name}`;
  }
  if (name.length > 180) {
    const ext = path.extname(name);
    const safeExt = ext.length <= 16 ? ext : '';
    const stem = name.slice(0, 180 - safeExt.length);
    name = `${stem}${safeExt}`;
  }
  return name;
}

function resolveUniquePath(dir, rawName) {
  const safeName = sanitizeFilename(rawName);
  const ext = path.extname(safeName);
  const stem = ext ? safeName.slice(0, -ext.length) : safeName;
  let candidate = path.join(dir, safeName);
  let counter = 1;
  while (fs.existsSync(candidate)) {
    candidate = path.join(dir, `${stem} (${counter})${ext}`);
    counter += 1;
  }
  return { fullPath: candidate, savedName: path.basename(candidate) };
}

function safeEqual(a, b) {
  const bufA = Buffer.from(String(a || ''), 'utf8');
  const bufB = Buffer.from(String(b || ''), 'utf8');
  if (bufA.length !== bufB.length || bufA.length === 0) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

function generatePin() {
  return String(crypto.randomInt(1000, 10000));
}

function generateToken() {
  return crypto.randomBytes(24).toString('hex');
}

function fingerprintOf(id) {
  return crypto.createHash('sha256').update(String(id)).digest('hex').slice(0, 8).toUpperCase();
}

function ipv4ToInt(ip) {
  return ip.split('.').reduce((acc, oct) => ((acc << 8) | (Number(oct) & 255)) >>> 0, 0);
}

function intToIpv4(num) {
  return [
    (num >>> 24) & 255,
    (num >>> 16) & 255,
    (num >>> 8) & 255,
    num & 255
  ].join('.');
}

function getLocalAddresses() {
  const interfaces = os.networkInterfaces();
  const result = [];
  for (const [name, addrs] of Object.entries(interfaces)) {
    if (!addrs) continue;
    for (const addr of addrs) {
      if (addr.family !== 'IPv4' || addr.internal) continue;
      if (addr.address.startsWith('169.254.')) continue; // skip APIPA link-local
      let broadcast = '255.255.255.255';
      if (addr.netmask) {
        const ipInt = ipv4ToInt(addr.address);
        const maskInt = ipv4ToInt(addr.netmask);
        broadcast = intToIpv4((ipInt | (~maskInt >>> 0)) >>> 0);
      }
      result.push({ name, address: addr.address, netmask: addr.netmask, broadcast });
    }
  }
  return result;
}

const MIME_MAP = {
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.png': 'image/png',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.svg': 'image/svg+xml',
  '.heic': 'image/heic',
  '.mp4': 'video/mp4',
  '.mkv': 'video/x-matroska',
  '.mov': 'video/quicktime',
  '.avi': 'video/x-msvideo',
  '.webm': 'video/webm',
  '.mp3': 'audio/mpeg',
  '.wav': 'audio/wav',
  '.flac': 'audio/flac',
  '.m4a': 'audio/mp4',
  '.ogg': 'audio/ogg',
  '.pdf': 'application/pdf',
  '.txt': 'text/plain; charset=utf-8',
  '.md': 'text/markdown; charset=utf-8',
  '.json': 'application/json',
  '.csv': 'text/csv',
  '.zip': 'application/zip',
  '.7z': 'application/x-7z-compressed',
  '.rar': 'application/vnd.rar',
  '.tar': 'application/x-tar',
  '.gz': 'application/gzip',
  '.apk': 'application/vnd.android.package-archive',
  '.exe': 'application/octet-stream',
  '.doc': 'application/msword',
  '.docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  '.xls': 'application/vnd.ms-excel',
  '.xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
  '.ppt': 'application/vnd.ms-powerpoint',
  '.pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation'
};

function guessMime(filename) {
  const ext = path.extname(String(filename || '')).toLowerCase();
  return MIME_MAP[ext] || 'application/octet-stream';
}

function buildPairUri({ host, port, id, pin, name, type, fingerprint }) {
  const params = new URLSearchParams({
    host: String(host),
    port: String(port),
    id: String(id),
    pin: String(pin),
    name: String(name),
    type: String(type),
    fp: String(fingerprint)
  });
  return `arcdrop://pair?${params.toString()}`;
}

function parsePairUri(raw) {
  const str = String(raw || '').trim();
  if (!str) return null;
  if (str.startsWith('arcdrop://')) {
    const url = new URL(str);
    const host = url.searchParams.get('host');
    const port = Number(url.searchParams.get('port') || '45820');
    if (!host || !Number.isInteger(port) || port < 1 || port > 65535) return null;
    return {
      host,
      port,
      id: url.searchParams.get('id') || '',
      pin: url.searchParams.get('pin') || '',
      name: url.searchParams.get('name') || `${host}:${port}`,
      type: url.searchParams.get('type') || 'mobile',
      fingerprint: url.searchParams.get('fp') || ''
    };
  }
  return null;
}

function formatBytes(bytes) {
  const n = Number(bytes || 0);
  if (n < 1024) return `${n} B`;
  const units = ['KB', 'MB', 'GB', 'TB'];
  let val = n / 1024;
  let i = 0;
  while (val >= 1024 && i < units.length - 1) {
    val /= 1024;
    i += 1;
  }
  return `${val.toFixed(val >= 100 ? 0 : val >= 10 ? 1 : 2)} ${units[i]}`;
}

module.exports = {
  sanitizeFilename,
  resolveUniquePath,
  safeEqual,
  generatePin,
  generateToken,
  fingerprintOf,
  getLocalAddresses,
  guessMime,
  buildPairUri,
  parsePairUri,
  formatBytes
};
