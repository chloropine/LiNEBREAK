import { base64url, dispatch, reportFailure } from "./fcm.mjs";

const origin = "https://relay.linebreak.cc";
const ttl = 30 * 24 * 60 * 60;
const maxBoxBytes = 2700; // Android NotificationCrypto: nonce, ciphertext and tag.
const maxEnvelopeBytes = 4096; // FCM's data message payload ceiling.
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const notifyPath = /^\/v2\/notify\/([A-Za-z0-9_-]{43})$/;
const validRef = ref => typeof ref === "string" && uuid.test(ref);

function status(code, headers = {}) {
  return new Response(null, { status: code, headers: { "cache-control": "no-store", ...headers } });
}

async function register(body, kv) {
  if (typeof body?.token !== "string" || !body.token.trim() ||
      body.environment !== "fcm" || !validRef(body.ref)) return status(400);

  const id = base64url(crypto.getRandomValues(new Uint8Array(32)));
  const expiresAt = new Date(Date.now() + ttl * 1000).toISOString();
  await kv.put(id, JSON.stringify({ token: body.token, ref: body.ref, expiresAt }), { expirationTtl: ttl });
  return Response.json({ callbackURL: origin + "/v2/notify/" + id, expiresAt },
    { headers: { "cache-control": "no-store" } });
}

function validBox(box) {
  if (typeof box !== "string" || box.length > 4 * Math.ceil(maxBoxBytes / 3)) return false;
  try {
    const bytes = atob(box);
    return bytes.length > 12 + 16 && bytes.length <= maxBoxBytes && btoa(bytes) === box;
  } catch {
    return false;
  }
}

async function notify(id, body, env) {
  if (body?.v !== 2 || !validRef(body.ref) || !validBox(body.box)) return status(400);
  const kv = env.PUSH_TOKENS;
  const record = await kv.get(id, "json");
  if (!record) return status(404);
  if (Date.parse(record.expiresAt) <= Date.now()) {
    await kv.delete(id);
    return status(410);
  }
  if (record.ref !== body.ref) return status(404);
  const code = await dispatch(env, record.token, { v: 2, ref: body.ref, box: body.box });
  if (code === 410) await kv.delete(id);
  return status(code);
}

async function readEnvelope(request) {
  const reader = request.body.getReader();
  const buffer = new Uint8Array(maxEnvelopeBytes);
  let length = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value.length > buffer.length - length) {
        await reader.cancel();
        throw new Error("Envelope too large");
      }
      buffer.set(value, length);
      length += value.length;
    }
  } finally {
    reader.releaseLock();
  }
  return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(buffer.subarray(0, length)));
}

export default {
  async fetch(request, env) {
    const path = new URL(request.url).pathname;
    const match = notifyPath.exec(path);
    if (!match && path !== "/v2/register") return status(404);
    if (request.method !== "POST") return status(405, { allow: "POST" });
    if (request.headers.get("content-type")?.split(";")[0].trim().toLowerCase() !== "application/json") {
      return status(400);
    }
    let body;
    try {
      body = match ? await readEnvelope(request) : await request.json();
    } catch {
      return status(400);
    }
    try {
      return match ? await notify(match[1], body, env) : await register(body, env.PUSH_TOKENS);
    } catch {
      // Keep exception messages private, including on KV binding failures.
      reportFailure("worker", "operation_failed");
      return status(503);
    }
  },
};
