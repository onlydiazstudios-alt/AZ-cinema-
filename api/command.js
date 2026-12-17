import { send } from "../lib/shared.js";
import { getToken, readBody, commandTopic, json, newId, validId } from "../lib/shared.js";
const allowed = new Set(["telegram/status","telegram/chats","sources","sources/save","catalogue","telegram/preview","telegram/messages","telegram/download","scan/start","scan/status","scan/results"]);
export default async function handler(req, res) {
  if (req.method !== "POST") return json(res, 405, { error: "Method not allowed" });
  const token = getToken(req);
  if (!token) return json(res, 401, { error: "Pairing token required" });
  const body = readBody(req);
  const action = String(body.action || "");
  if (!allowed.has(action)) return json(res, 400, { error: "Unsupported TV command" });
  const requestId = validId(body.requestId) ? body.requestId : newId();
  try {
    await send(commandTopic(token), { requestId, action, args: body.args && typeof body.args === "object" ? body.args : {}, createdAt: Date.now() }, { retentionSeconds: 86400, idempotencyKey: requestId });
    return json(res, 202, { ok: true, requestId });
  } catch (e) {
    console.error("AZ queue send failed", e?.message || e);
    return json(res, 503, { error: "Could not queue command" });
  }
}
