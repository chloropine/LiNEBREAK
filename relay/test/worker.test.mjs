import test from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.mjs";

const origin = "https://relay.linebreak.cc";
const ref = "ebd08874-1b9f-45bf-acc2-76f2e694398e";
const registration = { environment: "fcm", token: "fixture-device", ref };
const envelope = { v: 2, ref, box: Buffer.alloc(128).toString("base64") };
const oauth = "https://oauth2.googleapis.com/token";
const keys = await crypto.subtle.generateKey({
  name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256",
}, true, ["sign", "verify"]);
const pem = Buffer.from(await crypto.subtle.exportKey("pkcs8", keys.privateKey)).toString("base64");

function fixture(t) {
  const store = new Map();
  const env = {
    FCM_PROJECT_ID: "fixture-project", FCM_CLIENT_EMAIL: "fixture@example.test",
    FCM_PRIVATE_KEY: "-----BEGIN PRIVATE KEY-----\n" + pem + "\n-----END PRIVATE KEY-----",
    PUSH_TOKENS: {
      async get(id, type) {
        assert.equal(type, "json");
        return store.has(id) ? JSON.parse(store.get(id).value) : null;
      },
      async put(id, value, options) { store.set(id, { value, options }); },
      async delete(id) { store.delete(id); },
    },
  };
  const requests = [];
  let upstream = () => Response.json({ name: "fixture-message" });
  let exchange = () => Response.json({ access_token: "fixture-access", expires_in: 3600 });
  const errors = t.mock.method(console, "error", () => {});
  t.mock.method(globalThis, "fetch", async (url, options) => {
    requests.push({ url, options });
    // Replicate the deployed Workers compatibility date, unlike Node's native fetch.
    if (options.redirect === "error") throw new TypeError("Unsupported redirect mode");
    if (url === oauth) return exchange();
    return upstream();
  });
  const send = (url, data, method = "POST", type = "application/json") => worker.fetch(
    new Request(new URL(url, origin), {
      method, headers: { "content-type": type },
      body: method === "GET" ? undefined : typeof data === "string" ? data : JSON.stringify(data),
    }), env,
  );
  async function register() {
    const response = await send("/v2/register", registration);
    assert.equal(response.status, 200);
    return response.json();
  }
  return { send, register, store, requests, env, errors,
    respond(fn) { upstream = fn; }, exchange(fn) { exchange = fn; } };
}

test("registration issues independent 32-byte callbacks with a 30-day KV expiry", async t => {
  const f = fixture(t);
  const start = Date.now();
  const first = await f.register();
  const second = await f.register();
  assert.ok(first.callbackURL !== second.callbackURL);
  const url = new URL(first.callbackURL);
  assert.equal(url.origin, origin);
  assert.ok(/^\/v2\/notify\/[\w-]{43}$/.test(url.pathname));
  const id = url.pathname.split("/").pop();
  assert.equal(Buffer.from(id, "base64url").length, 32);
  const record = f.store.get(id);
  assert.equal(record.options.expirationTtl, 30 * 86400);
  assert.ok(first.expiresAt.endsWith("Z"));
  const issued = Date.parse(first.expiresAt) - 30 * 86400000;
  assert.ok(issued >= start && issued <= Date.now());
  const binding = JSON.parse(record.value);
  assert.ok(binding.token === registration.token && binding.ref === ref && binding.expiresAt === first.expiresAt);
  assert.equal(f.requests.length, 0);
});

test("rejects malformed registration, unknown routes and wrong methods", async t => {
  const f = fixture(t);
  for (const body of [null, "{", { ...registration, environment: "apns" },
    { ...registration, token: "  " }, { ...registration, ref: ref.toUpperCase() },
    { ...registration, ref: "invalid" }]) {
    assert.equal((await f.send("/v2/register", body)).status, 400);
  }
  const method = await f.send("/v2/register", null, "GET");
  assert.equal(method.status, 405);
  assert.equal(method.headers.get("allow"), "POST");
  assert.equal((await f.send("/unknown", null)).status, 404);
  assert.equal(f.store.size, 0);
});

