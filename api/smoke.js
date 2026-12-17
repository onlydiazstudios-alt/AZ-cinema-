import { randomUUID } from "node:crypto";
const BASE = "https://az-cinema-remote.vercel.app";
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

export default async function handler(req, res) {
  if (req.method !== "GET") return res.status(405).json({ error: "Method not allowed" });
  const token = randomUUID();
  const requestId = randomUUID();
  const headers = { "Authorization": "Bearer " + token, "Content-Type": "application/json" };
  try {
    const commandResponse = await fetch(BASE + "/api/command", {
      method: "POST", headers,
      body: JSON.stringify({ action: "telegram/status", args: {}, requestId })
    });
    const command = await commandResponse.json();
    let polled = null;
    for (let i = 0; i < 8 && !polled; i++) {
      if (i) await sleep(350);
      const r = await fetch(BASE + "/api/poll", { headers: { "Authorization": "Bearer " + token } });
      const data = await r.json();
      if (data.message) polled = data.message;
      else if (!r.ok) throw new Error("poll endpoint " + r.status + ": " + JSON.stringify(data));
    }
    const replyResponse = await fetch(BASE + "/api/reply", {
      method: "POST", headers,
      body: JSON.stringify({ requestId, result: JSON.stringify({ state: "smoke-test-ok" }) })
    });
    const reply = await replyResponse.json();
    let returned = null;
    for (let i = 0; i < 8 && !returned; i++) {
      if (i) await sleep(350);
      const r = await fetch(BASE + "/api/result?requestId=" + encodeURIComponent(requestId), {
        headers: { "Authorization": "Bearer " + token }
      });
      const data = await r.json();
      if (!data.pending) returned = data;
      else if (!r.ok) throw new Error("result endpoint " + r.status + ": " + JSON.stringify(data));
    }
    return res.status(200).json({
      commandStatus: commandResponse.status, commandAccepted: !!command.ok,
      pollStatus: polled?.action === "telegram/status" ? "ok" : "failed",
      replyStatus: replyResponse.status, replyAccepted: !!reply.ok,
      resultStatus: returned?.result ? "ok" : "failed",
      returned: returned || null
    });
  } catch (error) {
    console.error("AZ full API smoke test failed", error);
    return res.status(500).json({ error: error?.message || "API smoke test failed" });
  }
}
