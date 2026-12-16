'use strict';

const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { ArcDropEngine } = require('../src/main/lan-engine');
const { sanitizeFilename, buildPairUri, parsePairUri } = require('../src/main/utils');

function tempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test('sanitizeFilename blocks path traversal and reserved Windows chars', () => {
  assert.equal(sanitizeFilename('../../etc/passwd'), 'passwd');
  assert.equal(sanitizeFilename('..\\..\\secret\\file:name?.txt'), 'file_name_.txt');
  assert.equal(sanitizeFilename('CON'), '_CON');
  assert.equal(sanitizeFilename('...'), 'arcdrop-file');
  assert.equal(sanitizeFilename('hello\0world.png'), 'helloworld.png');
});

test('pair URI round-trip matches protocol spec', () => {
  const uri = buildPairUri({
    host: '192.168.1.42',
    port: 45820,
    id: 'abc-123',
    pin: '4821',
    name: 'Living Room TV',
    type: 'tv',
    fingerprint: 'A1B2C3D4'
  });
  assert.ok(uri.startsWith('arcdrop://pair?'));
  const parsed = parsePairUri(uri);
  assert.equal(parsed.host, '192.168.1.42');
  assert.equal(parsed.port, 45820);
  assert.equal(parsed.pin, '4821');
  assert.equal(parsed.name, 'Living Room TV');
  assert.equal(parsed.type, 'tv');
});

test('end-to-end pairing, streaming transfer with SHA-256, collision naming, and clipboard', async () => {
  const dirA = tempDir('arcdrop-a-');
  const dirB = tempDir('arcdrop-b-');
  const dlB = path.join(dirB, 'downloads');
  const srcFile = path.join(dirA, 'sample-clip.bin');
  const payload = crypto.randomBytes(512 * 1024 + 137);
  fs.writeFileSync(srcFile, payload);
  const expectedSha = crypto.createHash('sha256').update(payload).digest('hex');

  const sender = new ArcDropEngine({
    dataDir: dirA,
    downloadDir: path.join(dirA, 'dl'),
    httpPort: 0,
    disableDiscovery: true,
    deviceName: 'Sender PC',
    deviceType: 'desktop'
  });
  const receiver = new ArcDropEngine({
    dataDir: dirB,
    downloadDir: dlB,
    httpPort: 0,
    disableDiscovery: true,
    deviceName: 'Living Room TV',
    deviceType: 'tv'
  });

  await sender.start();
  await receiver.start();
  try {
    const tvSelf = receiver.getSelfInfo(true);
    // Reject wrong PIN
    await assert.rejects(() => sender.pairWithHost('127.0.0.1', tvSelf.port, '0000'));

    // Pair with valid PIN
    const pairedPeer = await sender.pairWithHost('127.0.0.1', tvSelf.port, tvSelf.pin);
    assert.equal(pairedPeer.name, 'Living Room TV');

    // Send binary file twice to verify SHA-256 and collision-safe rename
    const r1 = await sender.sendFiles(pairedPeer.id, [srcFile]);
    const r2 = await sender.sendFiles(pairedPeer.id, [srcFile]);
    assert.equal(r1[0].savedName, 'sample-clip.bin');
    assert.equal(r2[0].savedName, 'sample-clip (1).bin');
    assert.equal(r1[0].sha256, expectedSha);
    assert.equal(r2[0].sha256, expectedSha);
    assert.equal(fs.readFileSync(path.join(dlB, 'sample-clip.bin')).length, payload.length);

    // Send clipboard snippet
    const clipRes = await sender.sendClipboard(pairedPeer.id, 'https://example.com/arcdrop');
    assert.equal(clipRes.ok, true);
    assert.equal(receiver.state.clipboard[0].isUrl, true);
    assert.equal(receiver.state.clipboard[0].direction, 'receive');
    assert.equal(receiver.state.clipboard[0].text, 'https://example.com/arcdrop');
    assert.equal(sender.state.clipboard[0].direction, 'send');
    assert.equal(sender.state.clipboard[0].text, 'https://example.com/arcdrop');
    sender.deleteClipboardItem(sender.state.clipboard[0].id);
    assert.equal(sender.state.clipboard.length, 0);

    // Sending a folder recursively expands and transfers all files inside
    const subFolder = path.join(dirA, 'my-folder');
    fs.mkdirSync(subFolder, { recursive: true });
    fs.writeFileSync(path.join(subFolder, 'a.txt'), 'alpha');
    fs.writeFileSync(path.join(subFolder, 'b.txt'), 'beta');
    const folderResults = await sender.sendFiles(pairedPeer.id, [subFolder]);
    assert.equal(folderResults.length, 2);

    // Receive / pull file back from TV to sender (Desktop/Mobile Receive button flow)
    const tvFiles = await sender.listPeerFiles(pairedPeer.id);
    const clipEntry = tvFiles.find(f => f.name === 'sample-clip.bin');
    assert.ok(clipEntry);
    const pulled = await sender.receiveFilesFromPeer(pairedPeer.id, [clipEntry]);
    assert.equal(pulled.length, 1);
    assert.equal(pulled[0].sha256, expectedSha);
    assert.equal(fs.readFileSync(pulled[0].path).length, payload.length);
  } finally {
    await sender.stop();
    await receiver.stop();
    fs.rmSync(dirA, { recursive: true, force: true });
    fs.rmSync(dirB, { recursive: true, force: true });
  }
});

