<p align="center">
  <img src="assets/PixelPlayerExtendedIcon.png" alt="PixelPlayer Extended Icon" width="160"/>
</p>

<h1 align="center">PixelPlayer Extended</h1>

<p align="center">
  An extended FOSS fork of <a href="https://github.com/PixelPlayerHQ/PixelPlayerOSS">PixelPlayerOSS</a> featuring 6x word-synced lyrics providers, singable Gemini AI translation, fast adaptive color palettes, and optional Telegram DeezLoad downloads.
</p>

<p align="center">
  <a href="https://github.com/casha-cashu/PixelPlayerExtended/releases">
    <img src="https://img.shields.io/github/v/release/casha-cashu/PixelPlayerExtended?include_prereleases&logo=github&style=for-the-badge" alt="Latest release">
  </a>
  <img src="https://img.shields.io/badge/Android-11%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android 11+">
  <img src="https://img.shields.io/badge/License-GPLv3-blue?style=for-the-badge" alt="GPLv3 license">
</p>

Package name: `com.cashacashu.pixelplayer.extended`

## What's Added in Extended

- **6x Online Lyrics Providers** — unified search & deterministic ranking across **Apple Music (Paxsenix)**, **Better Lyrics**, **LyricsPlus**, **Binimum**, **LRCMUX**, and **LRCLIB**, with full word-by-word / syllable sync, duet layout, and backing vocals support.
- **Singable Gemini AI Translation & Romanization** — manual per-track translation via **Settings → Lyrics** using your own Gemini API key (supports `gemini-helium`, `gemini-4-hydrogen`, `gemini-3.8-flash`, `gemini-3.5-flash-lite`, custom models, Google Search grounding, adaptive thinking levels, backing-vocal translation, and an optional toggle to attach the track audio file so Gemini matches tempo and vocal phrasing).
- **Smooth & Crisp Lyrics UI** — duration-adaptive word breathing (no whole-line bounce), CJK/punctuation-aware word clustering, persistent translation/palette caching, instant non-blocking lyrics reset, and no heavy FLAC tag rewrites when picking lyrics.
- **Fast Adaptive Palettes & Playback Fixes** — cached album color palettes, accurate technical codec/bitrate/sample-rate badge across MP3 ↔ FLAC transitions, and Hi-Fi float playback stability.
- **Optional Telegram DeezLoad Tab** — search, queue, and bulk-download via `@deezload2bot` inside the Search tab using **your own** Telegram `api_id` and `api_hash` (zero keys are hardcoded in the repository).

## Optional Configuration

### Gemini AI Translation
1. Get a free API key from [Google AI Studio](https://aistudio.google.com/apikey).
2. Open **Settings → Lyrics → Gemini AI Lyrics**, paste your key, and pick a model (e.g. `gemini-helium` or `gemini-4-hydrogen`).
3. Optional: enable **Send track audio to AI** to let Gemini listen to the track (≤15 MB sent inline, larger files up to 100 MB uploaded temporarily via Files API and deleted after the request).
4. Inside any song's lyrics menu, tap **Translate via AI**. Auto-translation is intentionally disabled so API quota is never wasted.

### Telegram DeezLoad (Optional)
No Telegram credentials are committed to this repo.
- You can enter your own `api_id` / `api_hash` from [my.telegram.org](https://my.telegram.org) directly inside the **DeezLoad** tab in Search, **or**
- Set them locally in `local.properties` before building:
  ```properties
  TELEGRAM_API_ID=12345678
  TELEGRAM_API_HASH=your_api_hash_here
  ```

## Building from Source

```bash
git clone https://github.com/casha-cashu/PixelPlayerExtended.git
cd PixelPlayerExtended
./gradlew assembleRelease
```

Release builds output per-ABI APKs under `app/build/outputs/apk/release/` (e.g. `app-arm64-v8a-release.apk`).

Run the unit test suite with:

```bash
./gradlew testDebugUnitTest
```

## Credits & Upstream

- **PixelPlayerOSS** — maintained by [@lostf1sh](https://github.com/lostf1sh) ([PixelPlayerHQ/PixelPlayerOSS](https://github.com/PixelPlayerHQ/PixelPlayerOSS)).
- **PixelPlayer** — original app by [@theovilardo](https://github.com/theovilardo) ([PixelPlayerHQ/PixelPlayer](https://github.com/PixelPlayerHQ/PixelPlayer)).
- **PixelPlayer Extended** — maintained by [@casha-cashu](https://github.com/casha-cashu).

## License

Licensed under the **GNU General Public License v3.0** (`GPLv3`). See [LICENSE](LICENSE) for details.
