# Porting HyperMusicCover into HyperGlow CN+

Branch: `feat/port-hmc`
Worktree: this checkout (based on `main` at `ef781a0`)
Source: <https://github.com/zyl6932/HyperMusicCover> (AGPL-3.0)

This document tracks what was ported, what is still OEM-hook work, and how to verify it.
The port is staged: the two self-contained features are in and build; the clock and the
media/island stack are OEM-behavior ports that need a device to verify.

---

## 1. Done

### 1.1 Built-in online lyric source (`LyricSource.HMC`)

HyperMusicCover's lyric stack, with its SystemUI state removed:

- `app/src/main/java/com/eza/hyperglow/hmc/lyrics/` — 7,230 lines:
  - lookup: `AmllDatabase` (AMLL mirror race), `TtmlHub` (LunaBeat TTML Hub),
    `NcmLyrics` (NetEase), `QqLyrics` + `QrcCrypt` (QQ QRC), `KuwoLyrics` (Kuwo lrcx),
    `WebLyrics` (KuGou KRC / LrcLib), `LocalLyrics` (sidecar / ID3 / FLAC),
    `OnlineLyrics` (catalogue order and race), `HmcLyricsRepository` (the chain).
  - matching: `TrackIdentity`, `TrackName`, `Names`, `LyricMatch`.
  - parsing: `LyricParse` + `lyrics-core` (TTML/LRC/YRC/QRC/KRC/Lyricify), `TimedText`,
    `LyricLine`.
- `HmcLyricProducer` — a `LyricProducer` that follows the active `MediaSession` through
  `LyricInfoNotificationListener` (notification access), resolves the track, emits
  `LyricProducerState`, and exposes the full-song snapshot to the plugin chain.
- Registered as `LyricSource.HMC`; selectable in the lyric-source dialog as
  “在线曲库 / Online catalogues”.
- Setting strings in `values`, `values-zh-rCN`, `values-zh-rTW`, and
  `app/translation/strings-template.xml`.
- Tests: `app/src/test/java/com/eza/hyperglow/hmc/lyrics/HmcLyricsTest.kt`.
- Licence: `LICENSES/AGPL-3.0.txt`, `NOTICE`, and the package's `PORTED.md`.

Lookup order (same as upstream):

```
local file (file players first)
  -> AMLL by platform id
  -> TTML Hub by platform id
  -> QQ / NetEase / Kuwo / KuGou / LrcLib by name (player's own catalogue first)
  -> local file again (streaming players, last net)
```

The source needs notification access. If it is not granted, `getActiveSessions` throws,
the producer stays `DISCONNECTED`, and the arbiter falls back to the other sources.

### 1.2 Fingerprint hiding

- `app/src/main/java/com/eza/hyperglow/root/lockscreen/FingerprintHider.kt`
  - hooks `MiuiGxzwFrameAnimation.draw(int)`, `MiuiGxzwIconView`
    constructors/paint, and `MiuiGxzwAnimationView` paint;
  - hides **only the lock screen**: `mDozing == true` (AOD) is explicitly rejected, so the
    AOD keeps its print; an app's own fingerprint prompt is untouched;
  - when hidden, hooks the keyguard notification combine
    (`nsslLockYPosition_delegate$lambda...`) and forces its avoid booleans (inputs 5/6)
    false, so rows sink instead of being lifted over the sensor;
  - replays suppressed ring frames and invalidates tracked views when the switch turns
    off, without a SystemUI restart.
- Installed from `HookEntry.installDefaultLoaderHooks`.
- Setting: `AodRenderPreferences.HIDE_FINGERPRINT` (`hide_fingerprint`), default off,
  exposed on the home page under the lock-screen group.
- Included in config backup/restore (`ConfigBackupCodec`).

### 1.3 HyperMusicCover lyric preset

- `CustomizationPresets` now has a seventh preset, `hyper_music_cover`:
  Gradient sweep + glow on, large Noto text, centered, translation + romaji, no card.
- This preset also sets `SurfaceProfile.multiLineLyrics = true`, which selects the
  multi-line stack in §1.4.

### 1.4 Multi-line AMLL lyric stack (local history)

- `app/src/main/java/com/eza/hyperglow/root/lockscreen/HmcLyricStackView.kt`
  - draws up to three previous lines in a full band between the clock and the shortcut
    row, the active line at 55% of the band, and the next line, with the active line
    filled left-to-right (per-word when the source carries character ranges, otherwise a
    line sweep); the sung/glow/secondary colours are seeded from the artwork when the
    profile has no explicit palette;
  - translation/romanisation follow the profile's auxiliary mode; glow follows
    `profile.glow`; inactive lines are dim and slightly smaller;
  - a line change slides the stack with a decaying scroll offset;
  - previous lines are kept as local history, so the projection wire is unchanged.
- `LockscreenSurfaceController` adds the view to the same `sceneCard`, gives it the
  canvas's geometry, and swaps it for the canvas when `profile.multiLineLyrics` is true
  (the canvas stays alive for measurement).
- `SurfaceProfile.multiLineLyrics` / `CompiledSurfaceProfile.multiLineLyrics` are
  additive, default false; only the HMC preset turns it on.
- AOD still uses the canvas renderer (single-line); this is a lock-screen style.

### 1.5 Clock collapse (minimal, experimental)