test("uses Workers-compatible redirect handling, signs and caches OAuth, and sends only the encrypted envelope", async t => {
  const f = fixture(t);
  const { callbackURL } = await f.register();
  for (const size of [29, 2700]) {
    const body = { ...envelope, box: Buffer.alloc(size, 255).toString("base64") };
    assert.equal((await f.send(callbackURL, { ...body, ignored: "discard" })).status, 204);
    const sent = f.requests.at(-1);
    assert.equal(sent.url, "https://fcm.googleapis.com/v1/projects/fixture-project/messages:send");
    assert.equal(sent.options.method, "POST");
    assert.equal(sent.options.redirect, "manual");
    assert.ok(sent.options.headers.authorization === "Bearer fixture-access");
    assert.deepEqual(Object.keys(JSON.parse(sent.options.body)), ["message"]);
    const message = JSON.parse(sent.options.body).message;
    assert.deepEqual(Object.keys(message).sort(), ["android", "data", "token"]);
    assert.ok(message.token === registration.token);
    assert.deepEqual(message.android, { priority: "HIGH" });
    assert.deepEqual(Object.keys(message.data), ["linebreak"]);
    assert.ok(message.data.linebreak === JSON.stringify(body));
  }
  assert.equal(f.requests.length, 3);
  const exchange = f.requests[0];
  assert.equal(exchange.url, oauth);
  assert.equal(exchange.options.redirect, "manual");
  assert.equal(exchange.options.body.get("grant_type"), "urn:ietf:params:oauth:grant-type:jwt-bearer");
  const [header, claims, signature] = exchange.options.body.get("assertion").split(".");
  assert.equal(JSON.parse(Buffer.from(header, "base64url")).alg, "RS256");
  const jwt = JSON.parse(Buffer.from(claims, "base64url"));
  assert.equal(jwt.aud, oauth);
  assert.equal(jwt.iss, f.env.FCM_CLIENT_EMAIL);
  assert.equal(jwt.scope, "https://www.googleapis.com/auth/firebase.messaging");
  assert.equal(jwt.exp - jwt.iat, 3600);
  assert.ok(await crypto.subtle.verify("RSASSA-PKCS1-v1_5", keys.publicKey,
    Buffer.from(signature, "base64url"), Buffer.from(header + "." + claims)));

  t.mock.method(Date, "now", () => jwt.exp * 1000);
  assert.equal((await f.send(callbackURL, envelope)).status, 204);
  assert.equal(f.requests.filter(request => request.url === oauth).length, 2);
});

test("notify enforces JSON, canonical bounded base64 and the registered ref before contacting Google", async t => {
  const f = fixture(t);
  const { callbackURL } = await f.register();
  assert.equal((await f.send(callbackURL, envelope, "GET")).status, 405);
  assert.equal((await f.send(callbackURL, envelope, "POST", "text/plain")).status, 400);
  for (const body of ["{", { ...envelope, v: 1 }, { ...envelope, ref: "bad" },
    { ...envelope, box: envelope.box.trimEnd() + " " }, { ...envelope, box: "-_=" },
    { ...envelope, box: Buffer.alloc(2701).toString("base64") }, { ...envelope, box: Buffer.alloc(28).toString("base64") },
    JSON.stringify(envelope) + " ".repeat(4096)]) {
    assert.equal((await f.send(callbackURL, body)).status, 400);
  }
  assert.equal((await f.send(callbackURL, { ...envelope, ref: crypto.randomUUID() })).status, 404);
  assert.equal(f.store.size, 1);
  f.store.clear();
  assert.equal((await f.send(callbackURL, envelope)).status, 404);
  assert.equal(f.requests.length, 0);
});

test("expired callback is retired locally", async t => {
  const f = fixture(t);
  const { callbackURL } = await f.register();
  const record = f.store.values().next().value;
  record.value = JSON.stringify({ ...JSON.parse(record.value), expiresAt: new Date(0).toISOString() });
  assert.equal((await f.send(callbackURL, envelope)).status, 410);
  assert.equal(f.store.size, 0);
  assert.equal(f.requests.length, 0);
});

