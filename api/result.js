import { receive } from "../lib/shared.js";
import { getToken, replyTopic, json, validId } from "../lib/shared.js";
export default async function handler(req, res) {
  if (req.method !== "GET") return json(res, 405, { error: "Method not allowed" });
  const token = getToken(req);
  if (!token) return json(res, 401, { error: "Pairing token required" });
  const id = String(req.query?.requestId || "");
  if (!validId(id)) return json(res, 400, { error: "Invalid request id" });
  let response = null;
  try {
    const result = await receive(replyTopic(token, id), "phone-" + id, async (payload) => {
      response = payload;
      return payload;
    }, { limit: 1 });
    if (!result.ok && result.reason === "empty") return json(res, 200, { pending: true });
    return json(res, 200, response || { pending: true });
  } catch (e) {
    console.error("AZ result poll failed", e?.message || e);
    return json(res, 503, { error: "Response temporarily unavailable" });
  }
}
