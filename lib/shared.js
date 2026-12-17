import { createHash, randomUUID } from "node:crypto";
import { PollingQueueClient } from "@vercel/queue";

// A single region and no deployment partition keep TV and phone on the same
// durable topic even while Vercel publishes a new web deployment.
const queue = new PollingQueueClient({ region: "fra1", deploymentId: null });
export const send = queue.send;
export const receive = queue.receive;

export function readBody(req) {
  if (req.body && typeof req.body === "object") return req.body;
  if (typeof req.body === "string") { try { return JSON.parse(req.body); } catch {} }
  return {};
}
export function getToken(req) {
  const h = req.headers.authorization || "";
  const m = h.match(/^Bearer\\s+(.+)$/i);
  const t = m ? m[1] : "";
  return t.length >= 20 && t.length <= 160 ? t : "";
}
export function deviceHash(token) { return createHash("sha256").update(token).digest("hex"); }
export function commandTopic(token) { return "az-" + deviceHash(token) + "-commands"; }
export function replyTopic(token, id) { return "az-" + deviceHash(token) + "-reply-" + id; }
export function json(res, status, data) { res.status(status).setHeader("Cache-Control", "no-store").json(data); }
export function newId() { return randomUUID(); }
export function validId(v) { return typeof v === "string" && /^[a-f0-9-]{30,40}$/i.test(v); }
