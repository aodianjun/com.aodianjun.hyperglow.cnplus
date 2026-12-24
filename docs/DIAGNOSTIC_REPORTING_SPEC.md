# HyperGlow Diagnostic Reporting Spec

# English / 英文

Status: implementation contract

HyperGlow can submit one user-triggered private report to the self-hosted anonymous Hub configured
in Cloud settings (the Hub stores it in a private GitHub repository), or finalize it locally when
no Hub is configured. The app never uploads in the background, creates a GitHub issue
automatically, reads arbitrary files, or accepts server-controlled hook configuration.

## User flow

1. The user opens `Report a problem`, selects a category, and enters a nonblank description bounded
   to 4,000 UTF-8 bytes. The multiline field is top-aligned, uses a disappearing task placeholder,
   and shows a live compact byte counter at its bottom end.
2. Compatibility reports run a fixed root-access check and use current metadata immediately when
   setup is healthy. If setup is failed because `capability_report` or `systemui_hook` is missing,
   Compatibility starts the same guided capture as runtime failures:
   start, reproduce outside HyperGlow, reopen diagnostics, then finish.
3. The app shows a readable, pretty-printed view of the included JSON plus a concise link to the
   public diagnostic data policy before upload.
4. The user accepts retention and manually uploads once. If Cloud settings has an anonymous upload
   URL, the app POSTs to `{endpoint}/api/reports`; otherwise the receipt is generated locally. A
   manual retry reuses the same random `R1-` Crockford Base32 report ID.
5. A successful receipt shows the report ID and data-policy link. The GitHub action opens a formatted
   public issue draft containing the description, report ID, app version, device model, and
   compatibility summary only. The submitted JSON remains viewable and may be explicitly exported
   through Android's system file picker.

Pending local report data expires after 30 minutes. Cancellation, timeout, or successful upload
restores the diagnostic-logging value that existed before capture and deletes temporary report data.

## Intake contract

- Upload endpoint: the anonymous upload URL(s) configured in Cloud settings. The app POSTs to
  `{endpoint}/api/reports` with `X-HyperGlow-Device`; the primary endpoint falls back to the backup
  endpoint on network, timeout, 429, 503, 5xx, or invalid-receipt failures. With no endpoint
  configured, the app generates the receipt locally and makes no network request.
- The anonymous Hub uses its server-side token to write `report-<reportId>.json` as a Release asset
  in the private GitHub repository configured by `REPORT_REPO`; the repository must be private.
  Request body: the compact `DiagnosticReportEnvelope` JSON, client limit 384 KiB UTF-8.
- Envelope versions are `envelopeVersion=1`, `product=hyperglow`, and
  `productReportVersion=2` with a valid `R1-` Crockford Base32 `reportId`.
- HTTPS `POST`, `application/json`, no redirects, credentials, or embedded secret on the app side.
  Timeouts and all non-success responses remain distinct user-visible failures; a failed upload
  keeps the draft and reuses the same report ID on retry.
- Success accepts `201` for a new report and `200` for an identical-ID retry. `400`, `409`, `413`,
  `429`, `500`, `502`, `503`, redirects, timeouts, and other 5xx responses remain distinct
  user-visible failures.
- The legacy build-time `DIAGNOSTIC_INTAKE_URL` (`https://reports.eza.dpdns.org/v1/reports`) and
  `DiagnosticUploader` code are retained for reference but are not invoked by the current UI.

## Collected data

All accepted report data is retained indefinitely until a maintainer manually deletes or redacts it:

- HyperGlow version/build type;
- manufacturer, brand, model, device, product, Android build/security/fingerprint, locales;
- fixed-allowlist Xiaomi properties;
- HyperGlow, SystemUI, Xiaomi AOD, Spotify, and Spicy EX package versions;
- capability protocol/age, effective profile state, raw symbol probes, resolved capabilities;
- configured surface flags, callback presence, and privacy-safe active lyric-producer status/age
  (whichever of Spicy EX, Lyricon, SuperLyric, or LyricInfo is feeding lyrics);
