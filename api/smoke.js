import { randomUUID } from "node:crypto";
import { PollingQueueClient } from "@vercel/queue";
const queue = new PollingQueueClient({ region: "fra1", deploymentId: null });
const TOPIC = "az-cinema-smoke-check-20261217";
export default async function handler(req, res) {
  const action = new URL(req.url, "https://localhost").searchParams.get("action");
  try {
    if (action === "send") {
      const payload = { id: randomUUID(), timestamp: Date.now() };
      const result = await queue.send(TOPIC, payload, { retentionSeconds: 300 });
      return res.status(200).json({ sent: true, payload, result });
    }
    if (action === "receive") {
      let received = null;
      const result = await queue.receive(TOPIC, "smoke-test", async (message) => {
        received = message;
        return message;
      }, { limit: 1 });
      return res.status(200).json({ receive: !!result.ok, reason: result.reason || null, received, result });
    }
    return res.status(400).json({ error: "Use ?action=send or ?action=receive" });
  } catch (error) {
    console.error("AZ queue smoke test failed", error);
    return res.status(500).json({ error: error?.message || "Queue smoke test failed" });
  }
}
