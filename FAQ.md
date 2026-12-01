# HyperGlow FAQ

# English / 英文

### It does not work on my phone

Submit a report:

**HyperGlow → Report a problem** (or the **Send compatibility report** entry, when shown)

Pick the category that matches the failure: **Compatibility**, **AOD surface**, **Lock screen
surface**, **Spotify bridge**, **System UI crash or restart**, **Configuration**, or **Other**.

A healthy-setup Compatibility report uploads current metadata immediately. Every other category
starts a guided capture: restart System UI, reproduce the failure until it is visible, then return
to HyperGlow and finish. Review the included data, accept the data policy, and upload once.

Current testing covers one device only:

- Redmi K80 Pro (`miro`).
- Android 16.
- SystemUI `16.03.251211.r` (`202501210`).
- Xiaomi AOD `DEV-2327.0.0.1-03022115` (`22327001`).

Other Xiaomi models and software versions may behave differently. Compatibility is not guaranteed.
Submit the report above so support can be evaluated from the exact SystemUI and AOD versions.

### Requirements

- Xiaomi HyperOS.
- Rooted LSPosed.
- A supported lyrics source: Spicy EX in Spotify, or Lyricon / SuperLyric / LyricInfo in the
  matching Chinese music app.
- HyperGlow scoped to System UI, Android system, and Xiaomi AOD.
- System AOD enabled for AOD lyrics.

### Which LSPosed scope?

System UI, Android system (`android`), and Xiaomi AOD (`com.miui.aod`) — all three.

Spicy EX uses a separate Spotify-only scope.

### No capability report appears

1. Launch HyperGlow once.
2. Verify LSPosed scope.
3. Reload the hooks, or use HyperGlow's restart action (System UI and AOD).
4. Reopen HyperGlow.

Still missing? Submit a compatibility report.

### No lyrics appear

Check:

- The music app is actively playing.
- The lyrics source module is installed and active (Spicy EX for Spotify; Lyricon / SuperLyric /
  LyricInfo for their apps).
- For Lyricon: either the Xposed core module (System UI scope) or the standalone
  `lyricon_service` APK shipped with lyricon-api v1.1.0 must be installed.
- For Spicy EX: the HyperGlow bridge is enabled in Spicy EX.
- HyperGlow profile supported.
- Bridge connections between the music app and SystemUI are present.
- Current track has usable lyrics.

### Does it support non-Xiaomi devices?

No.

### Does Spicy EX work?

Yes. The former Lite/Full split no longer exists; the module ships as a single Spicy EX.

### Battery or burn-in risk?

Extended AOD use consumes more power and increases display-retention risk. Prefer a finite duration
and suitable movement mode.

### Does HyperGlow download lyrics?

No. Lyrics arrive locally from the active lyrics source module (Spicy EX, Lyricon, SuperLyric, or
LyricInfo).

Network access is used only for an explicit diagnostic upload.

### Are diagnostics uploaded automatically?

No. Any diagnostic report upload requires your manual confirmation.

### What does config backup include?

**Export config** writes every app setting into one JSON file: render preferences (AOD and lock
screen appearance and behavior), the lyric layout document, the lyrics source choice, app theme
and background dim/blur, the interface language, app navigation behavior (predictive back and its
trigger threshold), diagnostic logging preferences, and settings of installed plugins (keys a
plugin declares as `backup=false` are skipped).

**Import config** restores exactly what the file contains; settings absent from an older file are
left untouched.

Resource files are not embedded in the JSON: custom fonts, the app background image, and plugin
installations need to be moved over manually. Until a custom font file is imported on the target
device its selection falls back to a built-in font; the background image toggle resets itself when
the image file is missing.

---

# 中文 / Chinese

### 在我的手机上不起作用

请提交报告：

**HyperGlow → 报告问题（Report a problem）**（或应用显示的**发送兼容性报告（Send compatibility report）**入口）