- capture outcome, root status, command failures, and truncation flags.
- bounded setup state and failure keys for root, SystemUI hook/report, verified profile, lyric
  producer bridge, and required package presence/version metadata. Spotify is only a required
  package while no alternate lyric source is connected.
- three Spicy EX setup status tokens read by a fixed read-only root probe: whether the module is
  registered/enabled in LSPosed for the current user, whether `com.spotify.music` is in its scope,
  and only the single HyperGlow publishing boolean from Spotify's `SpotifyPlus.xml`. The probe
  returns fixed status tokens only — no preference values, paths, or free-form content.
- current active-source track URI, title, artist, album, lyric provider/source, detected language,
  timing type, current line index, and bounded original/transliterated/translated lyric lines when
  present;
- user description;
- filtered HyperGlow logs;
- fixed SystemUI/HyperGlow process snapshot (`USER`, `UID`, `PID`, and bounded process name),
  prepended to those logs;
- fixed `/data/adb` framework evidence: LSPosed directories, matching module `module.prop`
  identity/version fields, root-solution markers, and selected LSPosed/LSPatch manager package names;
- allowed-process crash excerpt;
- HyperGlow-only LSPosed lines;
- fixed allowlist of runtime-setting values.

Never serialize artwork identity, Spotify credentials, cookies, account identity, Android ID,
serial, IMEI, Wi-Fi SSID, a complete installed-app inventory, customization documents, arbitrary
files, screenshots, full logcat, or unfiltered LSPosed logs. The process/framework evidence above
is explicitly fixed and allowlisted.
Known URI, URL, credential, and throwable-message patterns are redacted from captured lines.
Screenshots may be attached manually to the separately opened public GitHub issue when useful.

## Log retention and clearing

The App-process log mirror (`diagnostic-trace.log` plus one rotated generation) is written only
while diagnostic logging is on and stays bounded by its size cap. A user-configurable retention
period (1/3/7/15/30 days, default 7) additionally drops mirrored lines older than the cutoff;
pruning runs at process start, when the retention setting changes, and at rotation, so a
disabled toggle does not leave stale sessions on the device. "Clear logs" deletes both mirror
files after a destructive confirmation; it leaves the logging toggle and SystemUI-side hook
logs untouched, and a guided capture still in progress then reports only what is logged after
the clearing.

The "Log level" setting only filters which mirror lines are written once logging is on: errors
only / warnings and errors / normal (default) / verbose. Verbose additionally mirrors the
SystemUI-side module logs by pulling the `HyperGlow` logcat tag through root on a fixed cadence.
The toggle remains the master switch; the level never turns writing on by itself. "Export logs"
writes every retained (not yet pruned or cleared) line from both mirror files to a user-chosen
`.txt` file.

## Guided capture

Capture stores wall and elapsed start times plus the previous diagnostic-logging state. It enables
the existing runtime logging flag and publishes configuration to SystemUI. The active-capture
instruction tells the user to restart SystemUI inside the capture window so boot markers are
included, and to reproduce the failure before finishing so failure evidence lands inside the window. A non-exported alarm
expires the capture after 30 minutes; process startup also handles timeout or elapsed-clock reset.

Finish runs only fixed root commands. User text never enters a command. Each command has a five-second
timeout:

- the HyperGlow-tagged main/system logcat slice since capture started (`-T <capture-start>`),
  maximum 160 KiB, plus the app-process log mirror (maximum 96 KiB) folded into the same logs
  section;
- fixed SystemUI/HyperGlow process listing (`USER`, `UID`, `PID`, and bounded process name), merged
  into that bounded log section;
- crash-buffer blocks whose process is HyperGlow, SystemUI, or Spotify, maximum 64 KiB;
- lines from the newest LSPosed module log only, after a fixed 512 KiB tail bound, containing
  `HyperGlow` or `com.eza.hyperglow`, maximum 64 KiB;
- a fixed read-only Spicy EX setup probe (APK path and user id come from the running process, never
  from report text or imported settings) that returns only the three setup status tokens above.

