<div align="center">

# HyperGlow CN+

Animated lock screen and always-on display lyrics for HyperOS 3 and 4, with support for Chinese music apps.
HyperOS 3 / 4 的锁屏与息屏（AOD）歌词动画，支持国内音乐软件。

<p>
  <a href="https://github.com/aodianjun/com.aodianjun.hyperglow.cnplus/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg" alt="License GPL-3.0"/></a>
  <a href="https://android.com"><img src="https://img.shields.io/badge/Android-13.0%20--%2017-3DDC84.svg" alt="Android Support"/></a>
  <a href="https://github.com/compose-miuix-ui/miuix"><img src="https://img.shields.io/badge/UI--Framework-Miuix--Compose-0084FF.svg" alt="Miuix UI"/></a>
  <a href="https://github.com/libxposed/api"><img src="https://img.shields.io/badge/Hook--Framework-libxposed%20102-purple.svg" alt="libxposed"/></a>
  <a href="https://modules.lsposed.org/module/com.aodianjun.hyperglow.cnplus"><img src="https://img.shields.io/github/downloads/Xposed-Modules-Repo/com.aodianjun.hyperglow.cnplus/total?style=flat&color=orange" alt="Downloads"/></a>
</p>

<p>
  <a href="https://qm.qq.com/q/qZN8paJoFq"><img src="https://img.shields.io/badge/QQ%20%E4%BA%A4%E6%B5%81%E7%BE%A4-0084FF?style=flat&logo=qq&logoColor=white" alt="QQ Group"/></a>
</p>

<p>
  <b>蝴蝶 · 洛天依 Official</b> —— 锁屏 / 息屏 AOD / 横屏 AOD<br/>
  <img src="docs/demos/butterfly-lockscreen.gif" width="230" alt="蝴蝶 · 锁屏逐字歌词"/>
  <img src="docs/demos/butterfly-aod.gif" width="230" alt="蝴蝶 · 息屏 AOD 逐字歌词"/>
  <img src="docs/demos/butterfly-landscape.gif" width="230" alt="蝴蝶 · 横屏 AOD 全屏化居中"/>
</p>

<p>
  <b>Take Me Hand · DAISHI DANCE</b> —— 锁屏 / 息屏 AOD / 横屏 AOD<br/>
  <img src="docs/demos/take-me-hand-lockscreen.gif" width="230" alt="Take Me Hand · 锁屏逐字歌词"/>
  <img src="docs/demos/take-me-hand-aod.gif" width="230" alt="Take Me Hand · 息屏 AOD 逐字歌词"/>
  <img src="docs/demos/take-me-hand-landscape.gif" width="230" alt="Take Me Hand · 横屏 AOD 全屏化居中"/>
</p>


