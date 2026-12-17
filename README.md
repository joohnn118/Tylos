# Tylos

**Tylos** is a modern, lightweight Android download manager and integrated web browser built with Kotlin and Jetpack Compose.

Designed for reliability, low memory overhead, and full user control — combining a multi-stream HTTP/HTTPS engine, HLS stream merging, native BitTorrent/Magnet support, archive inspection, and a privacy-focused built-in browser in a single clean interface.

---

## Features

### Download Engine
- **Multi-Stream Segmented Transfers:** Parallel range downloads with a unified connection budget, pause/resume, link revalidation, and per-download or global speed limits.
- **Batch & Pattern Downloads:** Bulk URL import, `.txt` list import, and wildcard numeric sequence expansion (`*`).
- **Recovery Center:** Dedicated recovery view for interrupted, preempted, or link-expired transfers with one-tap browser link refresh.
- **Integrity & Queue Control:** Background SHA-256 hash verification, multi-select batch actions, and manual queue reordering.

### Streaming, Torrents & Archives
- **HLS (`m3u8`) Support:** Smart Media Grabber detects playable streams and direct media on web pages with memory-safe TS-to-MP4 remuxing.
- **Torrent & Magnet Engine:** Powered by `libtorrent4j` (`arm64-v8a` & `armeabi-v7a`, 16 KB page-size aligned) with file selection, per-file priority, sequential mode, share ratio limits, and traffic encryption controls.
- **Built-in Archive Preview & Extractor:** Inspect folder trees and selectively extract `.zip`, `.7z`, `.tar`, `.gz`, and `.xz` archives without leaving the app.

### Integrated Browser & Tylos Shield
- **Tylos Shield:** Built-in ad, tracker, and popup blocker with configurable levels (Off / Standard / Aggressive), HTTPS upgrade, and per-site allowlist.
- **Isolated Private Browsing:** Runs in a dedicated `:private_browser` process; cookies, cache, and history are wiped on exit.
- **Customizable Start Page:** Curated gradients, 2-color custom gradient studio, gallery wallpaper with dim/blur controls, Speed Dial (Pinned & Most Visited), and live active-transfer pill.
- **Power Tools:** Page Link Harvester, Quick Reader mode, top/bottom address bar toggle, and media playback notification controls.

### Automation, Network & Customization
- **Smart Scheduler & Clean Exit:** Exact start/end download windows, plus optional **Clean Exit** that automatically closes Tylos once all transfers complete while running in the background or with the screen off.
- **Guards & Routing:** Wi-Fi/Mobile Data Cap Manager, Low-Battery Guard, Clipboard Monitor, Smart Auto-Renaming patterns, Category Folder Routing, Floating Speed Window, and Quick Settings Tile.
- **Proxy & Site Profiles:** Native HTTP/SOCKS5 proxy with connection tester and WebView bridging, plus per-domain policies with encrypted credentials.
- **Localization & Theme Studio:** Full English and Persian (`en` / `fa`) localization, Gregorian & Solar Hijri (Jalali) calendars, and customizable themes.

---

## Tech Stack & Requirements

- **Minimum Android:** Android 7.0 (API 24)
- **Target / Compile SDK:** Android 16 (API 36) — 16 KB page size compatible
- **ABIs:** `arm64-v8a`, `armeabi-v7a`
- **Core Stack:** Kotlin, Jetpack Compose (Material 3), Hilt, Room, DataStore, OkHttp, WorkManager, Paging 3, `libtorrent4j`, Apache Commons Compress, Tukaani XZ

---
## Building from Source

```bash
git clone https://github.com/joohnn118/Tylos.git
cd Tylos

# Run JVM unit tests
./gradlew testDebugUnitTest

# Build Debug APK
./gradlew assembleDebug

# Build Release APK (R8 minified & resource-shrunk)
./gradlew assembleRelease
```

### Optional Release Signing

Configure the following Gradle properties in `~/.gradle/gradle.properties` (never commit secrets into the repository):

```properties
TYLOS_KEYSTORE_FILE=/path/to/release.jks
TYLOS_KEYSTORE_PASSWORD=your_store_password
TYLOS_KEY_ALIAS=your_key_alias
TYLOS_KEY_PASSWORD=your_key_password
```

---

## Privacy

Tylos downloads only what you explicitly request. Event logs store status codes and error categories only — never cookies, authentication tokens, headers, or page content. Backups export clean JSON without session secrets.

---

## License

This project is licensed under the **GNU General Public License v3.0 (GPL-3.0)** — see the [LICENSE](LICENSE) file for details.