Root access is probed first, and that probe is the one command with a longer window: a root manager
asks the user to approve the app and the command waits for that tap, so a five-second window would
time out and destroy a grant the user was about to give. The probe also tries the known absolute
`su` locations after `PATH`, because a manager that installs its binary outside the app's `PATH`
otherwise fails to spawn, and a spawn failure is indistinguishable from a refusal in the report.
A `su` that runs and refuses reports `denied`; a `su` that cannot be spawned at any known location,
or a probe that outruns its window, reports `error`.

Root denial produces a metadata-only report. Oversized sections preserve the first 25% and newest
75% with an explicit truncation marker. Line-based sections discard partial boundary lines so a
retained LSPosed fragment cannot lose its module-identity prefix.

SystemUI bootstrap emits a small fixed-stage series whenever trace logging is compiled in. These
events do not depend on bridge-delivered runtime diagnostic configuration, since they diagnose the
case where that bridge never connects. The first event includes the APK build code and declared
Xposed minimum/target API. Events contain only fixed stage names plus bounded build,
probe-count/profile, user, attempt, and process-class scalars; they contain no lyric, media, or
payload data.

## Compatibility status

Capability protocol v2 carries report time, effective profile state, experimental state, raw symbol
probes, and resolved capabilities. The app accepts v1 while app and SystemUI processes transition.

Runtime status is one of:

- `No SystemUI report`;
- `Verified profile`;
- `Verified profile missing symbols`;
- `Unsupported profile`;
- `Experimental eligible`;
- `Experimental active`.

Unsupported surfaces preserve stored configuration but cannot present it as active. Runtime-dependent
controls are disabled; appearance editors remain available. Experimental hook activation is outside
this checkpoint and remains fail-closed until the staged rollout prerequisites are satisfied.

---

# 中文 / Chinese

状态：实现契约

HyperGlow 可以向云端设置里自部署的匿名 Hub 提交一份由用户触发的私密报告（Hub 将其存入私有
GitHub 仓库），未配置 Hub 时则在本地定稿。app 从不在后台上传、自动创建 GitHub issue、
读取任意文件，也不接受由服务器控制的 hook 配置。

## 用户流程

1. 用户打开 `Report a problem`，选择一个分类，并填写一段限制为 4,000 UTF-8 字节的非空描述。
   多行输入框顶部对齐，使用输入后消失的任务占位符，并在其底端显示一个紧凑的实时字节
   计数器。
2. 兼容性报告会执行固定的 root 权限检查，并在环境健康时立即使用当前元数据。如果环境因
   缺少 `capability_report` 或 `systemui_hook` 而处于失败状态，兼容性会启动与运行时故障
   相同的引导采集：开始，在 HyperGlow 之外复现问题，重新打开诊断，然后完成。
3. 上传前，app 会展示一份可读的、格式化打印的 JSON 内容视图，并附带指向公开诊断数据政策
   的简明链接。
4. 用户同意数据保留并手动上传一次。如果云端设置填了匿名上传地址，app 会 POST 到
   `{endpoint}/api/reports`；没填则在本地生成回执。手动重试会复用同一个随机的 `R1-`
   Crockford Base32 报告 ID。
5. 成功回执会显示报告 ID 与数据政策链接。GitHub action 会打开一个格式化的公开 issue
   草稿，其中仅包含描述、报告 ID、app 版本、设备型号与兼容性摘要。已提交的 JSON 仍可
   查看，并可通过 Android 系统文件选择器显式导出。

待处理的本地报告数据会在 30 分钟后过期。取消、超时或上传成功都会恢复采集之前存在的
诊断日志值，并删除临时报告数据。

## Intake 契约

- 上传端点：云端设置里配置的匿名上传地址。app POST 到 `{endpoint}/api/reports`，携带
  `X-HyperGlow-Device`；主地址在 NETWORK、TIMEOUT、429、503、5xx 或无效回执时回退备用
  地址。没有配置地址时，app 在本地生成回执，不发任何网络请求。
- 匿名 Hub 用服务端 Token 把 `report-<reportId>.json` 写成 `REPORT_REPO` 指定私有 GitHub
  仓库的 Release 资产；仓库必须是 private。请求体为紧凑的 `DiagnosticReportEnvelope` JSON，
  客户端上限 384 KiB UTF-8。