- `app/src/main/java/com/eza/hyperglow/root/lockscreen/ClockCollapseHook.kt`
  - hooks `KeyguardClockContainer.notifStateChange(float, boolean, enum)` and
    `KeyguardClockNotifInteractor.setNotifY(float)`;
  - while the multi-line stack is visible, replaces the OEM y with
    `host.height * CLOCK_COLLAPSE_FRACTION`, and restores the last OEM y on exit;
  - tied to `multiLineLyrics` (the HMC preset); no separate switch yet.
- Glass edge redraw and the full `ClockRoom` math are still pending (§2.1).

### 1.6 Mini player capsule and media card title tap (first cut)

> §1.6–1.7 and §1.11–1.12 describe the first-cut capsule. It was removed on 2026-12-05
> (`65468286`): the HyperMusicCover runtime in `hmc/` owns the capsules. Kept as history; the
> current state is §4. `MediaCardTapHook` is still in use.

- `app/src/main/java/com/eza/hyperglow/root/lockscreen/HmcMiniPlayerView.kt` (removed)
  - a 221x54dp capsule between the torch and camera shortcuts (the row HyperMusicCover's
    mini player uses), drawn with the current artwork (`LyricSnapshot.artworkJpeg`), title,
    artist and a play/pause icon;
  - tapping it toggles the active session's play/pause through its transport controls;
  - tied to `multiLineLyrics` (the HMC preset).
- `app/src/main/java/com/eza/hyperglow/root/lockscreen/MediaCardTapHook.kt`
  - finds `mi_media_controls` / `header_title` and arms the title as a play/pause
    button on the keyguard only (the shade keeps the OEM behaviour);
  - tied to the HMC preset.
- This is a first cut: the full HyperMusicCover island (notification grouping, stack,
  squeeze/spread gestures, shortcut discs, AOD states) is still the large port in §2.2.

### 1.7 Expand / collapse gestures

- `app/src/main/java/com/eza/hyperglow/root/lockscreen/MediaIslandController.kt`
  - two states: expanded (stock media card visible) and collapsed (card `GONE`, capsule
    visible in the shortcut row);
  - while the multi-line lyric stack is up, the island auto-collapses and the stock media
    card is `GONE`; the big OEM clock stays as it is (HyperMusicCover's reference layout);
    the clock only shrinks when the card is expanded; a pull up on the capsule (or a swipe
    down on the card) toggles;
  - the card is restored on unlock/detach and when the lyric stack goes away.
- The stock card's own touch handling is left alone except for the title tap in §1.6 and
  a downward drag. That drag is routed at the shade window's dispatch
  (`IslandTouchRouter.bindCard`), not by a child listener: the OEM notification stack
  grabs vertical drags before a child `OnTouchListener` sees them. A downward drag past
  ~24dp folds the card back into the pill; a tap still reaches the card's own controls.
- While the card is expanded the lyric block is hidden (`cardExpanded`): HMC's cover page
  is the content there, and drawing the stack too left it under the card. Folding the
  card back brings the lyrics back and recomputes the placement in a second pass
  (`requestRefresh` on the collapsed edge, because `layoutCanvas` ran before the state
  was applied).
- **The notification count gets its own capsule** (`HmcNotificationCapsuleView`), the way
  HMC folds the OEM "N 个通知" line away and stands a pill there. The OEM
  `NotificationNumStateView`'s children are hidden with `transitionAlpha = 0` (the same
  field `NumState.hideCount` writes; the line's own alpha is the keyguard's fade), its
  text is read for the capsule's label, and the capsule is added to the shortcut row.
  The media pill and the notification capsule are then laid out as one centred group with
  a 12dp gap: if both fit, they sit side by side; if not, the media pill shrinks (cover
  first, play/pause kept) down to 64dp; below that the capsule is hidden and the OEM line
  comes back. The OEM line is only consulted while `lastNotificationBottomPx > 0`, so the
  charging text never conjures a capsule.
- **Count lookup by id** (2026-11-24): on this build the count is
  `systemui:id/num_state_view`, a plain `ViewGroup` - not a `NotificationNumStateView` class.
  The first cut searched by class, found nothing, so no capsule and no focus folding ever
  ran (`island placed w=421` in the exported log). The finder now tries the resource id
  first and folds on the count's visibility, not `isShown`.
- **No reflection on animation frames** (2026-11-24 review): focus detection used to rebuild
  `getDeclaredFields()`/`getMethod("getInjector")` for every row every frame
  (`refreshCurrent -> syncFocusNotificationFold`). All lookups now go through
  `ConcurrentHashMap` caches keyed by class, including negative results; the row count used
  by the capsule is `lastFocusRowCount`, refreshed by a throttled sync (100ms / cheap
  child-count+visibility signature), so `positionIsland` itself does no reflection.
- **Lock screen only**: the rows live in the OEM stack the shade shares. Folding is gated on
  `keyguardShowing && !bouncer && display STATE_ON` and `hideSurface`/`detachCurrent`
  restore every row, so the notification centre never inherits the folded state.
- **Focus is its own capsule** (2026-11-24): the row is media pill | focus pill |
  "N 个通知" pill. The focus pill labels itself from the focus row's own text
  (`手写 3 分钟` / `N 个焦点`). The visible-row fallback now only runs while the OEM
  number line is up; with the stack open every row is visible and counting them as focus
  merged ordinary notifications into the media capsule (the log showed `rows=7
  countShowing=false` for a normal open stack).
- **Focus-only rows get a capsule**: when a focus row is the only notification there is no
  count line; the capsule labels itself "N 个通知" from the focus count and folds the row.