const fcmError = errorCode => ({ "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError", errorCode });
for (const [label, code, error, expected] of [
  ["missing", 404, {}, 410],
  ["unregistered", 400, { details: [fcmError("UNREGISTERED")] }, 410],
  ["invalid registration token", 400, { status: "INVALID_ARGUMENT", details: [fcmError("INVALID_ARGUMENT")],
    message: "The registration token is not a valid FCM registration token" }, 410],
  ["invalid message", 400, { status: "INVALID_ARGUMENT", details: [fcmError("INVALID_ARGUMENT")] }, 502],
  ["rate limited", 429, {}, 429],
  ["internal error", 500, {}, 503],
  ["unavailable", 503, {}, 503],
]) {
  test("FCM " + label + " returns " + expected + " with corresponding binding lifetime", async t => {
    const f = fixture(t);
    const { callbackURL } = await f.register();
    f.respond(() => Response.json({ error }, { status: code }));
    assert.equal((await f.send(callbackURL, envelope)).status, expected);
    assert.equal(f.store.size, expected === 410 ? 0 : 1);
  });
}

test("transport failure is retryable without exposing upstream diagnostics", async t => {
  const f = fixture(t);
  const { callbackURL } = await f.register();
  f.respond(() => { throw new Error("private upstream diagnostic"); });
  const response = await f.send(callbackURL, envelope);
  assert.equal(response.status, 503);
  assert.equal(await response.text(), "");
  assert.equal(f.store.size, 1);
});

test("missing FCM configuration preserves registrations", async t => {
  const f = fixture(t);
  const { callbackURL } = await f.register();
  delete f.env.FCM_PROJECT_ID;
  assert.equal((await f.send(callbackURL, envelope)).status, 503);
  assert.equal(f.store.size, 1);
  assert.equal(f.requests.length, 0);
});


test("imports a PKCS#8 PEM with literal escaped newlines and whitespace", async t => {
  const f = fixture(t);
  f.env.FCM_PRIVATE_KEY = "  " + f.env.FCM_PRIVATE_KEY.replaceAll("\n", "\\r\\n  ") + "  ";
  const { callbackURL } = await f.register();
  assert.equal((await f.send(callbackURL, envelope)).status, 204);
  assert.equal(f.requests.length, 2);
});

test("rejects malformed PKCS#8 locally and logs only an allowlisted code", async t => {
  const f = fixture(t);
  f.env.FCM_PRIVATE_KEY = "-----BEGIN PRIVATE KEY-----\nmalformed-fixture\n-----END PRIVATE KEY-----";
  const { callbackURL } = await f.register();
  assert.equal((await f.send(callbackURL, envelope)).status, 503);
  assert.equal(f.requests.length, 0);
  assert.deepEqual(f.errors.mock.calls.map(call => JSON.parse(call.arguments[0])),
    [{ event: "linebreak_delivery_failure", stage: "pem_import", code: "invalid_pkcs8" }]);
});

test("rejects OAuth and FCM redirects without forwarding credentials", async t => {
  const f = fixture(t);
  const { callbackURL } = await f.register();
  const redirect = () => Response.redirect("https://redirect.example.test/", 307);
  f.exchange(redirect);
  assert.equal((await f.send(callbackURL, envelope)).status, 503);
  assert.deepEqual(f.requests.map(r => [r.url, r.options.redirect]), [[oauth, "manual"]]);
  f.requests.length = 0;
  f.exchange(() => Response.json({ access_token: "fixture-access", expires_in: 3600 }));
  f.respond(redirect);
  assert.equal((await f.send(callbackURL, envelope)).status, 502);
  assert.equal(f.requests.length, 2);
  assert.ok(f.requests.every(r => r.options.redirect === "manual" && !r.url.includes("example.test")));
});

test("reports only the OAuth status and allowlisted error code", async t => {
  const f = fixture(t);
  const { callbackURL } = await f.register();
  f.exchange(() => Response.json({ error: "invalid_grant", error_description: "fixture error detail" }, { status: 400 }));
  assert.equal((await f.send(callbackURL, envelope)).status, 503);
  assert.equal(f.requests.length, 1);
  assert.deepEqual(f.errors.mock.calls.map(call => JSON.parse(call.arguments[0])),
    [{ event: "linebreak_delivery_failure", stage: "oauth_token", code: "invalid_grant", status: 400 }]);
});
