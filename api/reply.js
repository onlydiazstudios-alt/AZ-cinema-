import { send } from "../lib/shared.js";
import { getToken, readBody, replyTopic, json, validId } from "../lib/shared.js";
export default async function handler(req, res) {
  if (req.method !== "POST") return json(res, 405, { error: "Method not allowed" });
  const token = getToken(req);
  if (!token) return json(res, 401, { error: "Pairing token required" });
  const body = readBody(req);
  if (!validId(body.requestId)) return json(res, 400, { error: "Invalid request id" });
  try {
    await send(replyTopic(token, body.requestId), { requestId: body.requestId, result: body.result ?? null, error: body.error ? String(body.error).slice(0, 500) : null, completedAt: Date.now() }, { retentionSeconds: 3600, idempotencyKey: body.requestId + "-reply" });
    return json(res, 202, { ok: true });
  } catch (e) {
    console.error("AZ reply send failed", e?.message || e);
    return json(res, 503, { error: "Could not return TV response" });
  }
}