- **Focus notifications fold too**: a focus row is its own card in the stack and the OEM
  count line does not include it. The capsule now finds focus rows (class name containing
  `Focus`, or the row's `focusNotificationWithinInflatedView` field - the same seam HMC
  reads), hides them with the count (`GONE`, remembered in `hiddenFocusRows`) and adds
  their number to the capsule's label (`withFocusCountLabel`, e.g. `勿扰 | 1个通知` + 1 ->
  `勿扰 | 2个通知`). Restoring the OEM line restores the rows' visibility.

### 1.8 Settings switches

Home page → 锁屏 → “HyperMusicCover 锁屏增强”:

- 歌词样式二选一：原版（单行焦点）/ 多行歌词（HyperMusicCover），存为
  `multiLineLyrics`；两个渲染器互斥，切换时另一个会 `stop()`，不会同时画
- 歌词显示时收缩时钟 (`clockCollapse`，展开媒体卡时才生效)
- 音乐岛胶囊 (`musicIsland`)
- 岛上拉/下拉手势 (`islandGestures`, disabled unless the capsule is on)
- 媒体卡标题点击播放/暂停 (`mediaCardTitleTap`)

Storage: these are fields on the **lockscreen** `SurfaceProfile` (not global app
preferences). `clockCollapse`/`musicIsland`/`islandGestures`/`mediaCardTitleTap` are
nullable; `null` follows `multiLineLyrics`, so the HyperMusicCover preset still turns
them on together. Toggling writes an explicit Boolean and no longer follows the preset.
Saves go through `CustomizationRepository.saveDocument`, the same channel the presets
use; `SettingsPrefs.updateLockscreenFeature` is the helper. The switches read resolved
values from the customization document, so applying another preset refreshes them.

Two pitfalls this hit, both fixed:

- `CustomizationRepository.canonicalizeDocument` rebuilds every profile through
  `CompiledSurfaceProfile.toSurfaceProfile()`. That function is field-by-field; new
  fields must be added there or every save silently resets them. There is a regression
  test in `CustomizationRepositoryHmcFeaturesTest`.
- `saveDocument` only fires the repository callback; the SystemUI side reads the
  published bundle. `updateLockscreenFeature` now calls `syncCustomizationRuntime` after
  a successful save, the same as the appearance editor and presets.
- With `linkSurfaces = true`, the lockscreen profile is built from the AOD profile;
  `multiLineLyrics` and the four HMC switches are explicitly copied from the lockscreen
  source in both `SceneCompiler` and `SystemUiCustomizationValidator`.
- Presets carry an appearance document and no HMC switch fields. Applying one used to
  decode `null` for all five and silently turn the island off; `ConfigPresetStore.apply`
  now copies the user's current choices from the live document
  (`keepLockScreenFeatures`) before applying. `multiLineLyrics` is non-null on
  `SurfaceProfile`, so it is taken from the current profile unconditionally.

### 1.9 Switch troubleshooting / build marker

The switch fixes ship in **0.4.3 (303)**. The app logs
`HmcFeatures app build hmc-switch-fix-3` at startup, the module logs
`hmc_features=hmc-switch-fix-3`, and the lockscreen controller's
`Customization received` line ends with `lockHmc=multi/clock/island/gestures/mediaTap`.

A 0.4.2 log cannot show switch state: it predates both the fields and the marker. Apply
the HyperMusicCover preset once on 0.4.3; the line should read
`lockAnim=Gradient ... lockHmc=1/1/1/1/1`. If it still reads zeros after a toggle, the
document or the wire is dropping the fields; capture the `HmcFeatures` `stored` line and
the `Customization received` line together.

### 1.10 Island motion, material, shortcut press, clock room

- **Appear / disappear** (`HmcMiniPlayerView.appear()` / `disappear()`): the pill grows out
  of a circle at its left end, rightward, with an overshoot, and goes back the same way -
  HMC's `AppearMotion` in miniature. `MediaIslandController` runs it on the GONE/VISIBLE
  edges instead of switching the view on in one frame, and `settle()` aborts it on reset.
- **Cover-tinted material**: the capsule background is mixed 45% from a 16x16 grid average
  of the current artwork (`averageColor`/`blend`) over a dark base, so the pill belongs to
  the cover like HMC's `IslandMaterial`; white title/artist keep their contrast.
- **Shortcut press**: `ShortcutRowHook` installs a pass-through `OnTouchListener` (returns
  false, so the OEM click still fires) on the captured torch/camera `ImageView`s; they
  flatten to 0.92 under the finger and swell back with an overshoot - HMC's shortcut discs.
- **Clock room** (`ClockCollapseHook` + `cardTopInHost`): the target is the live media
  card's top, not a fixed fraction, and both hooks keep
  `max(OEM request, target)` - the clock is never squeezed further than the OEM asked, and
  a request that already clears the card is passed through. This is the `ClockRoomPolicy`
  rule (`max(requested, contentTop)`) without the spread/list state machine.
- **Skip spin**: a horizontal skip turns the artwork once round, anticlockwise for next,
  with a decelerating `ValueAnimator` (`spinArtwork`), as HMC's pill does.
- **Text metrics**: both pill lines are bold (12.8sp title, 12sp artist at 0.8 alpha - HMC's
  `MiniPlayerView` sizes),
  matching HMC's `MiniPlayerView`.
- **Keyguard guard**: the card's downward-swipe listener is shared with the notification
  shade; it now checks `KeyguardManager.isKeyguardLocked` on every event, so a drag in the
  shade can never fold the lock-screen card.
