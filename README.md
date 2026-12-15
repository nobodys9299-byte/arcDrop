<p align="center">
  <img src="brand/arcdrop-icon-256.png" width="112" height="112" alt="ArcDrop Logo" />
</p>

<h1 align="center">ArcDrop</h1>

<p align="center">
  <strong>Beam anything across phone, TV, and PC — over local Wi-Fi, with zero cloud.</strong>
</p>

---

ArcDrop is a sleek, minimal, futuristic 3-app suite built around a single zero-cloud LAN protocol ([`docs/PROTOCOL.md`](docs/PROTOCOL.md)) so your Android phone, Android TV, and Windows computer discover each other automatically and transfer files, photos, videos, APKs, text, and links at full local Wi-Fi speed.

## Apps in this Monorepo

| App | Path | Stack | Key Features |
|---|---|---|---|
| **ArcDrop Desktop** | `apps/desktop` | Node.js + Electron + LAN Engine | Drag-and-drop radiant drop zone, drop directly onto device cards, clipboard/link beam, QR pairing modal, system tray, native notifications, SHA-256 verification |
| **ArcDrop Mobile** | `apps/android/mobile` | Kotlin + Jetpack Compose + CameraX | One-thumb navigation, Android Share Sheet receiver (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`), live CameraX QR scanner, Show My QR, 1-tap open via `FileProvider`, trusted device management |
| **ArcDrop TV** | `apps/android/tv` | Kotlin + Jetpack Compose (10-ft UX) | Full D-pad remote navigation with glowing focus rings, Leanback launcher + custom banner, giant QR + 4-digit PIN receive mode, auto-accept toggle, live big-screen progress overlay |
| **Shared Android Core** | `apps/android/core` | Kotlin + OkHttp + ZXing + Gson | Unified `arcdrop/1` streaming HTTP/1.1 server, OkHttp streaming client, UDP multicast/broadcast discovery with `MulticastLock`, theme & QR generator |

## Brand Assets

All icons, Windows `.ico`, Android adaptive mipmaps, vector mark, and Android TV Leanback banners live in [`brand/`](brand/):
- `brand/arcdrop-icon-1024.png` / `512` / `256`
- `brand/arcdrop-icon.ico` (multi-resolution: 16, 32, 48, 64, 128, 256)
- `brand/arcdrop-mark.svg`
- `brand/arcdrop-tv-banner.png`

Regenerate derived assets anytime with `brand/generate_assets.ps1`.

## Cloud Builds (GitHub Actions)

All 3 apps (**ArcDrop Mobile APK**, **ArcDrop TV APK**, and **ArcDrop Desktop Windows `.exe`**) build automatically in the cloud via [`.github/workflows/build.yml`](.github/workflows/build.yml) — no heavy local Android/Electron builds needed!

1. Push this repo to your GitHub repository (or trigger **Actions → Build ArcDrop Suite → Run workflow**).
2. Download the built artifacts right from the Actions run:
   - `ArcDrop-Mobile-APK` → `ArcDrop-Mobile.apk`
   - `ArcDrop-TV-APK` → `ArcDrop-TV.apk`
   - `ArcDrop-Desktop-Windows` → Windows installer + portable `.exe`
3. Pushing a tag like `v1.0.0` automatically publishes a GitHub Release with all three downloads attached.

## Quick Start

### 1. ArcDrop Desktop (Windows)

```powershell
cd apps/desktop
npm test          # Run automated protocol & transfer tests
npm install       # Install Electron + QR generator
npm start         # Launch sleek desktop app (or double-click START_ARCDROP.bat)
```

> **Zero-install browser preview:** Run `npm run serve` (or `START_ARCDROP_WEB.bat`) to start the LAN engine and open the UI at `http://127.0.0.1:45828`.

> **Windows Firewall:** On first run, allow ArcDrop on **Private networks** (TCP `45820` and UDP `45821`) so phones and TVs can discover and send files to your PC.

### 2. ArcDrop Mobile & ArcDrop TV (Android APKs)

```powershell
cd apps/android
# Set ANDROID_HOME and JAVA_HOME (JDK 17), then build both APKs:
gradle :mobile:assembleDebug :tv:assembleDebug
```

Outputs:
- **Mobile APK:** `apps/android/mobile/build/outputs/apk/debug/mobile-debug.apk`
- **TV APK:** `apps/android/tv/build/outputs/apk/debug/tv-debug.apk`

Install over ADB:
```powershell
adb install -r apps/android/mobile/build/outputs/apk/debug/mobile-debug.apk
adb -s <tv-ip>:5555 install -r apps/android/tv/build/outputs/apk/debug/tv-debug.apk
```

## Security & Reliability

- **100% local Wi-Fi:** No accounts, no cloud servers, no telemetry.
- **Path-traversal & collision protection:** Incoming filenames are sanitized across POSIX/Windows rules and deduplicated (`file (1).ext`) before atomic rename from `.part`.
- **SHA-256 verification:** Every streamed file computes a SHA-256 digest during transfer.
- **Consent & pairing:** 4-digit pairing PIN + CSPRNG trusted device tokens and per-session upload tokens verified with constant-time comparison.
- **Streaming I/O:** Multi-GB videos stream directly between socket and disk without buffering entire files in memory.

## Protocol & Interoperability

See [`docs/PROTOCOL.md`](docs/PROTOCOL.md) and [`shared/protocol-spec.json`](shared/protocol-spec.json).
