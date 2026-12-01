/**
 * Mika Ghost bridge — free Cloudflare Worker (R2 storage).
 *
 * This is the link between Ghost (the brain) and the Mika app on the phone
 * (the hands). Ghost posts commands here; the phone polls and executes them;
 * results and screen snapshots come back here for Ghost to read.
 *
 * Storage: a free R2 bucket (mika-bridge). One pending command slot per
 * device, plus the latest result + latest screen snapshot. Records older
 * than 1 day are treated as absent. R2 is used because this account's
 * token has R2 + Workers access (KV is not available on it).
 *
 * Auth: every request carries `key` (query param or JSON body) which must
 * match the WORKER_KEY secret. No key, no access.
 *
 * Endpoints:
 *   POST /command  {key, deviceId, command}   Ghost -> phone
 *   GET  /next?deviceId&key                  phone polls (command delivered once)
 *   POST /result   {key, deviceId, commandId, ok, message, screen, package}
 *   POST /screen   {key, deviceId, screen, package}   heartbeat snapshot
 *   GET  /result?deviceId&key                Ghost reads latest result
 *   GET  /screen?deviceId&key                Ghost reads latest screen
 */

const STALE_MS = 86400000; // 1 day

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

function unauthorized() {
  return json({ ok: false, error: "unauthorized" }, 401);
}

function isFresh(record) {
  if (!record || !record.at) return false;
  return Date.now() - new Date(record.at).getTime() < STALE_MS;
}

async function r2Get(bucket, key) {
  const obj = await bucket.get(key);
  if (!obj) return null;
  try {
    return await obj.json();
  } catch (e) {
    return null;
  }
}

async function r2Put(bucket, key, value) {
  await bucket.put(key, JSON.stringify(value), {
    httpMetadata: { contentType: "application/json" },
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (request.method === "GET" && (path === "/" || path === "")) {
      return json({ ok: true, service: "mika-ghost-bridge" });
    }

    // --- Auth: key from query (?key=) or JSON body ({key}) ---
    let key = url.searchParams.get("key") || "";
    let body = null;
    if (request.method === "POST") {
      try {
        body = await request.json();
        if (!key && body && typeof body.key === "string") key = body.key;
      } catch (e) {
        return json({ ok: false, error: "bad json" }, 400);
      }
    }
    if (!env.WORKER_KEY || key !== env.WORKER_KEY) return unauthorized();

    const deviceId = (body && body.deviceId) || url.searchParams.get("deviceId") || "";
    if (!deviceId) return json({ ok: false, error: "deviceId required" }, 400);

    const bucket = env.MIKA_R2;
    const cmdKey = `cmd/${deviceId}.json`;
    const resKey = `res/${deviceId}.json`;
    const screenKey = `screen/${deviceId}.json`;

    // --- Ghost posts a command for the phone ---
    if (request.method === "POST" && path === "/command") {
      if (!body || typeof body.command !== "object") {
        return json({ ok: false, error: "command required" }, 400);
      }
      await r2Put(bucket, cmdKey, {
        command: body.command,
        at: new Date().toISOString(),
      });
      return json({ ok: true });
    }

    // --- Phone polls for its next command (delivered once) ---
    if (request.method === "GET" && path === "/next") {
      const raw = await r2Get(bucket, cmdKey);
      if (raw && isFresh(raw) && raw.command) {
        await bucket.delete(cmdKey);
        return json({ command: raw.command });
      }
      return json({ command: null });
    }

    // --- Phone posts a command result ---
    if (request.method === "POST" && path === "/result") {
      const record = {
        commandId: body.commandId || "",
        ok: !!body.ok,
        message: body.message || "",
        screen: body.screen || "",
        package: body.package || "",
        at: new Date().toISOString(),
      };
      await r2Put(bucket, resKey, record);
      if (record.screen) {
        await r2Put(bucket, screenKey, {
          screen: record.screen,
          package: record.package,
          at: record.at,
        });
      }
      return json({ ok: true });
    }

    // --- Phone heartbeat: latest screen snapshot ---
    if (request.method === "POST" && path === "/screen") {
      await r2Put(bucket, screenKey, {
        screen: body.screen || "",
        package: body.package || "",
        at: new Date().toISOString(),
      });
      return json({ ok: true });
    }

    // --- Ghost reads the latest result ---
    if (request.method === "GET" && path === "/result") {
      const raw = await r2Get(bucket, resKey);
      return json({ result: raw && isFresh(raw) ? raw : null });
    }

    // --- Ghost reads the latest screen ---
    if (request.method === "GET" && path === "/screen") {
      const raw = await r2Get(bucket, screenKey);
      return json({ screen: raw && isFresh(raw) ? raw : null });
    }

    return json({ ok: false, error: "not found" }, 404);
  },
};
