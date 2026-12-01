# Ported from HyperMusicCover

These files are ported from [HyperMusicCover](https://github.com/zyl6932/HyperMusicCover)
(`com.os4.musiccover.lyrics`), Copyright (C) 2026 zyl6932 and contributors.

HyperMusicCover is AGPL-3.0. HyperGlow CN+ is GPL-3.0. The two are combined under
GPLv3 §13 / AGPLv3 §13: the files below keep their original licence, and the combined
work is distributed under GPL-3.0 with this directory's AGPL-3.0 obligations reproduced
in `LICENSES/AGPL-3.0.txt` and `NOTICE`.

## Files and licences

| File | Licence | Notes |
|---|---|---|
| `Http.java` | AGPL-3.0 | connection helper; package rename + AppLog |
| `NcmLyrics.java` | AGPL-3.0 | NetEase by name; package rename + AppLog |
| `WebLyrics.java` | AGPL-3.0 | KuGou KRC / LrcLib; package rename + AppLog |
| `OnlineLyrics.java` | AGPL-3.0 | catalogue order and race; Gen.thread -> HmcText.thread |
| `LyricParse.kt` | AGPL-3.0 | TTML/LRC/YRC/QRC/KRC/Lyricify parser; package rename + AppLog |
| `LyricLine.java` | AGPL-3.0 | line model; public accessors added for Kotlin |
| `TrackIdentity.java` | AGPL-3.0 | title/artist normalisation; package rename + AppLog |
| `Names.java` | AGPL-3.0 | name equality |
| `TrackName.java` | AGPL-3.0 | search title cleanup |
| `TimedText.java` | AGPL-3.0 | QRC/lrcx -> YRC/LRC |
| `LocalLyrics.java` | AGPL-3.0 | sidecar/ID3/FLAC lyrics; public accessors |
| `HmcText.java` | AGPL-3.0 | placeholder/CREDIT checks + media id + worker, lifted from `LyricSource` |
| `AmllDatabase.java` | AGPL-3.0 | AMLL mirror race, lifted from `LyricSource` |
| `HmcLyricsRepository.kt` | AGPL-3.0 | new lookup chain; replaces `LyricSource.load` |
| `HmcLyricProducer.kt` | AGPL-3.0 | new `LyricProducer` adapter |
| `KuwoLyrics.java` | **Apache-2.0** | Copyright 2026 juren233, via HyperLyrics Enhanced; header retained |
| `TtmlHub.java` | **Apache-2.0** | Copyright 2026 juren233, via HyperLyrics Enhanced; header retained |
| `QqLyrics.java` | **GPL-3.0** | via HyperLyrics Enhanced; header retained |
| `QrcCrypt.java` | **GPL-3.0** | via HyperLyrics Enhanced; header retained |
| `LyricMatch.java` | **GPL-3.0** | scoring via HyperLyrics Enhanced; header retained |

## Changes from the upstream files

- Package `com.os4.musiccover[.lyrics]` -> `com.eza.hyperglow.hmc.lyrics`.
- `Xp.log/w/d` -> `AppLog.i/w`, so nothing here needs the HyperMusicCover module.
- `Gen.thread`/`Gen.executor` -> `HmcText.thread`/`AmllDatabase`'s own pool.
- `Settings` reads removed. The lookup chain is driven by `HmcLyricProducer` and
  `AodRenderPreferences`.
- `LockLyrics`/`Main` constants removed (`LyricLine` accessors and `HmcText.SRC_*`).
- Public accessors added where Kotlin needs to read package-private Java fields.

Nothing in this directory hooks a player or touches SystemUI. It is a plain network +
parsing stack; the only Android dependencies are `MediaController`, `MediaMetadata`,
`Context` and the file APIs the local route already used.
