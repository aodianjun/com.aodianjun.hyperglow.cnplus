# 音乐频谱契约（Spectrum Contract v2）

> 参考项目 [`hyper-instrument/hyper-spectrum`](https://github.com/hyper-instrument/hyper-spectrum)
> 是 XAS/XANES 科学光谱运行时，不含音频捕获或可视化代码。本实现只借用其工程原则：
> 版本化契约、确定性管线、边界 fail-closed。

## 1. 三种数据源

### 1.1 音乐律动（默认，不监听）

- 只读歌词快照的 `playbackActive`：为真才出频谱，为假立即衰减。
- `playbackActive` 由歌词源（Spotify / QQ 音乐 / 网易云 / 酷狗等音乐 App）发布，
  因此不会对通知音、系统提示音、通话起反应。
- 不申请 `RECORD_AUDIO`、不启动 MediaProjection、不采集任何音频。
- 律动是确定性合成：单调时钟 + 约 109 BPM 脉冲包络 + 低频偏置 + 哈希噪声，
  暂停即衰减到零。

### 1.2 SystemUI 特权回环（`loopback`，移植 HyperWave）

- 设置页「频谱数据源」选 `loopback` 后自动生效，不需要录音授权或 MediaProjection 弹窗。
- SystemUI 或独立的 `com.miui.aod` 息屏进程通过隐藏 `AudioMixingRule` / `AudioMix` /
  `AudioPolicy` 注册一条 `USAGE_MEDIA`、48kHz、PCM_FLOAT、单声道、`routeFlags=3`
  的 playback copy；
  `createAudioRecordSink()` 拿到 `AudioRecord`，交给 Kotlin `SpectrumAnalyzer`。
- system_server 侧 hook `AudioService.isPolicyRegisterAllowed`，只对 SystemUI / miui.aod UID
  且格式命中的单个 mix 放行；SystemUI/miui.aod 侧 hook
  `AudioMix.canBeUsedForPrivilegedMediaCapture` 与 `AudioMix$Builder.build`，
  用线程局部 exact-format 作用域放行格式校验。原始音频输出不被重定向。
- 采集只在「频谱开启 + `playbackActive` + 画布可见」时启动；AOD/锁屏两面合并
  成一个会话，全部释放后停止。
- ROM 不支持（hook 未装、AudioService 方法改名、native 拒绝）时 fail-closed，
  画布回退到 1.1 的合成律动，不崩溃、不伪造音频。
- 源项目：[`leset0ng/hyperwave`](https://github.com/leset0ng/hyperwave)（Apache-2.0）。

### 1.3 App 侧系统回放（可选监听，`capture`）

- 用户在设置页把「频谱数据源」切到 `capture`，再打开「捕获系统回放」才启用。
- MediaProjection + `AudioPlaybackCaptureConfiguration` → `AudioRecord` → FFT。
- 授权、前台服务、失败回退与 v1 相同；未选择时完全不启动。

## 2. 帧契约（capture / loopback 源）

`SpectrumFrame`：

| 字段 | 约束 |
| --- | --- |
| `protocol` | 1 |
| `sequence` | 非负单调 |
| `capturedAtElapsedMs` | `elapsedRealtime`，非负 |
| `active` | 当前是否有能量 |
| `rms` | 有限，`[0,1]` |
| `bands` | 长度 8..32，全部有限且 `[0,1]` |

- 解码时协议/长度/NaN/Inf/越界整帧丢弃；轻微越界钳制。
- 发布节流 45ms（约 20Hz）；停播发静默帧。
- 帧只走独立 AIDL 旁路，不参与歌词 revision/keepalive。

## 3. 渲染

- **背景层（默认）**：频谱画在歌词框内、文字之前，作为透明背景；不额外占高。
- **独立条带（可选）**：关闭「背景层」后画在歌词块下方，按 `heightPercent` 预留高度
  （基准 50dp；100% = 50dp）。多行歌词栈没有歌词框，固定使用独立条带，不提供背景层选项。
- 样式：
  - `bars`：底部向上的柱状 + 峰值帽；
  - `mirror`：以歌词框/条带垂直中心为轴上下对称，并画一条淡中轴线；
  - `line`：横向平滑曲线（Catmull-Rom 转三次贝塞尔，经过每个采样点）。
- **音乐进度条（`progressBar`，仅息屏）**：按快照的 `positionMs` / `durationMs` 外推
  （与歌词扫光同源）绘制轨道托底 + 进度填充 + 圆点游标，配色与波形同源。
  - 三种样式都不再画轨道/填充横线，也不画圆点或光柱等额外游标；进度完全由「已走部分
    高亮」表达，已播/未播的边界由明暗分界呈现：
  - `bars`：进度 x 左侧（柱心 ≤ 进度 x）的柱与峰值帽用进度高亮强度重画，未走到的柱
    保持频谱原透明度；
  - `line`：已播段（左止进度 x）先宽描 6dp 外发光再叠 2.5dp 高亮线，未播段保持原透明度；
  - `mirror`：与 `bars` 同口径，进度 x 左侧（柱心 ≤ 进度 x）的柱用进度高亮强度重画；
    开启进度条时不再另画中轴线。
  - 进度条与已走柱/已播段的高亮强度不跟随 `opacity` 变暗：按最低 0.72 强度托底
    （`opacity=40%` 时约 83%），保证低透明度频谱下进度仍清晰；圆点中心按当前可见裁剪区
    （含 `yOffsetPercent` 平移后）钳制，避免向下偏移时圆点/轨道被裁半。
  - 进度条不随采集帧衰减：暂停/停播后波形淡出，进度条停在当前播放位置；`durationMs <= 0`
    或 `progressBar=false` 时不绘制。锁屏原版、多行栈与内嵌媒体卡不消费该开关（锁屏已有
    独立进度条组件）。播放中它和波形共用频谱节拍（AOD 10fps）续帧。
- 配色：`accent` / `primary` / `gradient`；透明度 `opacity`（10..100，默认 40）。
- 帧率：歌词逐字/过渡 16ms；仅频谱时 AOD 100ms（10fps）、锁屏 33ms（30fps）；
  系统省电再减半；停播衰减到零即停帧。
- 透明度只影响频谱，不改歌词颜色/发光。
- 设置页预览按同一套布局/参数绘制：`background` 背景层在歌词内容之前、`bars` 带峰值帽、
  `mirror` 带中轴线、`customColor`/`sensitivity`/`opacity`/`yOffsetPercent` 同源；
  有实时歌词时按 `playbackActive` 门控，暂停即衰减，演示态持续循环。预览侧没有
  SystemUI 回环帧，`loopback`/`capture` 源使用与实机失败回退相同的律动。
- 横屏全屏化：歌词按内容自适应放大，频谱层则以逻辑帧中心做反向缩放，按逻辑帧 1:1
  铺满屏幕；避免柱基线被全屏倍数推出画布，`yOffsetPercent` 也不会被放大倍数放大。
- 频谱四周保留 6dp 内边距（bars/mirror/line、峰值帽与中轴线同一边界），不直接贴住
  歌词框或屏幕边缘；条带模式同样在条带内缩进。

## 4. 配置

`SpectrumSpec`：

| 字段 | 默认 | 归一化 |
| --- | --- | --- |
| `enabled` | false | — |
| `source` | `rhythm` | `rhythm/loopback/capture` |
| `style` | `bars` | `bars/mirror/line` |
| `barCount` | 24 | 12..32 |
| `heightPercent` | 100 | 50..200（仅条带模式） |
| `sensitivity` | 100 | 50..200 |
| `color` | `accent` | `accent/primary/gradient` |
| `background` | true | 歌词框内透明背景；false=独立条带 |
| `opacity` | 40 | 10..100 |
| `yOffsetPercent` | 0 | -50..50，频谱整体垂直偏移（息屏可调） |
| `customColor` | `""` | `#RGB/#RRGGBB/#AARRGGBB`；空=跟随 `color` 预设 |
| `progressBar` | false | 息屏频谱内音乐进度条；默认值不编码（`@EncodeDefault(NEVER)`），关闭时 JSON 与旧版一致 |

- 关闭时 `normalizeSpectrum` 收敛到默认值，编译 JSON 省略 `spectrum` 字段，
  旧 SystemUI 的 hash 往返仍兼容。
- 开启时字段随 `CompiledCustomization` 下发；app/SystemUI 必须同版本（升级后重启 SystemUI）。

## 5. 权限与失败模式

- 默认律动：无任何音频权限。
- loopback：不申请 `RECORD_AUDIO`/MediaProjection，依赖 LSPosed 作用域包含 SystemUI、
  息屏进程（如有）与系统框架；注册策略需要 SystemUI/miui.aod UID 与匹配格式，
  失败自动回退律动。
- capture：`RECORD_AUDIO` + `FOREGROUND_SERVICE_MEDIA_PROJECTION`，用户显式授权。
- 被采集 App 禁止回放捕获（DRM 等）时无帧/静音，频谱衰减，不伪造数据。
- MediaProjection 授权不能跨进程持久化；App 进程被杀后需重新授权。
- 采集服务只在 `source=capture` 且开关打开时运行；切回律动会停止未被其他面使用的服务。

## 6. 测试

- `SpectrumAnalyzerTest`：单音落点、低频、静音、NaN/Inf。
- `SpectrumWireCodecTest`：Bundle 往返、协议/长度/NaN 拒绝、越界钳制。
- `SceneCompilerTest`：频谱归一化、widget 同步、canonicalize 保留、关闭时字段省略、
  开启时 app→JSON→SystemUI 校验 hash 一致、`loopback` 源保真与未知源回退、
  `progressBar` 开关保真。
- `AodSpectrumProgressTest`：进度比例外推/钳制/零时长回退、曲线进度插值，以及频谱配置字段透传。