- 信封版本为 `envelopeVersion=1`、`product=hyperglow` 与 `productReportVersion=2`，并带
  合法的 `R1-` Crockford Base32 `reportId`。
- App 侧使用 HTTPS `POST`、`application/json`，无重定向、无凭据、无内嵌密钥。超时与所有
  非成功响应都是独立的用户可见失败；上传失败会保留草稿，重试复用同一报告 ID。
- 成功时，新报告接受 `201`，相同 ID 的重试接受 `200`。`400`、`409`、`413`、`429`、
  `500`、`502`、`503`、重定向、超时以及其他 5xx 响应仍是彼此独立、用户可见的失败。
- 历史构建期 `DIAGNOSTIC_INTAKE_URL`（`https://reports.eza.dpdns.org/v1/reports`）与
  `DiagnosticUploader` 代码仅保留作参考，当前 UI 不调用。

## 采集的数据

所有被接受的报告数据都会无限期保留，直到维护者手动删除或脱敏：

- HyperGlow 版本/构建类型；
- 厂商、品牌、型号、设备、产品、Android 构建/安全补丁/指纹、语言区域；
- 固定白名单的 Xiaomi 属性；
- HyperGlow、SystemUI、Xiaomi AOD、Spotify 与 Spicy EX 的软件包版本；
- capability 协议/时效、生效 profile 状态、原始符号 probe、解析出的 capability；
- 已配置的 surface 开关、回调存在性以及隐私安全的活跃歌词生产者状态/时效（Spicy EX、
  Lyricon、SuperLyric 或 LyricInfo 中当前正在供给歌词的那个源）；
- 采集结果、root 状态、命令失败与截断标记。
- 受限的环境状态与失败键，涵盖 root、SystemUI hook/报告、已验证 profile、歌词生产者
  bridge 以及必需软件包的存在性/版本元数据。仅当没有任何备用歌词源连接时，Spotify 才是
  必需软件包；
- 三个 Spicy EX 环境状态令牌，由固定只读的 root 探针读取：模块是否在当前用户的 LSPosed 中
  注册/启用、`com.spotify.music` 是否在其作用域内，以及仅从 Spotify 的 `SpotifyPlus.xml`
  取 HyperGlow 发布的单个布尔值。探针只返回固定的状态令牌——不含任何偏好值、路径或自由文本。
- 当前活跃源的曲目 URI、标题、艺术家、专辑、歌词提供者/来源、检测到的语言、时序类型、
  当前行索引，以及存在时受限的原文/音译/翻译歌词行；
- 用户描述；
- 过滤后的 HyperGlow 日志；
- 固定的 SystemUI/HyperGlow 进程快照（`USER`、`UID`、`PID` 与受限的进程名），前置到这些
  日志之前；
- 固定的 `/data/adb` 框架凭据：LSPosed 目录、匹配的模块 `module.prop` 身份/版本字段、
  root 方案标记以及选定的 LSPosed/LSPatch 管理器包名；
- 允许进程的崩溃摘录；
- 仅与 HyperGlow 相关的 LSPosed 行；
- 固定的运行时设置值白名单。

绝不序列化封面图标识、Spotify 凭据、cookie、账号身份、Android ID、序列号、IMEI、
Wi-Fi SSID、完整的已安装应用清单、自定义文档、任意文件、截图、完整 logcat 或未过滤的
LSPosed 日志。上述进程/框架凭据是显式固定且在白名单内的。
已知的 URI、URL、凭据与 throwable 消息模式会从采集的行中脱敏。
截图可在单独打开的公开 GitHub issue 中按需手动附加。

## 日志保留与清除

App 进程日志镜像（`diagnostic-trace.log` 加一次轮转）只在诊断日志开启期间写入并受容量
上限约束。用户可配置保留期限（1/3/7/15/30 天，默认 7 天），超过截止点的镜像行会被清理；
清理在进程启动、保留期限变更与轮转时执行，因此关闭开关也不会把旧会话留在设备上。
「清除日志」经破坏性确认后删除两个镜像文件；不动日志开关与 SystemUI 侧 hook 日志，
采集进行中执行清除后报告的镜像段只含清除之后的行。

