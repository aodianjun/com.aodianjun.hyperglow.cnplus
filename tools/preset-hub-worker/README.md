# HyperGlow 配置预设匿名 Hub

一个 Cloudflare Worker：给 App 提供**不需要 GitHub Token** 的匿名上传接口，Worker 在服务端持有
GitHub Token，校验后直接更新仓库的 `presets` Release 资产。读取仍然走公开 Release，不需要签名。

## 部署

```bash
cd tools/preset-hub-worker
npm install -g wrangler        # 只需一次；或 npx wrangler
wrangler login                 # 登录你的 Cloudflare 账号
```

1. 建一个 fine-grained GitHub Token：仓库 `aodianjun/com.aodianjun.hyperglow.cnplus`，
   权限 **Contents: Read and write**。
2. 把 Token 放进 Worker secret（不要写进 wrangler.toml）：
   ```bash
   wrangler secret put GITHUB_TOKEN
   ```
3. 设备签名密钥 + 可选限流/恢复：
   ```bash
   # 必配：用于 HMAC 设备签名；不要写进 wrangler.toml
   wrangler secret put DEVICE_SIGNATURE_SECRET
   # 可选：旧部署迁移时保留，作为 DEVICE_SIGNATURE_SECRET 的回退
   wrangler secret put OWNER_SALT
   # 必配：私有安全校验服务（规则/代码在私有仓库）
   wrangler secret put PRESET_VALIDATOR_URL
   wrangler secret put PRESET_VALIDATOR_TOKEN

   wrangler kv namespace create RATE_LIMIT
   # 把输出的 id 填到 wrangler.toml 的 [[kv_namespaces]]
   ```
   绑定 KV 后：每 IP 每小时 10 次限流；删除旧资产前会写一份 `manifest_backup`，
   若上传新资产失败，下一次上传会从备份恢复整份清单。不绑 KV 也能用，但没有限流/恢复。
4. 可选：报告问题匿名上传（发到**私人仓库**）。在 `wrangler.toml` 配 `REPORT_REPO`，
   需要时给该私有仓库单独配 `REPORT_TOKEN` secret（不配则回落到 `GITHUB_TOKEN`，
   但默认的 `GITHUB_TOKEN` 只授权了公开预设仓库）：
   ```bash
   wrangler secret put REPORT_TOKEN
   # wrangler.toml:
   # REPORT_REPO = "your-account/private-reports"
   # REPORT_TAG = "reports"
   ```
   没配 `REPORT_REPO` 时 `/api/reports` 返回 `500 server_not_configured`，不影响预设功能。
   报告仓库必须是私有仓库（Worker 会调 GitHub API 确认 `private: true`，公开仓库直接拒绝）。
5. 部署：
   ```bash
   wrangler deploy
   ```
   得到 `https://hyperglow-preset-hub.<your-subdomain>.workers.dev`。

## 接入 App

设置 → 配置预设 → 云端「设置」：

- 仓库/标签保持默认，或改成你自己的；
- **匿名上传地址** 填 Worker 根地址（不带 `/api/presets`）；
- 本机不再需要 GitHub Token。

之后本地预设详情点「上传到云端」，选择要公开的分节即可。Worker 会自动创建/更新
`presets` 预发布 Release 与 `presets.json` 资产。

## API

### `POST /api/presets`

请求头：

- `Content-Type: application/json`
- `X-HyperGlow-Device: <64 位小写 hex，App 用 root 读取设备码后在本机 SHA-256>`
- 可选 `X-HyperGlow-Legacy-Device: <旧版 UUID，仅用于迁移旧 owner 归属>`

请求体：

```json
{
  "id": "本机 UUID（可选；缺省由 Worker 生成）",
  "name": "预设名（≤20）",
  "note": "备注（≤60，可空）",
  "author": "署名（≤20，可空）",
  "payload": {
    "format": "hyperglow-config-backup",
    "version": 1,
    "customization": { "...": "..." }
  }
}
```

`payload` 可以带任意合法的顶层分节。Hub 不做已知键白名单：分节名只需匹配
`[A-Za-z][A-Za-z0-9_.-]{0,63}`，最多 64 个，值为 `null` 会被拒绝。这样 App 以后新增的设置面
不用先改 Hub 就能上传；`pluginSettings` 同样被接受，但 App 上传弹窗默认不勾选
（可能含 API Key/令牌），只有用户明确选择才会进入公开清单。清单读取端也原样保留未知分节。

成功：`200 {"ok":true,"id":"...","updatedAt":169...}`。

失败：

| HTTP | error | 含义 |
| --- | --- | --- |
| 400 | `invalid_json` / `invalid_preset` / `invalid_device` | 请求不合法 |
| 403 | `unsafe_payload` / `device_banned` | 安全检查拒绝；设备签名已拉黑 |
| 409 | `id_taken` | 同 id 条目属于另一台设备（或由 Token 上传），不能覆盖 |
| 413 | `too_large` / `manifest_too_large` | 超过单条 256 KiB / 清单 8 MiB |
| 429 | `rate_limited` | 每 IP 每小时 10 次（需绑定 KV） |
| 500 | `server_not_configured` | 没配 `GITHUB_TOKEN`、`DEVICE_SIGNATURE_SECRET` 或 `PRESET_VALIDATOR_URL` |
| 503 | `validator_unavailable` | 私有 validator 不可用/鉴权失败；默认拒绝且不封禁设备 |
| 502 | `github_*` / `upload_*` / `asset_*` | GitHub 侧失败 |