- **Placement with the island up** (2026-11-23): the lyric block used to be anchored to the
  stock media header even while the island had it `GONE`. With the header laid out at the
  bottom the block was placed below it, the free region collapsed to zero height and
  `no-placement` hid the surface - multi-line lyrics disappeared. `layoutCanvas` now treats
  the island as replacing the card (`islandReplacesCard`, only while the island is
  collapsed; an expanded card is a real OEM view again), and the "after notifications"
  region falls back to the largest free region (above the rows) when it has less than
  `MIN_HEIGHT_DP`; a row pinned to the bottom no longer drops the lyrics.
- **Readability**: the stack draws a soft black shadow (6dp / 1.5dp offset) and the unsung
  alpha went 0.42 -> 0.55, so dim lines stay visible over bright covers.
- **AOD handover**: an AOD -> lockscreen transition could leave the surface attached but
  `sceneRole = INACTIVE`; `canRenderLockscreen` then rejected every snapshot until the next
  attach. `refreshCurrent` re-registers the surface once per attachment when the role is
  inactive.

### 1.11 The notification island, copied from HMC's row (2026-11-24)

- **One round disc, not a bell-label pill.** HMC's row is the media pill plus its *small
  island* - a `ShortcutDisc` as tall as the pill, showing the newest notification's app
  picture. The same here: `HmcNotificationCapsuleView` is a 54dp disc (the pill's height),
  dark glass, the app icon at `ICON_SHARE = 0.62` cut to a circle, and the folded count as a
  red badge. The first cut invented a 40dp "bell + N 个通知" capsule; it read as a second
  control, not as HMC's island.
- **Icon source.** The row's own icon `ImageView` (`icon` / `app_icon` /
  `notification_icon`, else the first non-action `*icon*` view) is preferred, because it is
  the exact picture the notification shows; `NotificationEntry -> mSbn -> packageName` +
  `PackageManager.getApplicationIcon` is the fallback. The lookup runs in
  `syncFocusNotificationFold` (throttled to 100ms, field lookups cached per class), never on
  the animation frame.
- **Row geometry.** `pill = rowWidth - gap - disc`, i.e. HMC's `pillBesideIslandPx` shape:
  on a 145dp shortcut gap the pill is ~78dp (art + play button, no text) and the disc 54dp.
  `MINI_PLAYER_WIDTH_DP/HEIGHT_DP` already match HMC's defaults (221dp / 54dp).
- **Width cap honored.** `HmcNotificationCapsuleView.onMeasure` used to measure itself at
  its desired width regardless of the spec; the controller's cap was ignored and the disc
  covered the neighbouring pill (p53 screenshot). It now takes an `EXACTLY` spec.
- **Rows arriving after the fold.** MIUI lays a new notification row out as visible over
  the folded stack. The fold is re-run on the stack's child-count change (a cheap per-frame
  compare), not only on the `showFocus` edge, so the cards that arrived while the disc was
  up (wireless debugging, charging) fold too.
- **Ordinary count without an OEM count line.** Magazine themes drop
  `NotificationNumStateView`; the ordinary rows are counted from the stack
  (`lastOrdinaryCount`) so the disc still appears. On stock themes with a count line the
  OEM keeps the rows hidden when there is no focus row, and the disc only stands in for the
  count.

### 1.12 The row's two arrangements (2026-11-24)

The Dynamic Island's two arrangements, over the two islands (media pill, notification disc):

- **One island filling the row** (`split = false`): the big island takes the whole shortcut
  gap, the other one is hidden until a sideways swipe. `IslandRowModel.swipe` keeps the big
  island and brings the hidden one up as the circle on the **side the finger came from**
  (the opposite of the swipe).
- **Big + circle** (`split = true`): the big island plus a circle on one side. A swipe
  **toward** the circle folds it away and the big island fills the row; a swipe **away**
  swaps which island is big. A tap on the circle also promotes it (HMC's
  `selectSmallIsland`).
- **Gestures**: a sideways pull is the row's when two islands exist, and the media pill's own
  skip when it is alone - HMC's `MiniPlayerRuntime` rule ("sideways on a row of islands, the
  pull is the islands'; alone, it is a skip"). Thresholds are HMC's island swipe: 50dp of
  travel or a 1200dp/s fling. The drag previews the next arrangement (the circle grows
  toward the disc size while the pill shrinks) and the release animates with HMC's
  `PathInterpolator(0.2, 0.9, 0.3, 1)` over 240ms.
- **The big notification pill shows the notification**: the label is the newest ordinary
  row's `title` TextView (resource id `title`), skipping the `•` separator, `现在`, the app
  name and `big_text`; the count stays as the disc's badge. The walk retries on a 600ms timer
  because the row's texts bind after the first pass, and the sync signature (child count)
  does not change when a notification is replaced (2026-11-25).