test('interactive approval flow accepts pending request and streams file', async () => {
  const dirA = tempDir('arcdrop-pa-');
  const dirB = tempDir('arcdrop-pb-');
  const srcFile = path.join(dirA, 'notes.txt');
  fs.writeFileSync(srcFile, 'Hello ArcDrop from Mobile!');

  const sender = new ArcDropEngine({ dataDir: dirA, downloadDir: path.join(dirA, 'dl'), httpPort: 0, disableDiscovery: true, deviceName: 'Pixel' });
  const receiver = new ArcDropEngine({ dataDir: dirB, downloadDir: path.join(dirB, 'dl'), httpPort: 0, disableDiscovery: true, deviceName: 'Desktop' });

  receiver.on('incoming-request', (req) => {
    setTimeout(() => receiver.respondToSession(req.sessionId, true, true), 150);
  });

  await sender.start();
  await receiver.start();
  try {
    const peer = await sender.probeHost('127.0.0.1', receiver.httpPort);
    const res = await sender.sendFiles(peer.id, [srcFile]);
    assert.equal(res[0].savedName, 'notes.txt');
    assert.equal(fs.readFileSync(path.join(dirB, 'dl', 'notes.txt'), 'utf8'), 'Hello ArcDrop from Mobile!');

    // Verify theme persistence and transfer speed tracking
    receiver.updateSettings({ theme: 'light' });
    assert.equal(receiver.getSelfInfo(true).theme, 'light');
    receiver.updateSettings({ theme: 'amoled' });
    assert.equal(receiver.getSelfInfo(true).theme, 'amoled');
    const transfers = sender.getSnapshot().transfers;
    assert.ok(transfers.length >= 1 && transfers[0].speedBps > 0);
  } finally {
    await sender.stop();
    await receiver.stop();
    fs.rmSync(dirA, { recursive: true, force: true });
    fs.rmSync(dirB, { recursive: true, force: true });
  }
});

test('FIFO send queue transfers strictly one file at a time and pre-queues extras', async () => {
  const dirA = tempDir('arcdrop-qa-');
  const dirB = tempDir('arcdrop-qb-');
  const f1 = path.join(dirA, 'one.bin');
  const f2 = path.join(dirA, 'two.bin');
  const f3 = path.join(dirA, 'three.bin');
  fs.writeFileSync(f1, crypto.randomBytes(256 * 1024));
  fs.writeFileSync(f2, crypto.randomBytes(256 * 1024));
  fs.writeFileSync(f3, crypto.randomBytes(256 * 1024));

  const sender = new ArcDropEngine({ dataDir: dirA, downloadDir: path.join(dirA, 'dl'), httpPort: 0, disableDiscovery: true, deviceName: 'PC' });
  const receiver = new ArcDropEngine({ dataDir: dirB, downloadDir: path.join(dirB, 'dl'), httpPort: 0, disableDiscovery: true, deviceName: 'TV', deviceType: 'tv' });

  let maxConcurrentActive = 0;
  let sawQueued = false;
  let receiverSawQueued = false;
  sender.on('state', (snap) => {
    const active = snap.transfers.filter(t => t.status === 'active').length;
    const queued = snap.transfers.filter(t => t.status === 'queued').length;
    if (active > maxConcurrentActive) maxConcurrentActive = active;
    if (queued > 0) sawQueued = true;
  });
  receiver.on('state', (snap) => {
    if (snap.transfers.filter(t => t.direction === 'receive' && t.status === 'queued').length >= 2) {
      receiverSawQueued = true;
    }
  });

  await sender.start();
  await receiver.start();
  try {
    const tvSelf = receiver.getSelfInfo(true);
    const peer = await sender.pairWithHost('127.0.0.1', tvSelf.port, tvSelf.pin);
    // Fire two overlapping sendFiles calls simultaneously
    const p1 = sender.sendFiles(peer.id, [f1, f2]);
    const p2 = sender.sendFiles(peer.id, [f3]);
    const [r1, r2] = await Promise.all([p1, p2]);
    assert.equal(r1.length, 2);
    assert.equal(r2.length, 1);
    assert.equal(maxConcurrentActive, 1);
    assert.equal(sawQueued, true);
    assert.equal(receiverSawQueued, true);
    assert.equal(sender.state.history.filter(h => h.direction === 'send').length, 3);
    assert.ok(sender.state.history.every(h => typeof h.mime === 'string' && h.mime.length > 0));
  } finally {
    await sender.stop();
    await receiver.stop();
    fs.rmSync(dirA, { recursive: true, force: true });
    fs.rmSync(dirB, { recursive: true, force: true });
  }
});