### `POST /api/presets/delete`

删除本机上传的条目。请求头同样带 `X-HyperGlow-Device`，body：

```json
{ "id": "preset-uuid" }
```

Worker 用设备签名（HMAC）与条目的 `owner` 比对，一致才删除；兼容旧版
`X-HyperGlow-Legacy-Device` 迁移。没有 `owner` 的精选/Token 条目或换设备删除都返回
`403 not_owner`。成功：`200 {"ok":true,"id":"..."}`；条目不存在：`404 not_found`。
App 侧只有本机上传成功的条目才会显示「删除云端预设」。

### `POST /api/reports`

报告问题匿名上传。请求头与 preset 上传相同（`Content-Type: application/json` +
`X-HyperGlow-Device`），body 是 `DiagnosticReportEnvelope` JSON，上限 384 KiB。
服务端校验 `envelopeVersion=1`、`product=hyperglow`、`productReportVersion=2` 和
`reportId` 格式后，写入 `REPORT_REPO` 私有仓库的 `REPORT_TAG` Release 资产
`report-<reportId>.json`，按 `reportId` 幂等。

成功：新报告 `201`，重复 `reportId` `200`，返回：
`{"reportId":"R1-...","receivedAtUtc":"...","rawExpiresAtUtc":null,"retentionPolicy":"indefinite"}`。

失败：

| HTTP | error | 含义 |
| --- | --- | --- |
| 400 | `invalid_json` / `invalid_report` / `missing_device` | 请求不合法 |
| 413 | `too_large` | 超过 384 KiB |
| 429 | `rate_limited` | 每 IP 每小时 10 次（需绑定 KV） |
| 500 | `server_not_configured` / `report_repo_not_private` | 没配报告仓库或仓库不是私有 |
| 502 | `github_*` / `upload_*` | GitHub 侧失败 |

### `GET /api/presets`

直接返回当前的 `presets.json` 清单（公开，CORS 允许所有来源）。

### `GET /health`

返回仓库/标签与接口说明，不含任何 Token。

## 安全设计

- 固定 backup format/version；分节名做形状约束（挡 `__proto__` 等键）但不做已知键白名单，
  未知/新增分节原样保留。插件设置由 App 默认不勾选，避免误公开 API Key。
- 单条 256 KiB、清单 8 MiB、最多 100 条。
- 匿名设备签名：App 用 root 读取稳定设备码，在本机 SHA-256 后只发哈希；Worker 用
  `HMAC-SHA256(deviceHash, DEVICE_SIGNATURE_SECRET)` 生成签名写进 `owner`。设备码不变签名不变；
  同一设备可覆盖/删除自己的条目，不能凭 id 劫持别人。
- 恶意载荷：公开 Worker 不保存具体规则，只调用私有 `PRESET_VALIDATOR_URL`。validator 返回
  deny 时拒绝上传，并把设备签名写入清单 `bannedSignatures`，后续同签名直接
  `403 device_banned`；validator 不可用/鉴权失败返回 `503 validator_unavailable`，不封禁设备。
  规则和实现都在私有仓库。
- Token 上传是维护者通道，直接改 GitHub Release，不经过匿名设备签名/黑名单。
- 下载资产 302 到签名 CDN 时**不带** GitHub Token。
- 服务端 Token 只在 Worker secret 中，日志/响应都不包含。
- 依赖 GitHub Release 本身的公开性；仓库必须是 public，否则 App 匿名读不到。

## 自测

无网络冒烟测试（mock GitHub API，覆盖首次上传/同设备更新/跨设备 409/插件与未知分节保留/异常分节拒绝/同设备删除/换设备删除 403/恶意载荷封禁/validator 不可用/列表/限流/CORS）：

```bash
cd tools/preset-hub-worker
node test.mjs
```

线上接口：

```bash
curl -s https://<worker>/health

# <device-hash> 是 64 位小写 hex（App 端读取设备码后 SHA-256），其他格式返回 400 invalid_device。
# 这条会真的写进公开清单；测完用同一个 <device-hash> 调删除接口清掉。
curl -s -X POST https://<worker>/api/presets \
  -H "Content-Type: application/json" \
  -H "X-HyperGlow-Device: <device-hash>" \
  -d '{"id":"test-preset-1","name":"Test","note":"","author":"tester",
       "payload":{"format":"hyperglow-config-backup","version":1,
       "customization":{"id":"doc"}}}'

curl -s -X POST https://<worker>/api/presets/delete \
  -H "Content-Type: application/json" \
  -H "X-HyperGlow-Device: <device-hash>" \
  -d '{"id":"test-preset-1"}'

curl -s https://<worker>/api/presets | head -c 400
```