「日志等级」只在日志开启后过滤写入镜像的行：仅错误 / 警告与错误 / 正常（默认）/ 详细。
「详细」会额外以 root 按固定周期拉取 `HyperGlow` tag 的 logcat，把 SystemUI 侧模块日志一并
镜像落盘。开关仍是总闸，等级本身不会打开写入。「导出日志」把两个镜像文件里全部尚未修剪或
清除的行写入用户选定的 `.txt` 文件。

## 引导采集

采集会存储起始的墙上时间与流逝时间，以及之前的诊断日志开关状态。它会启用既有的运行时
日志开关并向 SystemUI 发布配置。采集进行中的提示会告知用户在采集窗口内重启 SystemUI，
以包含启动标记，并在完成前复现故障，使故障证据落在窗口之内。一个未导出的 alarm
会在 30 分钟后使采集过期；进程启动时同样会处理超时或流逝时钟重置。

完成操作只运行固定的 root 命令。用户文本永远不会进入命令。每条命令的超时时间为
5 秒：

- 自采集开始以来带 HyperGlow 标签的 main/system logcat 切片（`-T <capture-start>`），
  最大 160 KiB，外加 App 进程日志镜像（最大 96 KiB），并入同一受限日志段；
- 固定的 SystemUI/HyperGlow 进程列表（`USER`、`UID`、`PID` 与受限的进程名），合并进该
  受限的日志段；
- 进程为 HyperGlow、SystemUI 或 Spotify 的 crash 缓冲区块，最大 64 KiB；
- 仅来自最新 LSPosed 模块日志、经固定 512 KiB 尾部截取后包含 `HyperGlow` 或
  `com.eza.hyperglow` 的行，最大 64 KiB。
- 固定的只读 Spicy EX 环境探针（APK 路径与用户 id 取自运行中的进程，绝不来自报告文本或
  导入的设置），只返回上述三个环境状态令牌。

root 权限探测最先执行，且它是唯一拥有更长窗口的命令：root 管理器会要求用户批准本应用、
命令要等用户那一次点击，因此 5 秒窗口会超时并毁掉一次用户正要给出的授权。探测还会在
`PATH` 之后再试已知的 `su` 绝对路径，因为把二进制装到应用 `PATH` 之外的管理器否则无法
spawn，而在报告里 spawn 失败与拒绝无从区分。运行起来但拒绝的 `su` 报 `denied`；在任何已知
位置都无法 spawn 的 `su`，或跑过了自己窗口的探测，报 `error`。

root 被拒绝时生成仅含元数据的报告。超限的段落会保留最前 25% 与最新 75%，并附带显式
截断标记。基于行的段落会丢弃不完整的边界行，确保被保留的 LSPosed 片段不会丢失其模块
身份前缀。

只要编译时启用了 trace 日志，SystemUI 引导阶段就会输出一组少量固定阶段的事件。这些事件
不依赖经 bridge 下发的运行时诊断配置，因为它们要诊断的正是该 bridge 从未连接的情形。
第一个事件包含 APK 构建号与声明的 Xposed 最低/目标 API。事件只包含固定的阶段名，以及
受限的构建、probe 数量/profile、用户、尝试次数与进程类别等标量；不含任何歌词、媒体或
负载数据。

## 兼容性状态

capability 协议 v2 携带上报时间、生效 profile 状态、实验性状态、原始符号 probe 以及
解析出的 capability。app 在 app 与 SystemUI 进程过渡期间接受 v1。

运行时状态为以下之一：

- `No SystemUI report`（无 SystemUI 报告）；
- `Verified profile`（已验证 profile）；
- `Verified profile missing symbols`（已验证 profile 缺少符号）；
- `Unsupported profile`（不受支持的 profile）；
- `Experimental eligible`（实验性可用）；
- `Experimental active`（实验性已启用）。

不受支持的 surface 会保留已存储的配置，但无法将其呈现为激活状态。依赖运行时的控件会被
禁用；外观编辑器保持可用。实验性 hook 的激活不在本检查点范围内，在满足分阶段推出的前置
条件之前保持 fail-closed。
