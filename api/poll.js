import { receive } from "../lib/shared.js";
import { getToken, commandTopic, deviceHash, json } from "../lib/shared.js";
export default async function handler(req, res) {
  if (req.method !== "GET") return json(res, 405, { error: "Method not allowed" });
  const token = getToken(req);
  if (!token) return json(res, 401, { error: "Pairing token required" });
  let message = null;
  try {
    const result = await receive(commandTopic(token), "tv-" + deviceHash(token), async (payload) => {
      message = payload;
      return payload;
    }, { limit: 1 });
    if (!result.ok && result.reason === "empty") return json(res, 200, { empty: true });
    return json(res, 200, message ? { message } : { empty: true });
  } catch (e) {
    console.error("AZ queue poll failed", e?.message || e);
    return json(res, 503, { error: "Queue temporarily unavailable" });
  }
}
