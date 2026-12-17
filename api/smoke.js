import { randomUUID } from "node:crypto";
import { PollingQueueClient } from "@vercel/queue";

const queue = new PollingQueueClient({ region: "fra1", deploymentId: null });
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

export default async function handler(req, res) {
  if (req.method !== "GET") return res.status(405).json({ error: "Method not allowed" });
  const topic = "az-smoke-" + randomUUID();
  const payload = { id: randomUUID(), timestamp: Date.now() };
  try {
    await queue.send(topic, payload, { retentionSeconds: 60 });
    let received = null;
    let result = null;
    for (let i = 0; i < 8 && !received; i++) {
      if (i) await sleep(400);
      result = await queue.receive(topic, "smoke-test", async (message) => {
        received = message;
        return message;
      }, { limit: 1 });
    }
    return res.status(200).json({ send: true, receive: !!received, reason: result?.reason || null, payload, received });
  } catch (error) {
    console.error("AZ queue smoke test failed", error);
    return res.status(500).json({ error: error?.message || "Queue smoke test failed" });
  }
}
