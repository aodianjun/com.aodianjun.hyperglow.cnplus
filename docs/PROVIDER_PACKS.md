# Provider Pack（官方音乐 App 接入包）

Provider Pack 让 HyperGlow CN+ 在不安装外部 Lyricon / Provider APK 的前提下，直接在目标音乐 App
进程里采集歌词并交给内置的 Lyricon Central，再由现有 `LyriconLyricProducer` / HMC 等链路消费。

## 链路

```
设置 → 官方 Provider 插件（ProviderPackScreen）
  │  选取本地 ZIP → 验签（Ed25519）→ 写入私有目录
  │  同步 Remote Preferences（provider_packs）与 Remote Files（provider-<id>-<versionCode>.pack）
  ▼
目标音乐 App 进程
  HookEntry.onPackageLoaded()
  → ProviderPackRuntime.installIfAvailable()
      读 Remote Preferences：启用状态 / 版本 / active_file_<package>
      module.openRemoteFile() 读包 → ProviderPackVerifier.verify()
      InMemoryDexClassLoader(dexFiles, moduleClassLoader)
      entryClass 的 INSTANCE 或无参构造 → ProviderPackPlugin.install(host)
      TargetCrashRecorder.install(packageName, processName)
  ▼
ProviderPackHost（Hook / 应用上下文 / 日志）→ Pack 在目标进程内完成采集与转发
```

- 包代码只依赖 `com.eza.hyperglow.provider.ProviderPackPlugin` / `ProviderPackHost` /
  `ProviderPackHooker` / `ProviderPackCall` 等宿主接口，不直接引用 libxposed 类型。
- 宿主负责全部 `module.hook(...)`、`ExceptionMode.PROTECTIVE` 与卸载；热重载时
  `HookEntry.onHotReloading` 调用 `ProviderPackRuntime.releaseAll()`。
- 目标进程未捕获异常会经 `TargetCrashRecorder` 写入模块日志后再原样交给原处理器，不吞异常、
  不使用 HiddenApiBypass。

## 包格式

签名的 ZIP 只能包含以下条目（大小上限：包 16 MiB、manifest 64 KiB、单 DEX 12 MiB、
总 DEX 48 MiB、最多 10 个 DEX、签名 256 B）：

```
manifest.json        UTF-8 JSON（ProviderPackManifest）
classes.dex          主 DEX
classes2.dex …       可选多 DEX，编号必须连续
signature.ed25519    Ed25519 分离签名
```

`manifest.json` 示例：

```json
{
  "schemaVersion": 1,
  "pluginApiVersion": 1,
  "pluginId": "qqmusic",
  "displayName": "QQ音乐 & 小米音乐",
  "versionName": "1.0.0",
  "versionCode": 1,
  "minCoreVersionCode": 302,
  "entryClass": "com.eza.hyperglow.providers.qqmusic.ProviderEntry",
  "providerPackageName": "com.eza.hyperglow.provider.qqmusic",
  "targetPackages": ["com.tencent.qqmusic", "com.miui.player", "com.tencent.qqmusicpad"],
  "classesSha256": "<classes.dex 的 SHA-256 hex>",
  "dexSha256": { "classes.dex": "<hex>" }
}
```

校验规则（`ProviderPackVerifier`）：

- `schemaVersion == 1`，`pluginApiVersion` 在 `ProviderPackPolicy.PLUGIN_API_SUPPORTED_RANGE`；
- `minCoreVersionCode <= BuildConfig.VERSION_CODE`；
- `pluginId` 必须在内置目录 `OfficialProviderCatalog.definitions` 中；
- `entryClass` 以 `com.eza.hyperglow.providers.` 开头；
- `providerPackageName == "com.eza.hyperglow.provider." + pluginId`；
- `targetPackages` 非空且与目录兼容，`expectedTargetPackage` 必须属于 `targetPackages` 且其目录 id 匹配；
- DEX 摘要与 `classesSha256` / `dexSha256` 匹配；
- 签名载荷 = `manifest.json 原始字节`，随后每个 DEX 前加一个 0 字节再写 DEX 原始字节
  （`ProviderPackVerifier.signaturePayload`），使用固定公钥验签。

## 签名密钥

`ProviderPackPolicy.PUBLIC_KEY_DER_BASE64` 目前是仓库内的**开发占位公钥**（X.509 SPKI DER 的
Base64）。正式发布前必须替换为 HyperGlow CN+ 自己的 Ed25519 公钥，私钥只保存在发布环境，不入库。

