// /api/reports
//
// POST —— 报告问题匿名上传。与 Cloudflare Worker 版同协议：请求体是
// DiagnosticReportEnvelope JSON（≤ 384 KiB），服务端用 REPORT_TOKEN/GITHUB_TOKEN
// 写 REPORT_REPO 指向的私有仓库 Release 资产。报告仓库必须是私有仓库。
import { fail, json, preflight } from "../../_lib/respond.js";
import { HttpError, uploadDiagnosticReport } from "../../_lib/hub.js";

export function onRequestOptions() {
  return preflight();
}

export async function onRequestPost(context) {
  try {
    const result = await uploadDiagnosticReport(context.env, context.request);
    return json(result.body, result.status);
  } catch (error) {
    if (error instanceof HttpError) return fail(error.status, error.code);
    console.error(`report upload failure: ${error?.message || error}`);
    return fail(502, "github_failed");
  }
}