- **Both views render two modes**: `HmcMiniPlayerView.setCircleMode` draws the glass disc
  with the cover at `ICON_SHARE` (HMC's small island) and no words/button;
  `HmcNotificationCapsuleView.setBig` draws the pill form (icon + "N 个通知" or the focus
  title) and keeps the disc form (icon + count badge) for the small place.
- **Touch routing**: the shade dispatch hook still takes the gestures, and both islands also
  install a direct `OnTouchListener` through `IslandTouchRouter.attach` - the magazine lock
  screen can deliver touches through a modal window the shade hook does not see. A DOWN is
  deduplicated by `downTime` so the two paths never handle one gesture twice.
- **Resting pass guard**: `rowDragging` / `rowAnimating` keep `positionIsland` from snapping
  the preview back to the resting frame between gesture events.

Still not ported from `island/`: notification grouping/stacking, squeeze/spread morphs,
the stacked style, the disc's pull-to-open flight, AOD island handover.

### Build / test

```sh
./gradlew :app:compileDebugKotlin :app:compileDebugJavaWithJavac
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

`local.properties` points at the local SDK (`android-37.0`, build-tools 37.0.0).
Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`.

---

## 2. Remaining: OEM-hook ports

These are not libraries. They are state machines that drive HyperOS SystemUI internals,
and every symbol has to be re-verified on the target build. They are listed with the
upstream files and the seams that matter.

### 2.1 Clock collapse / glass / room

Upstream: `clock/` (5,288 lines)

Implemented in this branch:

- `ClockCollapseHook` resolves `KeyguardClockContainer`, hooks
  `notifStateChange(float, boolean, enum)`, and hooks
  `KeyguardClockNotifInteractor.setNotifY(float)`.
- While the multi-line lyric stack is visible, every OEM y is replaced with a stable
  target (`host.height * CLOCK_COLLAPSE_FRACTION`); the last OEM y is restored when the
  stack goes away. The target is a fraction, not the live lyric rect, because feeding the
  rect back would chase the clock's own shrinking bottom.
- The hook is tied to `SurfaceProfile.multiLineLyrics` (the HyperMusicCover preset), not a
  separate switch. Switching to another lyric preset restores the OEM clock.
- The container is invalidated after a reassert. This lets the OEM redraw; it is **not**
  a claim that the glass edge follows the new scale.

Still pending:

- Room math: the first half is in (§1.10) - target from the media card's top and
  `max(OEM request, target)`. The spread/list interpolation
  (`ClockRoom.spreadClockY`) and the doze handover are still pending.
- Glass: `TimeView`/glass edge redraw when the clock's scale changes; a RenderNode
  scale alone does not redraw the glass. Upstream `ClockGlass` (405) has the seams.
- AOD handover (`ClockCollapse` Phase AOD) and the full OFF/ENTER/ON/EXIT state machine.

Seams, from `Main.java`:

```
KeyguardClockContainer.notifStateChange(float y, boolean withAnim, NotificationTopChangeType)
  -> AnimationHelper.mClockAnima.notifStateChange(...)
  -> AllInOneClockAnimation / KeyguardClockNotifInteractor.setNotifY(y)
```

Estimated remaining: 1–2 weeks for room math + glass with a device.

### 2.2 Media card / mini player / music island

State (2026-12-05): the runtime itself is ported (`app/src/main/java/com/eza/hyperglow/hmc/`:
`MiniPlayer*`, `LockIslands`, `NumState`, the motions, `IslandMaterial`, `ShortcutDiscs`) and
the first-cut capsule that preceded it is removed; see §4. Still not ported: the cover scene
(`cover/`, `card/` - `HmcMain.coverSceneActive()` is false) and HMC's settings screen. The
runtime runs on HMC's default config with the module's defaults written over it
(`MiniPlayerConfig.withModuleDefaults`): `ENABLED`, `MEDIA_COLLAPSED_DEFAULT`, and
`NORMALS_IN_STACK=false` (ordinary notifications in the island, §4.4).

Upstream: `island/` 21,308 lines + `card/` 2,196 lines.

- `MiniPlayer*` (~10k lines, Apache-2.0, Copyright 2026 btm_m): runtime, controller,
  view, binding, morph, squeeze, stack/swap/spread/group motions, shortcut discs,
  notification sink, session source, config.
- `LockIslands` (1,822): keyguard notification filter → islands, grouping, row/stack.
- `IslandMaterial` (717): the material/colour state SystemUI uses for its own rows.
- `MediaCard` (885), `CardPageButton` (284), `CardTouch` (347), `CardVideo` (486),
  `CardArt` (146), `CardSpring` (48).

Dependencies in upstream: `Main` (service locator), `Settings`, `Gen`, the OEM
notification stack (`NotificationStackScrollLayout`, `KeyguardCoordinator`,
`KeyguardNotificationVisibilityProvider`), and the media-card view tree. This is the
largest port in the repository; it is not a drop-in.

A staged route that keeps risk bounded:

1. **Media card only** (2,196 lines): read the OEM card, apply the cover look, add the
   page button, and the title tap. HyperGlow already reads the card's geometry for
   lock-screen placement.
2. **Mini player row** (Apache-2.0 files): vendor `MiniPlayerConfig`, `MiniPlayerView`,
   `MiniPlayerRuntime`, `MiniPlayerController`, `GroupMotion`, `SwapMotion`,
   `SpreadMotion`, `NoteMorphMotion`, then replace `Main`/`Settings` reads with
   `LockscreenSurfaceController`/`AodRenderPreferences` and the existing notification
   observers.
3. **Islands** (`LockIslands`/`NotificationSink`/`IslandMaterial`): the notification
   filter hook, grouping and material. This is where the OEM stack coupling is highest.

Estimated: 3–6 weeks with a device, staged as above.

### 2.3 Multi-line lyric style: implemented via local history

`HmcLyricStackView` (see §1.4) is route B: the lock-screen controller keeps up to three
previous active lines and draws them above the active line, with the next line below. No
projection-wire change; the cost is that the first lines of a track start with an empty
stack and lines after the next one are not known.

If the full window is wanted later, route A is still open: add `previousLines` /
`nextLines` (bounded) to `LyricProducerState` → `AodStateProjector` → `AodStateWire` →
`LyricSnapshot` → the stack view. That benefits every source, not just HMC, and is ~1–2
weeks. The upstream `LyricView` itself (2,965 lines, 55 `LockLyrics` references) is not
worth porting wholesale; the stack is written against HyperGlow's own snapshot model.

---

## 3. Device verification checklist

For 1.1:

- Grant HyperGlow notification access; select “在线曲库” as the lyric source.
- Play a song with no provider module; verify AMLL/TTML Hub hits by id, then NetEase by
  name, then KuGou/LrcLib.
- Play a local file with a sidecar `.lrc`; verify the local route wins for a file player.
- Toggle the source away and back; verify the arbiter falls back cleanly.
- Check logcat `HyperGlow` lines for `HmcLyrics` / `HmcLyricProducer` and the chosen
  source per track.

For 1.2:

- Enable “隐藏指纹图案”; lock the screen; verify the print and ring are gone.
- Let the screen go to AOD; verify the AOD fingerprint is still drawn (the switch is
  lock-screen only).
- On the lock screen, verify the notification/media rows are not lifted above the
  sensor anymore (they sink); turn the switch off and verify the OEM avoidance returns.
- Open an app's fingerprint prompt (payment/password manager); verify it still shows.
- Turn the switch off; verify the print returns without restarting SystemUI.
- Reboot; verify the setting survives and the first keyguard paint is hidden.

For 1.3:

- Apply the “HyperMusicCover” preset; verify the lock-screen/AOD look, then adjust
  individual fields to confirm the preset did not lock anything.

For 1.4 / 1.5:

- With the HMC preset applied, play a track with word-timed lyrics; verify the stack
  shows previous lines above, the active line fills per word, and the next line sits
  below.
- Skip tracks fast; verify the history does not show lines from the previous song.
- Seek backwards; verify the history clears instead of showing a later verse above.
- Verify the clock shrinks/moves while the stack is visible and returns when the stack
  hides or another preset is selected.
- Check logcat `ClockCollapse` lines for `clock room ->` and `clock room restored`.
- If the clock does not move on this build, the `notifStateChange`/`setNotifY` symbols
  did not resolve; the log names the missing class/method.

For 1.6:

- With the HMC preset applied, verify the capsule shows artwork/title/artist and animates
  its bars while playing.
- Tap the capsule; verify play/pause through the active session's transport controls.
- Tap the stock media card title on the lock screen; verify play/pause.
- Pull the shade down while unlocked; verify the card title keeps its OEM behaviour
  (the hook checks `isKeyguardLocked`).
- Check logcat `MediaCardTap` for `media card title tap armed`; a missing-id log means
  the OEM renamed `mi_media_controls`/`header_title` on this build.

For 1.7:

- Expanded by default: the stock media card is visible, the capsule is hidden, the small
  drag handle is at the top.
- Pull down on the handle (or swipe down on the card's artwork/empty area): the card
  fades out and the capsule appears.
- Pull up on the capsule or the handle: the card fades back in and the capsule goes
  away.
- Tap the handle: toggles the same two states.
- Unlock or leave the lock screen while collapsed: the card's alpha must be restored
  (the controller resets on detach and on `available=false`).
- The card is shared with the shade; verify the shade's card still behaves normally.

For 1.8:

- Home → 锁屏 → “HyperMusicCover 锁屏增强” shows five switches.
- Turn multi-line off with clock/island on: only the stack disappears; clock/island stay.
- Turn music island off: capsule and drag handle disappear, the stock card returns.
- With island on and gestures off: the capsule is static, the card stays hidden, no handle.
- With gestures on: pull down/up and tap the handle as in §1.7.
- Turn media card title tap off: the title returns to the OEM's behaviour.
- Apply another preset and return: the switches show that preset's resolved values.
- `adb logcat | grep HmcFeatures` after a toggle: the `stored` line must show the value
  you just set, not `false`.
- `adb logcat | grep "Render profile probe"`: SystemUI's line now ends with
  `hmc=multi/clock/island/gestures/mediaTap`. If `stored=true` but `hmc=0`, the bundle
  did not reach SystemUI; capture that pair of lines.
- These features render only while the lockscreen lyric surface is visible; if
  lockscreen lyrics are disabled there is no snapshot to drive them.






---

## 4. Capsule reorganisation (2026-12-05)

Branch `feat/port-hmc`. Everything below is verified by compile and unit tests only
(`:app:compileDebugKotlin`, `:app:testDebugUnitTest`: 1966 tests). Nothing in this section has
run on a device.

### 4.1 What was wrong

1. **Two capsule backends.** The first cut (§1.6, §1.7, §1.11, §1.12: `HmcMiniPlayerView`,
   `HmcNotificationCapsuleView`, `MediaIslandController`, `IslandRowModel`) stayed in the tree
   after the HyperMusicCover runtime took over. With `HMC_ISLAND_BACKEND = true` none of it was
   created, so its placement pass never ran - but the lyric layout still read flags that only
   that pass wrote ("notifications in island", notes expanded, island collapsed), all constant.
   The `if (!HMC_ISLAND_BACKEND) {` wrapper also did not close what its indentation said: it
   swallowed the notification capsules and the controller, which is why nothing crashed.
2. **Two writers on one stack.** The lyric surface (its own `StackFold`, count-line hiding and a
   copy of `DateStatus.dropZen`) and the HMC runtime (`LockIslands` + `NumState`) both folded the
   keyguard's notification stack and hooked `switchStackStatus`, by different ideas of
   "available". The runtime only folds in its island mode (`NORMALS_IN_STACK=false`); the port
   runs the default mode, so the lyric side folded the rows and hid their count with nothing
   standing for them.
3. **Hardcoded scene gates.** `HmcMain.bouncerShown()=false`, `miniPlayerCanShow()=true`,
   `miniPlayerMorphAllowed()=true`, `miniPlayerControlCenterUp()=false`, `fullAodOn()=false`.

### 4.2 Invariants now

- One capsule owner: `hmc/` (`MiniPlayerRuntime`, `LockIslands`). The lyric controller builds no
  capsule and never writes the notification stack, its count line or the DND mark.
- The lyric surface reads the capsule row only through `MiniPlayerRuntime.activePillBounds()`,
  `nativeMediaSuppressed()`, `LockIslands.hasFocusCard()` and the read-only `OemStackState`.
- One visibility gate for the OEM media card: `MiuiMediaHeaderView.setVisibility` and
  `setSuperVisibility` both go through `HeaderVisibilityHooker` in `MiniPlayerRuntime`.
- The row's scene gates are HMC's rules as a pure function (`IslandScenePolicy`, truth-table
  tested); `HmcMain` only reads the scene.

### 4.3 Commits

| commit | what |
| --- | --- |
| `65325fc0` | one media-card visibility gate; `MediaCardHideHook` and `IslandTouchRouter` removed |
| `65468286` | first-cut backend removed (controller 4113 -> 3036 lines, about 3000 lines gone) |
| `1c9e8085` | real scene gates; `IslandScenePolicy` and its tests |
| `805fab53` | `fullAodOn()` reads `full_screen_aod_on` / `full_screen_aod_support` |
| `5cce1425` | the lyric surface stops writing the stack; `StackFold` -> `OemStackState` |
| `03b69459` | the lyric block stops avoiding the stack while the island stands for its rows |
| `a443aa2b` | ordinary notifications go into the island (`NORMALS_IN_STACK=false`) |

Each is a separate commit so a device regression can be bisected with `git revert`.

### 4.4 Ordinary notifications: into the island (decided 2026-12-05)

`NORMALS_IN_STACK` is held at `false` by the module's defaults (`a443aa2b`). The capsule row
shows one island for the ordinary notifications, and the runtime deals with the keyguard stack
itself, one of two ways:

- `NotificationContainerViewModel.enterNumState` / `exitNumState` resolve on the build: `NumState`
  folds the stack natively while the island stands for the rows, and hides the count line.
- they do not: `NumState.available` stays false and the runtime's notification filter keeps the
  rows out of the keyguard stack instead (HMC's older way).

Either way the lyric block must not take the stack's rect for the rows, so `03b69459` makes it
ask `LockIslands.standsForStack()`; the list out keeps the stack an obstacle.

This mode has not run on a device in this port. To compare against "rows stay in the stack" on a
device, revert `a443aa2b` alone.

### 4.5 Not done / known

- `layoutCanvas` still decides the lyric placement from inline booleans (`hmcCapsuleUp`,
  `hmcOwnsMedia`, `hmcReachBottom`, ...). They read the runtime, but the decisions are not
  unit-tested. Extract a `CapsuleSnapshot` only with a device to compare against.
- `HmcMain.keyguardLocked()` is a binder call, and `islandMorphStillEligible` now asks it (and
  `isInteractive`) once per frame while a morph runs. HMC caches both for 150 ms.
- Posted work is not crash-contained. Hooks run `PROTECTIVE`, but an exception thrown from a
  posted runnable or a view listener of the module still reaches SystemUI's main thread.

### 4.6 Device checklist for this change

1. Capsule switch on, music playing: the pill replaces the OEM card, and the card does not
   flash back on wake.
2. Capsule switch off: the OEM card and the row are back, and nothing of the island remains.
3. Ordinary notifications: one island for them in the row, no rows and no count line left in the
   stack; tapping or pulling it brings the list out, and putting it away folds the stack again.
   The lyric block does not move while the rows fold and unfold.
4. A focus notification (timer, navigation): its island is in the row, and the lyric block does
   not cover its card.
5. PIN pad up: the pill and the islands take no taps; they are back after the pad is dismissed.
6. Notification centre pulled down over the lock screen: no capsule over it, back on close.
7. Start a pill <-> card drag, then turn the screen off: the morph ends and nothing is left
   pinned.
8. Doze / AOD wake: no capsule flash. With the full-screen AOD on, the row is now kept through
   the doze (`805fab53`); revert that commit if that is not wanted.
9. Unlock: the pill leaves with the lock screen, and the OEM card is restored for the next lock.
10. `adb logcat | grep -E "LockscreenSurface|OemStackState|HmcIsland|MCNum"`: the `default ->`
    and `num state hide` lines are gone, because the code that wrote them is. Which of the two
    ways of §4.4 the build took: no `MCNum: no container model` / `MCNum: num state unhookable`
    line means the native fold; either line means the notification filter keeps the rows out.

---

## 5. HyperLight soft-glass integration (2026-12-25)

HyperLight (com.kiminonawa.HyperLight) is a separate LSPosed module that unifies the system's
soft glass by rewriting `View.setMiGlass(float[42])` for the views its classifier admits. It
also publishes **HyperLight SFG API v1** for third-party modules: a read-only ContentProvider
(`com.kiminonawa.HyperLight.provider.softglass`) returning the current 42-slot parameters, the
unified base array, per-scene background brightness (including `lockscreen` and `aod`), tint and
blur percentages, plus a documented 4-step algorithm and the framework call sequence. HyperIsland
already integrates it. We implement the protocol ourselves (`root/material/HyperLightGlass.kt`)
instead of copying HyperLight's client file (its repo is marked study-only).

### 5.1 What is integrated

| Surface | Where | When HyperLight takes over |
| --- | --- | --- |
| Single-line lyric card (`AdaptiveLyricCardBackgroundView`) | `LockscreenSurfaceController.buildSurface` creates a plain `View` glass layer under the card background; `AdaptiveLyricCardBackgroundView.renderHyperLightGlass()` sizes it to the card rect, sets the rounded outline (28dp) and applies the material | `materialToken != solid` and SFG active; the local blur/shader path is skipped. `solid` and all non-HyperLight cases keep the local material unchanged |
| Capsule / islands / small island / shortcut discs | `MiniPlayerRuntime.material(view: ImageView, ...)` | `HyperLightGlass.isActive()`; replaces `IslandMaterial.replay` (recorded system notification material), and the AOD dim path re-applies with the frame's doze depth instead of OEM blend calls |

User switch: **锁屏设置 → 锁屏材质 → 材质跟随 HyperLight** (`AodRenderPreferences.HYPERLIGHT_SYNC =
"hyperlight_sync"`, default **off**). It is merged by `RuntimeCustomization.loadCompiled` into
`CompiledCustomization.hyperLightGlassSync` (the wire payload and `SystemUiCustomizationValidator`
carry it), and `SystemUiLyricProjection.acceptConfiguration` calls
`HyperLightGlass.setSyncEnabled(...)`. `HyperLightGlass.isActive()` is gated by this switch, so the
card and the capsule/island stay on local materials until the user turns it on. Toggling it
re-dresses the capsule/island (`MiniPlayerRuntime.hyperLightListener`) and invalidates the card
immediately; the field is included in config backup/restore (`ConfigBackupCodec.booleanFields`).
HyperLight's own `notification_glass_unify_enabled` is off by default as well and is never written
by HyperGlow.

Scene and tint: `HyperLightScene.LOCKSCREEN` with `dozeAmount` 0 at the lock screen and the frame's
depth during the full-AOD fade (the SFG `LOCKSCREEN` branch interpolates lockscreen -> AOD
brightness); `HyperLightTint.NOTIFICATION`. The card passes `isLightBackground =
wallpaperLuminance >= 0.5`. The card's glass layer uses blur bases 36 / 500 / 100 (the SFG client
scales them by HyperLight's `glass_blur_percent` / `background_blur_percent`).

### 5.2 Behaviour and fallback

- Active only when the user switch is on, the snapshot is available, `api_version` equals the
  implemented v1 (an unknown
  version falls back to local material rather than guessing field semantics), `soft_glass_enabled`, the system Bionics flag
  (`miui.systemui.util.MiBackgroundStyle.isBionicsActive`) is on (when that class resolves), and
  the 8 HyperOS `View` methods resolve (`setMiGlass`, `setMiGlassBlurRadius`, `setMiGlassSdfMaxSize`,
  `setMiViewMaterialType`, `setPassWindowBlurEnabled`, `setMiViewBlurMode`,
  `setMiBackgroundBlurMode`, `setMiBackgroundBlurRadius`).
- Every managed view is tagged `0x484C5347` ("HLSG"): HyperLight's hooks early-return on it, so the
  parameters are applied once by us. `release()` clears the tag, sets material type 0 and restores
  the original outline.
- Re-applied on layout size changes (the SDF max size must follow the view), and on snapshot
  changes: the card invalidates; `MiniPlayerRuntime` re-dresses every attached view in
  `dressedViews`. The SFG `shouldApply` equivalent (a hash of params + size + blur radii) keeps
  repeated writes off the RenderNode.
- `liquid_glass_enabled` is informational only: SFG gives soft-glass parameters; with HyperLight's
  liquid glass on (`soft_glass_enabled` off) the local material stays.

### 5.3 Not covered

- Multi-line background (`LyricBlurSurfaceView`): a `SurfaceView` with API 37 `setBlurRegions`
  (compositor blur). Bionics glass is a RenderNode material and cannot be put on a `SurfaceView`'s
  surface; switching it to a normal View with MiGlass would lose the compositor blur regions.
- App-side glass (`ui/AppGlassMaterial`, Miuix): separate process; would need `<queries>` and is
  outside the lock-screen unification.

### 5.4 Device checklist

0. Fresh/upgraded install: 锁屏设置 → 锁屏材质 → 材质跟随 HyperLight is off; with HyperLight soft
   glass on, the card and capsule keep local materials (log `[HyperLightGlass] ... sync=false`).
1. Turn 材质跟随 HyperLight on (HyperLight installed and soft glass on, lockscreen lyric card
   material != solid): card shows HyperLight's soft glass; HyperLight's sliders (light, refraction,
   tint, blur %) change it live; the capsule/island logs `wore=hyperlight`.
2. Switch off, or HyperLight soft glass off / HyperLight not installed / system advanced material
   off: local card material is back unchanged.
3. Capsule, notification/focus islands, small island and shortcut discs match the system glass;
   HyperLight's AOD brightness setting is followed through the full-AOD fade; no double dim.
4. Card material switched to solid: solid card unchanged; switching back restores HyperLight glass.
5. Rotating / changing lyric line count resizes the card glass without edge/outline lag (SDF size
   follows layout).
6. `adb logcat | grep HyperLightGlass`: snapshot revision lines on slider moves; no repeated
   `apply failed`.