选择与故障匹配的分类：**兼容性（Compatibility）**、**AOD 表面（AOD surface）**、**锁屏表面
（Lock screen surface）**、**Spotify 桥接（Spotify bridge）**、**System UI 崩溃或重启（System UI
crash or restart）**、**配置（Configuration）**或**其他（Other）**。

环境正常的兼容性报告会立即上传当前元数据；其余所有分类都会启动引导采集：重启系统界面、
复现故障直到其可见，然后回到 HyperGlow 完成采集。检查包含的数据、接受数据政策后单次上传。

目前的测试仅覆盖一台设备：

- Redmi K80 Pro（`miro`）。
- Android 16。
- SystemUI `16.03.251211.r`（`202501210`）。
- Xiaomi AOD `DEV-2327.0.0.1-03022115`（`22327001`）。

其他 Xiaomi 机型和软件版本的表现可能有所不同，不保证兼容性。
请提交上述报告，以便根据确切的 SystemUI 和 AOD 版本评估能否提供支持。

### 前置要求

- Xiaomi HyperOS。
- 已 root 的 LSPosed。
- 受支持的歌词源：Spotify 使用 Spicy EX，或对应中文音乐 App 使用 Lyricon / SuperLyric /
  LyricInfo。
- HyperGlow 作用域已限定为 System UI、Android 系统与 Xiaomi AOD。
- 已启用系统 AOD 以显示 AOD 歌词。

### LSPosed 作用域选什么？

System UI、Android 系统（`android`）与 Xiaomi AOD（`com.miui.aod`）——三个都要选。

Spicy EX 使用单独的、仅限 Spotify 的作用域。

### 没有出现能力报告

1. 启动一次 HyperGlow。
2. 检查 LSPosed 作用域。
3. 重新加载 hook，或使用 HyperGlow 内的重启动作（系统界面与 AOD）。
4. 重新打开 HyperGlow。

仍然没有出现？请提交兼容性报告。

### 没有歌词显示

请检查：

- 音乐 App 正在播放。
- 歌词源模块已安装并启用（Spotify 用 Spicy EX；Lyricon / SuperLyric / LyricInfo 用于各自的
  App）。
- 若使用 Lyricon：需安装词幕 core 模块（作用域 System UI）或 lyricon-api v1.1.0 提供的
  独立 `lyricon_service` APK。
- 若使用 Spicy EX：Spicy EX 中的 HyperGlow 桥接已启用。
- HyperGlow 配置文件受支持。
- 音乐 App 与 SystemUI 的桥接连接已建立。
- 当前曲目有可用的歌词。

### 支持非 Xiaomi 设备吗？

不支持。

### Spicy EX 能用吗？

能用。原先的 Lite/Full 之分已不存在，模块以单一的 Spicy EX 发布。

### 耗电或烧屏风险？

长时间使用 AOD 会消耗更多电量并加大显示残留（烧屏）风险。
建议选用有限的显示时长和合适的移动模式。

### HyperGlow 会下载歌词吗？

不会。歌词由当前启用的歌词源模块（Spicy EX、Lyricon、SuperLyric 或 LyricInfo）在本地传送。

网络访问仅用于您明确发起的诊断上传。

### 诊断数据会自动上传吗？

不会。任何诊断报告的上传都需要您手动确认。

### 配置备份包含哪些内容？

**导出配置**会把全部应用设置写入一个 JSON 文件：渲染偏好（息屏与锁屏的外观与行为）、
歌词布局文档、歌词源选择、应用主题与背景压暗/模糊、界面语言、界面导航（预测性返回与返回触发
阈值）、诊断日志偏好，以及已安装插件的设置（插件标记为 `backup=false` 的键不参与）。

**导入配置**只恢复文件里实际包含的内容；旧文件没有的设置项保持现状、不会被清成默认值。

资源文件不进 JSON：自定义字体、应用背景图片、插件安装包需要手动迁移。目标设备上
自定义字体文件缺失时，该字体选择会回退到内置字体；背景图片缺失时背景开关会自动复位。
