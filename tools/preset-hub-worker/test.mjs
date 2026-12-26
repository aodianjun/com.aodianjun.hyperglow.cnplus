// 匿名 Hub 的无网络冒烟测试：mock GitHub API，跑真实的 Worker 路由/校验/合并逻辑。
// 运行：cd tools/preset-hub-worker && node test.mjs
import assert from "node:assert/strict";
import worker from "./worker.js";

const DEVICE_A = "a".repeat(64);
const DEVICE_B = "b".repeat(64);

let manifestText = null;
let releaseCreated = false;
let rateBlocked = false;
let reportReleaseCreated = false;
const reportAssets = new Map();
const kv = new Map();

const reportReleaseJson = () => ({
  id: 2,
  upload_url: "https://uploads.test/private/reports/2/assets{?name,label}",
  assets: [...reportAssets.entries()].map(([name], index) => ({ id: 100 + index, name })),
});

const releaseJson = () => ({
  id: 1,
  upload_url: "https://uploads.test/repos/o/r/releases/1/assets{?name,label}",
  assets: manifestText ? [{ id: 1, name: "presets.json" }] : [],
});

globalThis.fetch = async (url, init = {}) => {
  const target = String(url);
  const method = (init.method || "GET").toUpperCase();

  if (target === "https://api.github.com/repos/me/private-reports" && method === "GET") {
    return json({ private: true });
  }
  if (target === "https://api.github.com/repos/me/public-reports" && method === "GET") {
    return json({ private: false });
  }
  if (target.includes("/repos/me/private-reports/releases/tags/reports") && method === "GET") {
    return reportReleaseCreated
      ? json(reportReleaseJson())
      : new Response("{}", { status: 404 });
  }
  if (target === "https://api.github.com/repos/me/private-reports/releases" && method === "POST") {
    reportReleaseCreated = true;
    return json(reportReleaseJson(), 201);
  }
  if (target.startsWith("https://uploads.test/private/") && method === "POST") {
    const name = new URL(target).searchParams.get("name");
    reportAssets.set(name, String(init.body || ""));
    return json({ id: 200 + reportAssets.size, name }, 201);
  }
  if (target.includes("/releases/tags/presets") && method === "GET") {
    return releaseCreated
      ? json(releaseJson())
      : new Response("{}", { status: 404 });
  }
  if (target.endsWith("/releases") && method === "POST") {
    releaseCreated = true;
    return json(releaseJson(), 201);
  }
  if (target.includes("/releases/assets/1") && method === "GET") {
    return manifestText
      ? new Response(null, {
          status: 302,
          headers: { Location: "https://cdn.test/presets.json" },
        })
      : new Response("{}", { status: 404 });
  }
  if (target === "https://cdn.test/presets.json" && method === "GET") {
    return new Response(manifestText || "", { status: 200 });
  }
  if (target === "https://validator.test/validate" && method === "POST") {
    const auth = init.headers?.Authorization;
    if (auth !== "Bearer test-validator-token") return json({ allow: false }, 401);
    const body = JSON.parse(init.body);
    return json({ allow: !JSON.stringify(body.payload).includes("su -c id") });
  }
  if (target.includes("/releases/assets/1") && method === "DELETE") {
    manifestText = null;
    return new Response(null, { status: 204 });
  }
  if (target.startsWith("https://uploads.test/") && method === "POST") {
    manifestText = String(init.body || "");
    return json({ id: 1, name: "presets.json" }, 201);
  }
  if (target.endsWith("/api/health") || target.endsWith("/health")) {
    return json({ ok: true });
  }
  throw new Error(`unexpected fetch: ${method} ${target}`);
};

const env = {
  GITHUB_TOKEN: "test-token",
  GITHUB_REPO: "o/r",
  GITHUB_TAG: "presets",
  DEVICE_SIGNATURE_SECRET: "test-signature-secret",
  PRESET_VALIDATOR_URL: "https://validator.test/validate",
  PRESET_VALIDATOR_TOKEN: "test-validator-token",
  RATE_LIMIT: {
    get: async (key) => (rateBlocked ? "10" : (kv.get(key) ?? null)),
    put: async (key, value) => kv.set(key, value),
  },
};