Requires root and LSPosed, plus a lyrics source (the built-in HMC online lookup with notification access, a signed Official Provider Pack, [Spicy EX](https://github.com/amarinne/spicy-ex), [Lyricon](https://github.com/tomakino/lyricon) — standalone Central optional, CN+ embeds Central — [SuperLyric](https://github.com/HChenX/SuperLyric) or [LyricInfo](https://github.com/limczhh/LyricInfo)).
需要 root 与 LSPosed，并准备一个歌词源（内置 HMC 在线取词并授予通知使用权、已签名的官方 Provider Pack、[Spicy EX](https://github.com/amarinne/spicy-ex)、[Lyricon](https://github.com/tomakino/lyricon)（独立 Central 可选，CN+ 已内嵌 Central）、[SuperLyric](https://github.com/HChenX/SuperLyric) 或 [LyricInfo](https://github.com/limczhh/LyricInfo)）。

</div>

---

# English / 英文

## Features

- Lyrics on the HyperOS lock screen and AOD from multiple sources:
  - **Spicy EX** (Spotify, international).
  - **Lyricon** (popular Chinese music apps — QQ Music, NetEase Cloud Music, Kugou, etc.): standalone Central is optional; CN+ embeds Lyricon Central and yields to an active standalone Central when present, so existing Lyricon Provider modules keep working without installing the standalone Central app.
  - **Official Provider Packs**: signed ZIP packs (Ed25519 signature plus per-DEX SHA-256 manifest checks) loaded into target music-app processes through LSPosed `onPackageLoaded`; install, enable/disable or delete them in **Settings → Other settings → Official Provider Packs**, with LSPosed scope diagnostics and requests. Pack hooks are owned by the module host and uncaught exceptions in the target process are recorded in the module log. Official HLE-Providers packs (`.hlp`) are compatible and can be downloaded or updated in-app under **Official Provider Packs (HLE)** (or installed from a local `.hlp`/`.zip`); packs stay distributed separately by their publisher. See [`docs/PROVIDER_PACKS.md`](docs/PROVIDER_PACKS.md).
  - **SuperLyric** (active-line push via Binder, works with many music apps).
  - **LyricInfo** (injects elrc/lrc lyrics into the media session metadata of supported apps).
  - **Built-in HMC source** (HyperMusicCover's online lookup chain — NetEase, QQ Music, Kuwo, KuGou, LRCLIB, AMLL/TTML Hub and local files; requires notification access). Lookup results are persisted in a SQLite cache (7-day TTL, default limit 100 entries, configurable 10–1000, LRU eviction); **Settings → Other settings → Online lyric cache** shows entries, usage and hit counts, supports single-entry deletion, clear-all and limit selection (20/50/100/200/500). The first two catalogues in the player-specific order are queried in parallel; a word-timed answer beats a line-timed one and same-kind results prefer the earlier catalogue in that order.
- Line-, word- and syllable-synchronized karaoke, including the **BetterLyrics** word animation
  preset (long syllables light up and scale up with a glow, unplayed syllables sink and rise as
  they are sung) and per-word karaoke for the auxiliary line.
- Preferred lyrics provider with automatic failover: pick which source feeds lyrics; if its
  position stalls for 10 s, or drifts ≥5 s from the player for 5 s, another connected and
  healthy source takes over for 60 s. A developer option can force a single provider instead.
- Pure music recognition: instrumental tracks — including songs whose source reports zero
  lines — show a placeholder at the lyric position. The text is configurable, and the lock
  screen and AOD switch independently.
- Duet & harmony lyrics: when a second singing line overlaps the main one, both are drawn side by
  side, each with its own word-by-word sweep — with optional (男)/(女)/(合) side detection and
  section-marker stripping. Harmony/backing vocals use an independent auxiliary lane, so real
  duet, harmony, translation and transliteration can coexist; parenthetical harmony embedded in a
  main line is extracted to the auxiliary lane, while same-text echoes and duplicate lines are
  filtered out.
- Auxiliary text: select transliteration, translation and harmony independently for the lock
  screen and AOD; an optional second lyric line can render as auxiliary text (four-row layout)
  with per-line word-by-word effects.
- Main-lyric adaptive size: scale the main lyric by character count and measured width to fit the
  configured lyric line count (or a single line in Clip mode), with an adjustable 50%–200% size
  range and orphan-line avoidance so a wrapped line never ends with just one character.
- Song info and artwork: choose and order title/artist/album, set a per-slot separator, and show
  the current track's album art (square, or circular with rotation).
- Lyric fonts: built-in fonts, imported custom fonts, and "Follow system" — a MiSans
  variable-font instance built from HyperOS's weight tiers, text-size grade and the system
  font-weight slider so lyrics match the system UI.
- Per-document lyric time offset (±5 s in 50 ms steps), applied to line selection and the
  word-by-word sweep alike.
- Transliteration, translation and romaji where the source provides them (Spicy EX Full,
  Lyricon, LyricInfo translation/romaji lanes).
- Configurable line-transition animations: 30 built-in exit/enter presets (fade, slide, zoom,
  flip, rotate, etc.) plus an Auto mode that follows the lyric source, with Slowest/Slow/Normal/Fast/Fastest
  speed tiers.
- Custom word effects: built-in presets plus importable word-effect packs — a declarative DSL or
  a sandboxed bytecode program (gradients, shadows, strokes, paths, sprites and per-word layout) —
  with per-row text keys, stickers and built-in decorations. The bundled
  [Word Effect Studio](https://aodianjun.github.io/word-effect-studio/) (source in
  `tools/word-effect-editor/`) runs in the browser and adds Motion orchestration (14 presets,
  effect layers, manual per-word placement, stickers) plus pack export/import. See
  [`docs/WORD_EFFECT_PACKS.md`](docs/WORD_EFFECT_PACKS.md) and
  [`docs/MOTION_EDITOR.md`](docs/MOTION_EDITOR.md).
- Music spectrum: an optional rhythm visual behind or below the lyrics. The default source
  synthesizes a rhythm from playback state only and never captures audio; optionally switch to a
  privileged SystemUI loopback (LSPosed, no recording permission) or MediaProjection capture.
  Bar/mirror/line styles, separate colour, opacity, height, Y offset and an in-frame background
  layer. On AOD the spectrum can also carry a music progress bar (along the baseline for
  bars/line, along the centre axis for mirror): played bars and mirror columns highlight, and
  the line style highlights the played segment with an outer glow on a smooth curve.
- HyperLyric-compatible plugins, with an in-app lyric-enhancement section (plugin settings),
  per-song computed-result cache and a cache-management page; the plugin chain covers every
  lyrics source, full-song and line-by-line alike. Six official plugins ship as separate ZIPs
  from the [`plugins` release](https://github.com/Xposed-Modules-Repo/com.aodianjun.hyperglow.cnplus/releases/tag/plugins):
  **lyricfetch** (online lyrics: NetEase word-level, QQ, LRCLIB), **scriptconvert**
  (Simplified ⇄ Traditional), **amll-ttml** (AMLL TTML word-level lyrics with duet, harmony and
  translation), **ai-translation** (any OpenAI-compatible endpoint), **ai-translation-words**
  (word-level translation aligned to the source word timing) and **animation** (decoration
  animations: glow, particles, ripples, spectrum bars, floating notes, word waves). Plugins can
  be installed from a local ZIP or downloaded and updated in-app.

- AOD clock placement, anchored clock positioning and burn-in movement.
- AOD lyrics rotate with the device (landscape/reverse), optionally hiding the stock AOD
  content in landscape.
- Landscape full-screen lyrics, centred on the display with a configurable safe-area inset.
- Lock-screen layout: position the lyrics above or below the media card, and optionally pin
  them below the media card so incoming notifications move down instead; choose between the
  original single-line-focus card, the multi-line lyric stack and the embedded media card.
- Embedded media-card lyrics: draw the lyrics inside the system media card while the cover,
  title/artist, progress bar and playback controls stay native; "Show progress bar" and
  "Show playback controls" toggles; the card dims against its actual brightness and lyric
  colours invert automatically.
- Lock-screen multi-line stack (HMC): 0–5 sung lines above and unsung lines below, active-line
  vertical position (10%–90%), line spacing, overall/active/inactive text scale, text shadow,
  distance-based blur with configurable start line and strength, background blur (API 37) and
  automatic background dimming.
- Lock-screen enhancements (HyperMusicCover): clock collapse while lyrics are visible, unified
  music/notification capsule, island drag gestures, media-card title tap, hide fingerprint
  pattern, block lock-screen customization and raise-to-AOD.
- Lockscreen lyric-card materials: Gaussian blur, highlight glass, liquid glass and soft glass,
  with an optional HDR-style highlight; card colour and opacity stay configurable.
- Full HyperIsland-style material tuning for the lyric card: blur, edge width, refraction,
  highlight/shadow, light direction and dispersion for glass; soft-light, refraction, shape-edge
  and background controls for soft glass; plus a blend colour/opacity and highlight switch.
  Background saturation/brightness apply to the static-wallpaper fallback only — the OS4 live blur
  is composited by SurfaceFlinger and cannot be colour-graded per pixel.
- Appearance settings: theme colour (default/dynamic/custom), background image with dimming and
  blur, glass top bar, cards and navigation with Gaussian blur, highlight glass, liquid glass and
  soft glass materials plus an HDR-highlight option, full per-material tuning (blur strength,
  edge/refraction/highlight/shadow/light direction/dispersion, soft-glass lighting/refraction/
  background, blend colour and opacity), text colour and font, transparency for the AOD lyric
  palette. The lyric appearance editor uses a collapsible Miuix navigation rail whose section
  groups follow the current page (AOD single page, lock-screen original card page and lock-screen
  multi-line page), button-style toggles, split content groups and a material fine-tuning subpage.
- Global settings search: search across status, settings, app appearance and about entries with
  grouped results and row-level scroll-to targets, including multi-line lyrics, adaptive lyric
  size, lockscreen enhancements and per-page lyric-style switching.
- AOD brightness boost, a render frame-rate cap, content-aware frame pacing (static content
  pulses, line sweeps at ~24 fps, continuous word effects), a 30 fps tier, and a power-saving
  frame-drop toggle for hot or low-battery states.
- Keep AOD active while lyrics are visible (configurable duration, up to indefinite).
- Keep the lock screen awake while music is playing.
- Raise to show AOD instead of the full lock screen.
- Built-in diagnostics (guided capture, locally generated report ready for a GitHub issue)
  and settings backup/restore.
- Permission status page: notification permission, notification access (needed for song artwork
  and media-session lyric sources, with a one-tap jump to the system settings), lyric foreground
  service, battery optimisation and root.
- Per-generation platform handling: the HyperOS version is parsed from the system version string
  (e.g. 4.0.6), driving generation-specific behaviour such as the writable font-cache location
  when SystemUI runs under its own app uid on HyperOS 4.0.6+.

## Config presets and cloud sharing

The config preset page snapshots the whole configuration — lyrics appearance, AOD/lockscreen
behaviour, app appearance, lyric source, interface/navigation, diagnostics, plugin settings and
every section added in later versions — into named presets. Sections are discovered from the
backup envelope instead of a fixed list, so new settings keys are captured, uploaded and
round-tripped automatically. Every card shows a colour preview of the preset, and the detail page
renders the real lyrics preview plus a per-key change list before applying.

- **Local presets** stay on the device and are not included in config backups.
- Sections the current app version does not recognise yet are preserved verbatim and labelled
  “new in a newer version”; a newer app applies them from the same preset.
- The six former appearance presets (Classic Dark, Warm Gold, Ice Blue, Sakura, Mint, Showcase)
  are now published as curated cloud presets under [`presets/`](presets/README.md); the old
  in-app “preset packs” entry has been removed.
- **Cloud presets** are read anonymously from a public GitHub release (`presets` tag,
  `presets.json` asset) and cached for offline use; browsing and applying them needs no token.
- Applying a cloud preset writes the selected sections directly into the app settings. Plugin
  settings are unchecked by default because they can contain API keys.
- A successful anonymous upload is remembered on this device: the cloud card gets a “Mine” badge,
  the matching local preset gets a “Published” badge, and the cloud detail page can **overwrite
  it with the current settings** or **delete it**. Anonymous ownership is a **device signature**:
  the app reads a stable device code through root, hashes it on the device (SHA-256) and the hub
  signs that hash with a server-side secret (HMAC-SHA256, `DEVICE_SIGNATURE_SECRET`). The
  signature stays the same while the device code does not change and survives app updates; entries
  uploaded by older versions are migrated to it on their next update. Anonymous upload and delete
  need root — without a device code the app asks for the device signature and stops.
- **Anonymous upload security**: payloads are scanned by a **private validator**. The public hub
  keeps only the protocol, device signatures and the ban list, and calls the validator
  (`PRESET_VALIDATOR_URL` + `PRESET_VALIDATOR_TOKEN`) before writing. A rejected payload is not
  written and the device signature is added to `bannedSignatures` in the cloud manifest, so the
  same device is refused from then on (`device_banned`). If the validator is unreachable the
  upload is rejected without banning the device. The preset JSON is also value-scanned on the
  device itself.
- **Uploading** either uses a fine-grained GitHub token with `Contents: Read and write`
  (Cloud settings; the token path is trusted and can overwrite or delete any cloud preset), or a
  self-hosted anonymous hub: deploy [`tools/preset-hub-worker`](tools/preset-hub-worker/README.md)
  (needs `GITHUB_TOKEN`, `DEVICE_SIGNATURE_SECRET`, `PRESET_VALIDATOR_URL`,
  `PRESET_VALIDATOR_TOKEN`), put its root URL into *Cloud settings → Anonymous upload URL*, and
  this device no longer needs a GitHub token.
- A second anonymous hub can run on **EdgeOne Pages** from
  [`tools/preset-hub-edgeone`](tools/preset-hub-edgeone/README.md) with the same validator
  settings. Put its root URL into *Cloud settings → Backup anonymous upload URL*; the app
  automatically falls back to it when the primary hub is unreachable. Both hubs write the same
  GitHub release, so the cloud list never forks.

## Requirements

- Rooted HyperOS 3 or 4.
- [LSPosed](https://github.com/LSPosed/LSPosed).
- At least one lyrics source:
  - Built-in HMC online lookup (enable HyperGlow's notification access; no external provider module needed).
  - A signed Official Provider Pack: download HLE-compatible packs in **Settings → Other settings → Official Provider Packs**, or install a local `.hlp`/`.zip` (packs are distributed separately; see [`docs/PROVIDER_PACKS.md`](docs/PROVIDER_PACKS.md)).
  - Spotify with Spicy EX Lite or Full (**Publish lyrics to HyperGlow** enabled).
  - A Chinese music app with Lyricon. A standalone [Lyricon](https://github.com/tomakino/lyricon) Central is optional: CN+ embeds Lyricon Central and yields to an active standalone Central; existing Lyricon Provider modules work either way.
  - [SuperLyric](https://github.com/HChenX/SuperLyric) active in the system service.
  - [LyricInfo](https://github.com/limczhh/LyricInfo) active in the music app, plus notification access for HyperGlow.

## Install

APK from [Releases](https://github.com/aodianjun/com.aodianjun.hyperglow.cnplus/releases).

> [!TIP]
> Also available on the [LSPosed Modules Repository](https://modules.lsposed.org) under
> **HyperGlow CN+** (`com.aodianjun.hyperglow.cnplus`), which tracks each release automatically.

> [!TIP]
> Optional plugins (online lyrics lookup, Simplified ⇄ Traditional conversion, AMLL TTML
> word-level lyrics, AI translation, word-level translation and decoration animations) are
> distributed as separate ZIPs on the
> [`plugins` release](https://github.com/Xposed-Modules-Repo/com.aodianjun.hyperglow.cnplus/releases/tag/plugins).
> The plugin management page can download and update them in-app, or install from a local ZIP.

> [!IMPORTANT]
> After updating the module APK, restart System UI (the refresh button on the home page, or reboot)
> before judging appearance changes. System UI keeps running the previous module classes until it
> restarts; an old validator can reject a newer config payload and temporarily fall back to default
> styles. The saved configuration is not lost.

1. Enable HyperGlow in LSPosed.
2. Enable your lyrics source:
   - **Built-in HMC source**: grant HyperGlow notification access; choose HMC as the lyric source in HyperGlow. Manage the persistent lookup cache in **Settings → Other settings → Online lyric cache**.
   - **Official Provider Pack**: open **Settings → Other settings → Official Provider Packs**, download a pack from the HLE-compatible catalog (or install a local `.hlp`/`.zip`), enable it, and confirm the requested LSPosed scope for the target music app (restart that music app after enabling).
   - **Spotify**: enable Spicy EX for Spotify in LSPosed, then enable **Publish lyrics to HyperGlow** in Spicy EX.
   - **Chinese music apps**: enable your Lyricon Provider for the music app in LSPosed. A standalone [Lyricon](https://github.com/tomakino/lyricon) Central is optional — CN+ embeds Central and yields to an active standalone Central.
   - **SuperLyric**: enable [SuperLyric](https://github.com/HChenX/SuperLyric) in LSPosed.
   - **LyricInfo**: enable [LyricInfo](https://github.com/limczhh/LyricInfo) for the music app in LSPosed, and grant HyperGlow notification access.
3. Set HyperGlow battery usage to **No restrictions**.
4. For the SystemUI loopback spectrum source, add **SystemUI**, the Xiaomi AOD process (if
   present) and the **system framework** to HyperGlow's LSPosed scope. The default rhythm
   source and MediaProjection capture need no extra scope.

> [!NOTE]
> Tested on Redmi K80 Pro.
> Will eat battery.
> `Raise to show AOD` requires the system **Raise to wake** option enabled.

> [!TIP]
> If lyrics, the capability report or AOD behavior look wrong, check [FAQ.md](FAQ.md) first.

## Build

JDK 21 and an Android SDK are required. No credentials or accounts are needed — every dependency
resolves from Google's Maven repository and Maven Central.

```sh
JAVA_HOME=/path/to/jdk21 ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

That produces an installable debug APK under `app/build/outputs/apk/debug/`. Released builds are
signed with a private key that is not in this repository, so a build from source will not share the
signing lineage of the published releases: installing your own build over a release requires
uninstalling first, and the LSPosed module has to be re-enabled afterwards.

## Contributing

Read the specs in [`docs/`](docs/) before changing behavior — `ARCHITECTURE.md` for process
boundaries and trust, `LOCKSCREEN_AOD_BEHAVIOR_SPEC.md` for lockscreen/AOD visibility, lifetime, and
power rules, `PROVIDER_PACKS.md` for signed provider packs and target-process loading,
`WORD_EFFECT_PACKS.md` / `WORD_EFFECT_PROGRAM_API.md` for effect packs, `MOTION_EDITOR.md`
for the editor, `SPECTRUM_CONTRACT.md` for the spectrum pipeline, and `STYLE_GUIDE.md` for conventions.
They are the contract; code that contradicts them is a bug even when it works.

This repository is generated from a private working repository, so a few things are worth knowing
before opening a pull request:

- Changes are limited to what exists here. A pull request that adds files outside this tree cannot
  be integrated as written.
- `README.md`, `FAQ.md`, and `.gitignore` are generated. Edits to them are lost; raise the change in
  an issue instead.
- Every accepted change is verified on the maintainer's device before release. Unit tests passing is
  necessary, not sufficient — anything touching SystemUI hooks, AOD power, or geometry needs
  hardware verification that cannot run in CI.
- Large or architectural changes are worth discussing in an issue first, so the design can be
  checked against the specs before you build it.

## Acknowledgements

- [amarinne/hyperglow](https://github.com/amarinne/hyperglow) — the upstream project this
  repackaged CN+ fork is based on.
- [zyl6932/HyperMusicCover](https://github.com/zyl6932/HyperMusicCover) — the lock-screen island
  runtime, multi-line lyric stack, lyrics lookup/parsing chain and related lock-screen
  enhancements ported into the HMC package (AGPL-3.0; see [NOTICE](NOTICE)).
- [Askt-clot/HyperAlive](https://github.com/Askt-clot/HyperAlive) — the HyperOS 4 AOD keep-alive
  and lockscreen ↔ AOD transition approach (display-hold seam, Doze/display-state linkage and
  suppression of the native wallpaper fade / black-layer animation while sleeping); referenced
  for the transition hooks and reimplemented in HyperGlow (MIT).
- [limczhh/HyperLyric](https://github.com/limczhh/HyperLyric) — the referenced project HyperGlow
  adapts code from, which this fork inherits.
- [juren233/HyperLyrics-Enhanced](https://github.com/juren233/HyperLyrics-Enhanced) — Provider Pack
  format/host boundary, embedded-Central host pattern, cross-source race selection, and the API v3
  Provider host compatibility layer (`com.juren233.hyperlyricsenhanced.provider`, ported from
  8.5.0) reference and adaptation (GPL-3.0; adapted files retain their original Apache-2.0 notices
  where applicable).
- [juren233/HLE-Providers](https://github.com/juren233/HLE-Providers) — the official HLE-compatible
  Provider Pack catalog, release metadata and Ed25519 signature-verification public key used by the
  in-app official catalog download (Apache-2.0); packs remain distributed separately by their
  publisher and are not bundled with this repository.
- [1812z/HyperIsland](https://github.com/1812z/HyperIsland) — the configuration-preset data model
  (per-section snapshots, local/cloud presets, upload/review flow), the anonymous-hub concept
  referenced by HyperGlow's preset page, and the material edge shader / material-tuning parameter
  set adapted for the lyric card (MIT). See [NOTICE](NOTICE).
- [Andrea-lyz/ColorOS-Live-Lyrics-Bridge](https://github.com/Andrea-lyz/ColorOS-Live-Lyrics-Bridge) —
  several hardening pieces in the lyric ingestion path (translation lane alignment, word-timing
  repair, text sanitization, opening-metadata cleanup) are adapted from its implementation.
- [amll-dev/applemusic-like-lyrics](https://github.com/amll-dev/applemusic-like-lyrics) — the
  lyric timeline-normalization pass (word-timing alignment, overlap arbitration) follows ideas
  and thresholds published by AMLL; ideas and thresholds only, no code from its AGPL codebase
  is used.
- [jayfunc/BetterLyrics](https://github.com/jayfunc/BetterLyrics) — the word-by-word playback
  effects of the `BetterLyrics` word-animation preset (long-syllable scale and glow, the sink and
  rise float rhythm of unplayed vs. sung syllables, per-word-block highlight timing) follow its
  LyricsAnimator / LyricsEffectSettings thresholds and feel; ideas and parameters only, no code
  from its GPL-3.0 C#/Win2D codebase is used.
- [leset0ng/hyperwave](https://github.com/leset0ng/hyperwave) — the SystemUI privileged loopback
  capture path used by the music spectrum (AudioPolicy / AudioMix registration and the
  AudioRecord sink) is adapted from HyperWave, licensed under Apache-2.0. See [NOTICE](NOTICE).
- [hyper-instrument/hyper-spectrum](https://github.com/hyper-instrument/hyper-spectrum) — the
  spectrum contract follows its engineering principles (versioned contract, deterministic
  pipeline, fail-closed boundaries); no audio capture or visualization code is used.
- [LuckyPray/DexKit](https://github.com/LuckyPray/DexKit) — runtime Dex symbol resolution behind
  the capability probes.
- [miuix](https://github.com/compose-miuix-ui/miuix) — the Compose UI library the entire settings
  interface is built with.
- The lyrics sources that make this possible:
  [Spicy EX](https://github.com/amarinne/spicy-ex), [Lyricon](https://github.com/tomakino/lyricon),
  [SuperLyric](https://github.com/HChenX/SuperLyric), and
  [LyricInfo](https://github.com/limczhh/LyricInfo).
- [LSPosed](https://github.com/LSPosed/LSPosed) and libxposed for the Xposed runtime.

## License

[GPL-3.0](LICENSE). See [NOTICE](NOTICE).

---

# 中文 / Chinese

## 功能特性

- 通过多种来源在 HyperOS 锁屏与 AOD 上显示歌词：
  - **Spicy EX**（国际版，Spotify）。
  - **Lyricon**（热门国内音乐软件 —— QQ音乐、网易云音乐、酷狗音乐等）：独立 Central 可选；CN+ 已内嵌 Lyricon Central，检测到活跃的独立 Central 时会退让，现有 Lyricon Provider 模块无需另装独立 Central 即可使用。
  - **官方 Provider Pack**：已签名 ZIP 包（Ed25519 签名 + 逐 DEX SHA-256 清单校验），经 LSPosed `onPackageLoaded` 载入目标音乐软件进程；可在 **设置 → 其他设置 → 官方 Provider 插件** 中安装、启停或删除，并查看/请求缺失的 LSPosed 作用域。Pack 的 Hook 全部由模块宿主代理，目标进程未捕获异常会记入模块日志。兼容 HLE-Providers 官方签名目录：在 **官方 Provider Pack（HLE 兼容）** 中可直接下载/更新（也可安装本地 `.hlp`/`.zip`）；Pack 仍由发布方单独分发，不随本仓库/安装包附带。详见 [`docs/PROVIDER_PACKS.md`](docs/PROVIDER_PACKS.md)。
  - **SuperLyric**（通过 Binder 实时推送当前歌词行，支持众多音乐软件）。
  - **LyricInfo**（向受支持应用的媒体会话元数据注入 elrc/lrc 歌词）。
  - **内置 HMC 在线取词**（HyperMusicCover 的在线歌词链路 —— 网易云、QQ 音乐、酷我、酷狗、LRCLIB、AMLL/TTML Hub 与本地歌词文件；需要通知使用权）。取词结果持久化到 SQLite 缓存（7 天过期、默认上限 100 条、可调 10–1000 条、按最久未用淘汰）；**设置 → 其他设置 → 在线歌词缓存** 可查看条目、占用与命中次数，支持单条删除、清空全部及选择上限（20/50/100/200/500）。按播放器专属顺序的前两个来源会并行探测，逐字歌词优先于逐行，同为逐字或同为逐行时优先顺序靠前的来源。
- 支持逐行、逐词、逐音节同步的卡拉OK，含 **BetterLyrics** 逐字动画档（长音节整块亮起并放大、带辉光；未唱字下沉、唱到后上浮）与辅助行的逐字效果。
- 首选歌词源与自动换源：可指定由哪个源供词；该源播放位置连续 10 秒不动，或与播放器推算位置偏差 ≥5 秒且持续 5 秒时，自动切换到另一个已连接、健康且在播的源并降级原源 60 秒。开发者选项可改为强制只用指定源。
- 纯音乐识别：纯音乐（含歌词源报告零行的歌曲）在歌词位置显示占位文案，文案可自定义，锁屏与息屏各自独立开关。
- 对唱与和声歌词：与主行重叠的第二条唱词行并排显示、各画各的逐字扫光，可选自动识别（男）/（女）/（合）并剥离段落标记。和声/伴唱现在走独立辅助文字车道，可与真并发对唱、翻译、转写同时显示；主行括号内的和声文本会自动提取到辅助车道，同文回声与重复行会被过滤。
- 辅助文字：转写、翻译与和声可按需多选，锁屏与息屏各自独立；可选的第二行歌词以辅助文字形态绘制（四行呈现），并支持辅助文字逐字效果。
- 主歌词自适应大小：按歌词字数与实测宽度自动缩放主歌词，使其适配「歌词行数」设定（Clip 档固定单行）；字号范围可在 50%–200% 内调整，并自动避免「一行排满、下一行只剩一个字」的孤字排版。
- 歌曲信息与歌曲图片：歌名/歌手/专辑可选可排序、分隔符逐槽设置，并可显示当前曲目的专辑图（方形，或可旋转的圆形）。
- 歌词字体：内置字体、导入的自定义字体，以及「跟随系统」—— 按 HyperOS 的字重档位、文字大小档与系统「字重」滑块取 MiSans 可变字体实例，观感与系统界面一致。
- 文档级歌词时间偏移（±5 秒、50ms 档），选行与逐字扫光一并生效。
- 音译、翻译与罗马音随歌词源提供（Spicy EX Full、Lyricon、LyricInfo 的翻译/罗马音 lane）。
- 可配置的换行动画：内置 30 种退场/进场预设（淡入淡出、滑动、缩放、翻转、旋转等），另有跟随歌词源的 Auto 档，速率支持 Slowest/Slow/Normal/Fast/Fastest 五档。
- 自定义单词效果：内置预设之外可导入单词效果包 —— 声明式 DSL 或沙箱字节码程序（渐变、阴影、描边、路径、贴纸与逐词排版），支持整行文本键、贴纸和内置装饰素材。[Word Effect Studio](https://aodianjun.github.io/word-effect-studio/)（源码在 `tools/word-effect-editor/`）在浏览器中运行，含 Motion 编排（14 个预设、效果层、手动逐词摆放、贴纸）与效果包导出/导入。详见 [`docs/WORD_EFFECT_PACKS.md`](docs/WORD_EFFECT_PACKS.md) 与 [`docs/MOTION_EDITOR.md`](docs/MOTION_EDITOR.md)。
- 音乐频谱：可选的歌词律动视觉，绘制在歌词框内或下方。默认数据源只依据播放状态合成律动，不采集音频；可切换 SystemUI 特权回环（LSPosed，无需录音授权）或 MediaProjection 系统回放捕获。支持柱状/镜像/曲线样式、独立配色、不透明度、高度、Y 轴偏移与框内背景层；息屏频谱可叠加音乐进度条（柱状/曲线沿底部基线，镜像沿中轴）：已播柱高亮，曲线样式已播段高亮并带外发光、采用平滑曲线。
- HyperLyric 兼容插件，应用内提供「歌词增强」（插件设置）板块、按曲目缓存插件计算结果与缓存管理页；插件链覆盖全部歌词源（整首与逐行皆可）。六个官方插件以独立 ZIP 从 [`plugins` 发行](https://github.com/Xposed-Modules-Repo/com.aodianjun.hyperglow.cnplus/releases/tag/plugins) 下载：**lyricfetch**（在线取词：网易云逐字 / QQ / LRCLIB）、**scriptconvert**（简 ⇄ 繁）、**amll-ttml**（AMLL TTML 逐字歌词，含对唱/和声/翻译）、**ai-translation**（任意 OpenAI 兼容接口）、**ai-translation-words**（AI 逐字翻译：把译文按原词的逐字时间对齐成词级片段）、**animation**（歌词装饰动画：呼吸光晕 / 粒子 / 涟漪 / 频谱条 / 漂浮音符 / 逐词波浪）。插件既可从本地 ZIP 安装，也可在应用内下载与更新。

- AOD 时钟位置、锚定式时钟定位与防烧屏位移。
- AOD 歌词跟随设备横竖屏旋转（横屏/反向横屏），可选隐藏横屏下的系统息屏内容。
- 横屏全屏歌词：整块在屏幕上居中，并可设置安全区内边距。
- 锁屏布局：歌词块可定位到媒体卡上方或下方；可选把歌词固定在媒体卡下方，通知顺延下移；支持原版单行聚焦歌词卡、多行歌词栈与内嵌媒体卡三种锁屏样式。
- 内嵌媒体卡歌词：歌词直接绘制在系统媒体卡内，封面、歌名/歌手、进度条与播放控制按钮保持系统原生；提供「显示进度条」「显示播放控制按钮」开关，卡片按实际亮度自动压暗、歌词颜色自动反转。
- 锁屏多行歌词栈（HMC）：上方已唱行数、下方未唱行数均支持 0–5 行，在唱歌词纵向位置 10%–90%，行间距，整体/在唱/已唱未唱字号，文字投影，远处歌词距离虚化（可调起始行与强度），API 37 背景虚化与自动背景压暗。
- 锁屏增强（HyperMusicCover）：歌词显示时时钟收缩、统一媒体/通知胶囊、岛上拉/下拉手势、媒体卡标题点击、隐藏指纹图案、阻止锁屏自定义、拿起显示 AOD。
- 锁屏歌词卡片材质：高斯模糊、高光玻璃、液态玻璃、柔光玻璃，可选 HDR 风格高光；卡片颜色与透明度仍可调。
- 锁屏卡片完整材质调节（对齐 HyperIsland 材质页）：玻璃组的模糊、边缘宽度、折射、高光/暗边、光源方向、色散；柔光组的柔光、折射、轮廓边缘与背景调节；以及混色颜色/不透明度与高光开关。背景饱和度/亮度只作用于静态壁纸回落路径——OS4 实时模糊由 SurfaceFlinger 合成，不能逐像素改色。
- 外观设置：主题色（默认/动态取色/自定义）、背景图与压暗/模糊、顶栏/卡片/导航的玻璃材质（高斯模糊、高光玻璃、液态玻璃、柔光玻璃）与 HDR 高光开关、完整材质调节（模糊强度、边缘/折射/高光/暗边/光源方向/色散，柔光组光照/折射/背景，混色颜色与不透明度）、文字颜色与字体、AOD 歌词调色板透明度。歌词外观编辑器使用可收起的 Miuix 左侧导航栏，导航分组会随当前页面变化（息屏单页、锁屏原版页、锁屏多行页），并提供按钮式开关、拆分后的内容分组与材质微调子页。
- 全局设置搜索：覆盖状态、设置、应用外观与关于页条目，支持分组展示与行级滚动定位；已补齐多行歌词、主歌词自适应大小、锁屏增强开关及锁屏样式分页切换等索引。
- 配置预设：把整套设置存成本地快照；支持从 GitHub Release 拉取云端预设（匿名可读），应用前可看卡片大预览与详情实时预览，也可通过自部署的匿名 Hub（`tools/preset-hub-worker`）上传，不需要 GitHub Token。入口在首页状态页歌词预览上方，以及「配置备份」区。
- AOD 亮度增强、渲染刷新率上限、内容感知帧率（静态内容短脉冲、行级扫光约 24fps、逐字效果保持连续）、30fps 档，以及发热/低电量时的省电降帧开关。
- 歌词显示时保持 AOD 常亮（时长可配置，最长不限）。
- 播放音乐时保持锁屏常亮。
- 拿起手机显示 AOD 而非完整锁屏。
- 内置诊断（引导采集、本地生成报告并可一键组装 GitHub issue）与设置备份/恢复。
- 权限状态：通知权限、通知使用权（歌曲图片与基于媒体会话的歌词源所需，未授予可一键跳转系统设置）、歌词前台服务、电池优化与 Root。
- 按系统代际分流：解析系统版本串（如 4.0.6），按代际执行对应逻辑，例如 HyperOS 4.0.6 起 SystemUI 独立 uid 时字体副本改用可写的缓存目录。

## 配置预设与云端共享

配置预设页把整套设置（歌词外观、息屏/锁屏行为、应用外观、歌词源、界面/导航、诊断、插件设置，以及以后新增的每一个分节）存成命名快照。分节直接从配置备份信封推导，不靠固定清单，所以新增的设置键会自动被捕获、上传并随预设往返。列表卡片带配色缩略预览，详情页是实时歌词预览 + 逐项变更清单，确认后再应用。

- **本地预设**只存在本机，不写进配置备份。
- 当前版本还不认识的分节会原样保留，界面标为「新增设置」；更新版本的应用可以直接从同一条预设里应用它。
- 原先内置的六套外观预设（经典暗夜、暖金辉光、冰蓝夜色、樱花甜心、薄荷清新、全开体验）已迁移为 [`presets/`](presets/README.md) 下的云端预设，旧的「预设包」入口已移除。
- **云端预设**从公开的 GitHub Release（`presets` 标签、`presets.json` 资产）匿名读取并本地缓存，浏览和应用都不需要 Token。
- 应用云端预设会直接把勾选的分节写进 App 设置；插件设置默认不勾选，避免把别人的 API Key 带进来。
- 匿名上传成功后，本机会记住这条云端 id：云端卡片显示「我的」，对应的本地预设显示「已发布」，云端详情页可以用**当前设置覆盖**或**删除**。匿名归属是**设备签名**：App 通过 root 读取稳定设备码，在本机做 SHA-256 后只把哈希发出去，Hub 再用服务端密钥（`DEVICE_SIGNATURE_SECRET`）对其做 HMAC-SHA256。设备码不变签名就不变，覆盖安装/更新 App 也不变；旧版上传的条目会在下一次更新时迁移到新签名。匿名上传和删除需要 root，取不到设备码时 App 会提示需要设备签名并中止。
- **匿名上传安全**：载荷由**私有验证器**扫描。公开 Hub 只保留协议、设备签名和封禁名单，写入前调用验证器（`PRESET_VALIDATOR_URL` + `PRESET_VALIDATOR_TOKEN`）；被判定恶意的载荷不会写入，同时把该设备签名记入云端清单的 `bannedSignatures`，此后该设备直接 `device_banned`；验证器不可用时拒绝上传但不封禁设备。App 端的预设 JSON 也会做值级扫描。
- **上传**有两种：在「云端设置」填一个 `Contents: Read and write` 的 GitHub fine-grained Token（Token 通道是可信的，可覆盖或删除任意云端预设）；或者部署 [`tools/preset-hub-worker`](tools/preset-hub-worker/README.md) 匿名 Hub（需要 `GITHUB_TOKEN`、`DEVICE_SIGNATURE_SECRET`、`PRESET_VALIDATOR_URL`、`PRESET_VALIDATOR_TOKEN`），把根地址填到「云端设置 → 匿名上传地址」，本机就完全不需要 GitHub Token。
- 还可以在 **EdgeOne Pages** 上部署第二套匿名 Hub（[`tools/preset-hub-edgeone`](tools/preset-hub-edgeone/README.md)，同一组验证器配置），把根地址填到「云端设置 → 备用匿名上传地址」；主 Hub 不可达时 App 会自动回退。两套 Hub 写的是同一个 GitHub Release，云端列表不会分叉。

## 环境要求

- 已 root 的 HyperOS 3 或 4。
- [LSPosed](https://github.com/LSPosed/LSPosed)。
- 至少一个歌词源：
  - 内置 HMC 在线取词（授予 HyperGlow 通知使用权即可，无需额外歌词提供者模块）。
  - 在 **设置 → 其他设置 → 官方 Provider 插件** 中下载 HLE 兼容官方 Pack，或安装本地已签名 `.hlp`/`.zip`（官方 Pack 单独分发，见 [`docs/PROVIDER_PACKS.md`](docs/PROVIDER_PACKS.md)）。
  - Spotify + Spicy EX Lite 或 Full（需开启 **将歌词发布到 HyperGlow**）。
  - 国内音乐软件 + Lyricon。独立 [Lyricon](https://github.com/tomakino/lyricon) Central 为可选项：CN+ 已内嵌 Lyricon Central，检测到活跃的独立 Central 时会退让；现有 Lyricon Provider 模块两种方式都能工作。
  - [SuperLyric](https://github.com/HChenX/SuperLyric)（在系统服务中启用）。
  - [LyricInfo](https://github.com/limczhh/LyricInfo)（在音乐软件中启用，并为 HyperGlow 授予通知使用权）。

## 安装

从 [Releases](https://github.com/aodianjun/com.aodianjun.hyperglow.cnplus/releases) 下载 APK。

> [!TIP]
> 也已在 [LSPosed 模块仓库](https://modules.lsposed.org)上架（**HyperGlow CN+**，包名
> `com.aodianjun.hyperglow.cnplus`），会自动同步每个新版本。

> [!TIP]
> 可选插件（在线取词、简 ⇄ 繁转换、AMLL TTML 逐字歌词、AI 翻译、AI 逐字翻译、装饰动画）以独立 ZIP
> 发布在 [`plugins` 发行](https://github.com/Xposed-Modules-Repo/com.aodianjun.hyperglow.cnplus/releases/tag/plugins)，
> 可在应用内「插件管理」页下载与更新，也可 **从本地 ZIP 安装**。

> [!IMPORTANT]
> 更新模块 APK 后请先重启系统界面（首页右上角刷新按钮，或重启手机）再判断外观变化。
> 系统界面在重启前仍运行旧模块类，旧校验器可能拒绝新配置并临时回落到默认样式；
> 已保存的配置不会丢失。

1. 在 LSPosed 中启用 HyperGlow。
2. 启用你的歌词源：
   - **内置 HMC 源**：为 HyperGlow 授予通知使用权，并在 HyperGlow 中把歌词源选为 HMC。可在 **设置 → 其他设置 → 在线歌词缓存** 管理持久缓存、上限与条目。
   - **官方 Provider Pack**：打开 **设置 → 其他设置 → 官方 Provider 插件**，在 HLE 兼容目录中下载（或安装本地 `.hlp`/`.zip`）并启用，按提示确认目标音乐软件的 LSPosed 作用域（启用后重启该音乐软件）。
   - **Spotify**：在 LSPosed 中为 Spotify 启用 Spicy EX，然后在 Spicy EX 中开启 **将歌词发布到 HyperGlow**。
   - **国内音乐软件**：在 LSPosed 中为音乐软件启用对应的 Lyricon Provider，独立 [Lyricon](https://github.com/tomakino/lyricon) Central 为可选项 —— CN+ 已内嵌 Central，检测到活跃的独立 Central 时会自动退让。
   - **SuperLyric**：在 LSPosed 中启用 [SuperLyric](https://github.com/HChenX/SuperLyric)。
   - **LyricInfo**：在 LSPosed 中为音乐软件启用 [LyricInfo](https://github.com/limczhh/LyricInfo)，并为 HyperGlow 授予通知使用权。
3. 将 HyperGlow 的电池使用设置为 **无限制**。
4. 若使用「系统回环」频谱数据源，请把 **SystemUI**、小米息屏进程（如有）与 **系统框架**
   加入 HyperGlow 的 LSPosed 作用域；默认「音乐律动」源与 MediaProjection 捕获无需额外作用域。

> [!NOTE]
> 已在 Redmi K80 Pro 上测试。
> 会比较耗电。
> `拿起显示 AOD` 需要系统开启 **抬起唤醒** 选项。

> [!TIP]
> 如果歌词、能力报告或 AOD 行为异常，先查阅 [FAQ.md](FAQ.md)。

## 构建

需要 JDK 21 与 Android SDK。无需任何凭据或账号 —— 所有依赖均从 Google 的 Maven 仓库和 Maven Central 解析。

```sh
JAVA_HOME=/path/to/jdk21 ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

该命令会在 `app/build/outputs/apk/debug/` 下生成可安装的调试 APK。正式发布版使用不在本仓库中的私钥签名，因此从源码构建不会与已发布版本共享签名链：用自己构建的版本覆盖安装正式版需要先卸载，之后还需要在 LSPosed 中重新启用模块。

## 参与贡献

在改动行为之前，请阅读 [`docs/`](docs/) 中的规范 —— `ARCHITECTURE.md` 说明进程边界与信任、`LOCKSCREEN_AOD_BEHAVIOR_SPEC.md` 说明锁屏/AOD 的可见性、生命周期与电源规则、`PROVIDER_PACKS.md` 说明已签名 Provider Pack 与目标进程加载、`WORD_EFFECT_PACKS.md` / `WORD_EFFECT_PROGRAM_API.md` 说明效果包、`MOTION_EDITOR.md` 说明编辑器、`SPECTRUM_CONTRACT.md` 说明频谱管线、`STYLE_GUIDE.md` 说明代码约定。它们是约定；与它们相矛盾的代码即使能用也是 bug。

本仓库由私有工作仓库生成，提交 Pull Request 前有几件事值得了解：

- 改动仅限于本仓库已有的内容。新增超出本目录文件的 PR 无法按原样合并。
- `README.md`、`FAQ.md` 和 `.gitignore` 为自动生成，对它们的修改会被丢弃；请改为在 issue 中提出。
- 每个被接受的改动在发布前都会在维护者的设备上验证。单元测试通过是必要条件而非充分条件 —— 任何涉及 SystemUI 挂钩、AOD 电源或几何布局的改动都需要无法在 CI 中运行的硬件验证。
- 大型或架构性改动值得先在 issue 中讨论，以便在动手前对照规范检查设计方案。

## 致谢

- [amarinne/hyperglow](https://github.com/amarinne/hyperglow) —— 本 CN+ 重打包版所基于的上游项目。
- [zyl6932/HyperMusicCover](https://github.com/zyl6932/HyperMusicCover) —— 移植到 HMC 包中的锁屏岛运行时、多行歌词栈、在线取词/歌词解析链路及相关锁屏增强（AGPL-3.0，见 [NOTICE](NOTICE)）。
- [Askt-clot/HyperAlive](https://github.com/Askt-clot/HyperAlive) —— HyperOS 4 上的息屏保活与锁屏 ↔ 息屏过渡参考实现（显示状态保活接缝、Doze/显示状态联动，以及壁纸休眠时系统淡出/黑屏动画的抑制）；HyperGlow 的息屏/锁屏过渡 hook 参考其思路并自行实现（MIT）。
- [limczhh/HyperLyric](https://github.com/limczhh/HyperLyric) —— HyperGlow 改编借鉴其代码的参考项目，本 fork 沿用了该代码。
- [juren233/HyperLyrics-Enhanced](https://github.com/juren233/HyperLyrics-Enhanced) —— Provider Pack 格式/宿主边界、内嵌 Central 宿主模式、跨来源竞争选择，以及从 8.5.0 移植的 API v3 Provider 宿主兼容层（`com.juren233.hyperlyricsenhanced.provider`）的参考与改编（GPL-3.0；改编文件在适用处保留原 Apache-2.0 声明）。
- [juren233/HLE-Providers](https://github.com/juren233/HLE-Providers) —— 应用内官方目录下载所使用的 HLE 兼容官方 Provider Pack 目录、发布元数据与 Ed25519 验签公钥（Apache-2.0）；Pack 仍由发布方单独分发，不随本仓库附带。
- [1812z/HyperIsland](https://github.com/1812z/HyperIsland) —— HyperGlow 的配置预设页参考了其配置预设数据模型（分节快照、本地/云端预设、上传/审核流程）与匿名 Hub 思路；锁屏卡片的材质边缘 shader 与材质调节参数集改编自其实现（MIT）。参见 [NOTICE](NOTICE)。
- [Andrea-lyz/ColorOS-Live-Lyrics-Bridge](https://github.com/Andrea-lyz/ColorOS-Live-Lyrics-Bridge) —— 歌词摄取路径的多项加固（翻译 lane 对齐、词级时间轴修复、文本清洗、开头元数据清理）改编自其实现。
- [amll-dev/applemusic-like-lyrics](https://github.com/amll-dev/applemusic-like-lyrics) —— 歌词时间轴规整（词级对齐、重叠仲裁）借鉴了 AMLL 公开的思路与阈值；仅借鉴思路与阈值，未使用其（AGPL）代码。
- [jayfunc/BetterLyrics](https://github.com/jayfunc/BetterLyrics) —— 「BetterLyrics」逐字动画档的播放效果（长音节放大与辉光、未唱音节下沉与唱到上浮的浮动节奏、词块级高亮节奏）参考了其 LyricsAnimator / LyricsEffectSettings 的阈值与观感；仅借鉴思路与参数，未使用其（GPL-3.0）代码。
- [leset0ng/hyperwave](https://github.com/leset0ng/hyperwave) —— 音乐频谱使用的 SystemUI 特权回环采集路径（AudioPolicy / AudioMix 注册与 AudioRecord sink）改编自 HyperWave，采用 Apache-2.0 许可。参见 [NOTICE](NOTICE)。
- [hyper-instrument/hyper-spectrum](https://github.com/hyper-instrument/hyper-spectrum) —— 频谱契约借鉴其工程原则（版本化契约、确定性管线、边界 fail-closed）；未使用其音频采集或可视化代码。
- [LuckyPray/DexKit](https://github.com/LuckyPray/DexKit) —— 能力探测背后的运行期 Dex 符号解析。
- [miuix](https://github.com/compose-miuix-ui/miuix) —— 整个设置界面所基于的 Compose UI 组件库。
- 让这一切成为可能的歌词源：[Spicy EX](https://github.com/amarinne/spicy-ex)、
  [Lyricon](https://github.com/tomakino/lyricon)、[SuperLyric](https://github.com/HChenX/SuperLyric)
  与 [LyricInfo](https://github.com/limczhh/LyricInfo)。
- [LSPosed](https://github.com/LSPosed/LSPosed) 与 libxposed 提供的 Xposed 运行时。

## 许可证

[GPL-3.0](LICENSE)。参见 [NOTICE](NOTICE)。