```bash
# 生产密钥（仅示例，私钥务必离线/CI secret 保存）
openssl genpkey -algorithm ED25519 -out provider-pack-signing.pem
openssl pkey -in provider-pack-signing.pem -pubout -outform DER | base64 -w0
# 把输出写入 ProviderPackPolicy.PUBLIC_KEY_DER_BASE64
```

签名载荷按上面的规则拼接后：

```bash
openssl pkeyutl -sign -rawin -inkey provider-pack-signing.pem -in payload.bin -out signature.ed25519
```

## 目录与作用域

`OfficialProviderCatalog` 内置允许列表（id / 目标包 / 次要进程）：

- `applemusic`：`com.apple.android.music`
- `netease`：`com.netease.cloudmusic`、`com.hihonor.cloudmusic`
- `qqmusic`：`com.tencent.qqmusic`、`com.tencent.qqmusicpad`、`com.miui.player`、`com.tencent.freemusic`
  （次要进程 `com.tencent.qqmusic:QQPlayerService`、`com.miui.player:remote`）
- `kugou`：`com.kugou.android`、`com.kugou.android.lite`（及各自 `:support` 进程）
- `kuwo`：`cn.kuwo.player`、`cn.wenyu.bodian`（次要进程 `cn.wenyu.bodian:service`）
- `spotify`、`lxmusic`、`poweramp`、`salt-player`、`musicfree`、`gramophone`、`symfonium`
- `qishui`：`com.luna.music`（`systemMediaRuntime = true`，当前运行时不会在 App 进程加载它）

启用某个已安装的 Provider Pack 后，如果目标 App 已安装且模块作用域未勾选，管理页会显示缺失并
通过 `XposedService.requestScope` 请求；用户需要在 LSPosed 中确认。目标 App 首次加载或升级后
需重启对应 App 进程。

## 官方 HLE Provider Pack（兼容下载）

- CN+ 兼容 HyperLyrics Enhanced 官方 Provider Pack（`.hlp`）：沿用
  [HLE-Providers](https://github.com/juren233/HLE-Providers) 的 Ed25519 签名公钥、
  Provider API v3 宿主接口与目标 App 进程加载链路；内置
  `com.juren233.hyperlyricsenhanced.provider` 兼容层（Apache-2.0 源码移植）。
- 管理页「官方 Provider Pack（HLE 兼容）」读取 HLE-Providers 公开目录（优先
  `https://hleplugins.juren233.top/catalog/`，含 `catalog.json` + `catalog.sig`），
  验目录签名后列出各播放器版本；点击下载 `.hlp`，先校验目录 SHA-256，再走
  `ProviderPackVerifier`（HLE 公钥 + API v3 + `minCoreVersionCode`）安装到 Remote Files。
- 兼容层实现 HLE 8.5.0 的 API v3 宿主（含 DexKit 解析/缓存、MediaSession、Hook 生命周期）；
  CN+ 的 `libdexkit.so` 不从 APK 解压到 `nativeLibraryDir`，兼容层复用
  `DexKitRuntime` 的 APK 提取路径加载原生库。
- HLE 通过 `RemotePlayer.sendText` 发送的保留控制帧（下一首 / 动态封面，`HLE_OFFICIAL_*`
  前缀）在 Pack 运行时的出口 Hook 中拦截：同时 Hook SDK 的 `ReplayingPlayer.sendText`
  与 `AidlRemotePlayer.sendText`，命中保留帧时直接返回成功而不写入歌词通道，避免旧版
  Lyricon Central 把控制帧当作纯文本歌词显示成乱码。
- 暂未覆盖：`qishui`（HLE 的 `systemMediaRuntime` 是 SystemUI 侧运行时，CN+ 尚未移植，
  因此不在官方下载列表展示，即使安装也不会加载）；Apple Music 等其它 HLE 官方 Pack
  按普通目标 App Provider 加载。
- CN+ 原生格式（`com.eza.hyperglow.providers.*`）仍接受本地签名 ZIP，其公钥常量
  （`ProviderPackPolicy.PUBLIC_KEY_DER_BASE64`）是开发占位值，正式发原生包前必须替换。

## 当前边界

- 没有 Pack 时不会影响现有 Lyricon / SuperLyric / LyricInfo / Spicy / HMC 源。
- 本版本只保留当前已安装版本；崩溃回滚上一版、HLE 的自动更新 Worker 与后台检查尚未移植。
- 目标 App 的 Hook 适配属于各 Pack 自己的实现，升级音乐 App 后需要 Pack 侧跟进。
