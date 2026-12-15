# ArcDrop LAN Protocol v1 (`arcdrop/1`)

All three ArcDrop apps (**Desktop**, **Mobile**, and **TV**) implement the exact same zero-cloud local Wi-Fi protocol so any device can discover and exchange files, folders, links, and text snippets at full LAN speed.

## Ports & Discovery

| Channel | Address / Port | Purpose |
|---|---|---|
| UDP Discovery | Multicast `239.255.42.99:45821` + broadcast `:45821` | Zero-config peer announcement & discovery |
| HTTP/1.1 Server | TCP `45820` (fallback `45821..45830`) | Pairing, approval, streaming uploads, clipboard, inbox |

### UDP Packet Schema (`< 1 KB`, UTF-8 JSON)

```json
{
  "proto": "arcdrop/1",
  "kind": "announce",
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "name": "Living Room TV",
  "type": "tv",
  "platform": "android-tv",
  "version": "1.0.0",
  "port": 45820,
  "fingerprint": "A1B2C3D4",
  "accepting": true,
  "ts": 1765770000000
}
```

- `kind`: `"announce"` (every 3s), `"discover"` (request immediate reply), or `"bye"` (clean shutdown).
- `type`: `"mobile" | "tv" | "desktop"`.
- Peers expire after `12s` without an announcement.

## QR / Manual IP Pairing

When UDP multicast is filtered (e.g., isolated Wi-Fi AP or hotspot), devices pair directly via QR code or manual IP + 4-digit PIN:

```text
arcdrop://pair?host=192.168.1.42&port=45820&id=<uuid>&pin=4821&name=Living%20Room%20TV&type=tv&fp=A1B2C3D4
```

`POST /api/v1/pair` validates the 4-digit `pin` and issues a random `token` representing a trusted pairing between the two devices.

## HTTP/1.1 API Endpoints

### `GET /api/v1/info`
Returns public device identity (never exposes `pin` or session tokens):
```json
{
  "proto": "arcdrop/1",
  "id": "uuid",
  "name": "Alex's PC",
  "type": "desktop",
  "platform": "windows",
  "version": "1.0.0",
  "port": 45820,
  "fingerprint": "9F4A2B1C",
  "accepting": true,
  "autoAccept": false
}
```

### `POST /api/v1/pair`
Request: `{ "pin": "4821", "device": { "id", "name", "type", "platform", "port", "fingerprint" } }`  
Response `200`: `{ "ok": true, "token": "<hex>", "device": { ... } }`  
Response `403`: `{ "ok": false, "error": "Invalid PIN" }`

### `POST /api/v1/send-request`
Request:
```json
{
  "sessionId": "uuid",
  "from": { "id", "name", "type", "platform", "port", "fingerprint" },
  "pin": "optional",
  "token": "optional-pair-token",
  "files": [
    { "id": "f1", "name": "clip.mp4", "size": 12450120, "mime": "video/mp4", "sha256": "" }
  ]
}
```
Response `200`:
- Immediately accepted (valid `token`, matching `pin`, trusted device, or auto-accept enabled):
  `{ "status": "accepted", "sessionId": "...", "uploadToken": "<hex>" }`
- Waiting for user prompt:
  `{ "status": "pending", "sessionId": "..." }`
- Declined / unavailable:
  `{ "status": "rejected", "reason": "..." }`

### `GET /api/v1/session/{sessionId}`
Polled by sender every `500ms` while status is `"pending"`. Returns:
`{ "status": "pending" | "accepted" | "rejected" | "cancelled", "uploadToken": "<hex when accepted>" }`

### `POST /api/v1/upload?sessionId=...&fileId=...&name=...&size=...&mime=...&token=...`
Streams raw file bytes directly to a `.part` temporary file, computes SHA-256 on the fly, sanitizes the filename, avoids overwriting existing files (`name (1).ext`), and atomically renames into the destination folder.
Response `200`:
`{ "ok": true, "fileId": "f1", "savedName": "clip.mp4", "size": 12450120, "sha256": "..." }`

### `POST /api/v1/session/{sessionId}/complete`
Marks a transfer session finished and commits history metadata.

### `POST /api/v1/clipboard`
Request: `{ "from": { ... }, "text": "https://example.com", "pin": "optional", "token": "optional" }`  
Delivers a text snippet or link straight to the receiver's inbox/clipboard notification.

## Security Guarantees

1. **Zero cloud**: Traffic never leaves the local network.
2. **Safe filenames**: Path separators, `..`, control chars, NUL bytes, and Windows reserved chars are stripped. Collisions are suffixed cleanly.
3. **Consent & Pairing**: Pairing tokens and per-session `uploadToken`s are CSPRNG hex values verified with constant-time comparison.
4. **No auto-execution**: Incoming files are stored safely; users explicitly open them.
5. **Streaming I/O**: Files stream straight between socket and disk with bounded memory even for multi-GB videos.