function json(value, status = 200) {
  return new Response(JSON.stringify(value), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

function request(device, body, method = "POST") {
  return new Request("https://hub.test/api/presets", {
    method,
    headers: {
      "Content-Type": "application/json",
      "X-HyperGlow-Device": device,
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
}

function preset(id, name = "Night", extra = {}) {
  return {
    id,
    name,
    note: "",
    author: "tester",
    payload: {
      format: "hyperglow-config-backup",
      version: 1,
      customization: { id: "doc" },
      ...extra,
    },
  };
}

async function upload(device, body) {
  const response = await worker.fetch(request(device, body), env);
  return { status: response.status, body: await parse(response) };
}

async function remove(device, id) {
  const response = await worker.fetch(
    new Request("https://hub.test/api/presets/delete", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-HyperGlow-Device": device,
      },
      body: JSON.stringify({ id }),
    }),
    env,
  );
  return { status: response.status, body: await parse(response) };
}

async function parse(response) {
  const text = await response.text();
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

function currentManifest() {
  return JSON.parse(manifestText);
}

// 1. 首次上传：创建 prerelease + 资产
let result = await upload(DEVICE_A, preset("preset-1"));
assert.equal(result.status, 200);
assert.equal(result.body.ok, true);
assert.equal(releaseCreated, true);
let manifest = currentManifest();
assert.equal(manifest.presets.length, 1);
assert.equal(manifest.presets[0].id, "preset-1");
assert.equal(manifest.presets[0].owner.length, 64);

// 2. 同设备同 id：允许更新，owner 不变
const owner = manifest.presets[0].owner;
result = await upload(DEVICE_A, preset("preset-1", "Night v2"));
assert.equal(result.status, 200);
manifest = currentManifest();
assert.equal(manifest.presets.length, 1);
assert.equal(manifest.presets[0].name, "Night v2");
assert.equal(manifest.presets[0].owner, owner);

// 3. 换设备抢同 id：409
result = await upload(DEVICE_B, preset("preset-1", "Hijack"));
assert.equal(result.status, 409);
assert.equal(result.body.error, "id_taken");

// 4. 任意合法顶层分节都保留：插件设置与将来新增的键都不能被 Hub 丢掉
result = await upload(
  DEVICE_A,
  preset("preset-2", "Plugin", { pluginSettings: { demo: { apiKey: "secret" } } }),
);
assert.equal(result.status, 200);
manifest = currentManifest();
assert.deepEqual(
  manifest.presets.find((item) => item.id === "preset-2").payload.pluginSettings,
  { demo: { apiKey: "secret" } },
);
result = await upload(
  DEVICE_A,
  preset("preset-3", "Future", { futureSettings: { flag: true, mode: "new" } }),
);
assert.equal(result.status, 200);
manifest = currentManifest();
assert.deepEqual(
  manifest.presets.find((item) => item.id === "preset-3").payload.futureSettings,
  { flag: true, mode: "new" },
);

// 4b. 仍然拒绝异常分节名与 null 分节
result = await upload(DEVICE_A, preset("preset-bad", "Bad", { "bad key": {} }));
assert.equal(result.status, 400);
result = await upload(DEVICE_A, preset("preset-null", "Null", { futureSettings: null }));
assert.equal(result.status, 400);

// 4c. 删除自己上传的条目：换设备 403，原设备 200，重复删 404
result = await remove(DEVICE_B, "preset-3");
assert.equal(result.status, 403);
assert.equal(result.body.error, "not_owner");
result = await remove(DEVICE_A, "preset-3");
assert.equal(result.status, 200);
manifest = currentManifest();
assert.ok(!manifest.presets.some((item) => item.id === "preset-3"));
result = await remove(DEVICE_A, "preset-3");
assert.equal(result.status, 404);

// 4d. 恶意载荷：拒绝上传，并把设备签名写入服务端黑名单
// 前面的用例已经消耗了匿名上传限流额度，先清空测试 KV。
kv.clear();
result = await upload(
  DEVICE_B,
  preset("preset-evil", "Evil", { futureSettings: { cmd: "su -c id" } }),
);
assert.equal(result.status, 403);
assert.equal(result.body.error, "unsafe_payload");
manifest = currentManifest();
assert.equal(manifest.bannedSignatures.length, 1);
result = await upload(DEVICE_B, preset("preset-after-ban", "After"));
assert.equal(result.status, 403);
assert.equal(result.body.error, "device_banned");

// 4e. validator 不可用：拒绝上传，但不封禁设备
const unavailable = await worker.fetch(
  request(DEVICE_A, preset("preset-validator-down")),
  { ...env, PRESET_VALIDATOR_URL: "https://validator.test/down" },
);
assert.equal(unavailable.status, 503);
manifest = currentManifest();
assert.equal(manifest.bannedSignatures.length, 1);

// 5. 新预设新增；列表接口返回最新清单
// 前面的负例也计入限流，先把测试用 KV 清空（限流本身在步骤 7 单独验证）。
kv.clear();
result = await upload(DEVICE_A, preset("preset-4", "Fresh"));
assert.equal(result.status, 200);
const listResponse = await worker.fetch(new Request("https://hub.test/api/presets"), env);
assert.equal(listResponse.status, 200);
const listed = await listResponse.json();
assert.equal(listed.presets.length, 3);
assert.ok(listed.presets.some((item) => item.id === "preset-4"));
assert.ok(listed.presets.some((item) => item.id === "preset-2"));
assert.ok(!listed.presets.some((item) => item.id === "preset-3"));

// 6. 健康检查
const health = await worker.fetch(new Request("https://hub.test/health"), env);
assert.equal(health.status, 200);

// 7. 限流
rateBlocked = true;
result = await upload(DEVICE_A, preset("preset-5", "Limited"));
assert.equal(result.status, 429);
assert.equal(result.body.error, "rate_limited");

// 8. CORS 预检
const options = await worker.fetch(
  new Request("https://hub.test/api/presets", { method: "OPTIONS" }),
  env,
);
assert.equal(options.status, 204);
assert.equal(options.headers.get("Access-Control-Allow-Origin"), "*");

// 9. 报告问题上传：只写 REPORT_REPO 指向的私有仓库，按 reportId 幂等
const reportEnv = {
  GITHUB_TOKEN: "test-token",
  REPORT_REPO: "me/private-reports",
  REPORT_TAG: "reports",
};
const reportId = "R1-0123456789ABCDEFGHJKMNPQRS";
const reportBody = {
  envelopeVersion: 1,
  product: "hyperglow",
  productReportVersion: 2,
  reportId,
  description: "AOD 歌词不同步",
};
function reportRequest(device, body = reportBody, raw = false) {
  return new Request("https://hub.test/api/reports", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      ...(device ? { "X-HyperGlow-Device": device } : {}),
    },
    body: raw ? body : JSON.stringify(body),
  });
}
async function uploadReport(envForRequest, device, body) {
  const response = await worker.fetch(reportRequest(device, body), envForRequest);
  return { status: response.status, body: await parse(response) };
}

result = await uploadReport(reportEnv, DEVICE_A);
assert.equal(result.status, 201);
assert.equal(result.body.reportId, reportId);
assert.equal(result.body.rawExpiresAtUtc, null);
assert.equal(result.body.retentionPolicy, "indefinite");
assert.ok(reportReleaseCreated);
assert.ok(reportAssets.has(`report-${reportId}.json`));

// 同一 reportId 重试返回 200，不会重复上传
const assetCountBefore = reportAssets.size;
result = await uploadReport(reportEnv, DEVICE_A);
assert.equal(result.status, 200);
assert.equal(reportAssets.size, assetCountBefore);

// 没有配置 REPORT_REPO 时不启用
result = await uploadReport(env, DEVICE_A);
assert.equal(result.status, 500);
assert.equal(result.body.error, "server_not_configured");

// 目标仓库不是私有仓库时拒绝
result = await uploadReport(
  { GITHUB_TOKEN: "test-token", REPORT_REPO: "me/public-reports" },
  DEVICE_A,
);
assert.equal(result.status, 500);
assert.equal(result.body.error, "report_repo_not_private");

// 缺设备头 / 非法 reportId / 空描述
result = await uploadReport(reportEnv, "");
assert.equal(result.status, 400);
assert.equal(result.body.error, "missing_device");
result = await uploadReport(reportEnv, DEVICE_A, { ...reportBody, reportId: "R1-BAD" });
assert.equal(result.status, 400);
assert.equal(result.body.error, "invalid_report");
result = await uploadReport(reportEnv, DEVICE_A, { ...reportBody, description: "  " });
assert.equal(result.status, 400);
assert.equal(result.body.error, "invalid_report");

// 超过 384 KiB 上限
result = await uploadReport(reportEnv, DEVICE_A, {
  ...reportBody,
  description: "x".repeat(384 * 1024),
});
assert.equal(result.status, 413);
assert.equal(result.body.error, "too_large");

console.log("worker smoke tests passed");
