const oauthUrl = "https://oauth2.googleapis.com/token";
const scope = "https://www.googleapis.com/auth/firebase.messaging";
const encoder = new TextEncoder();
const tokens = new WeakMap();

export function base64url(bytes) {
  return btoa(String.fromCharCode(...bytes)).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");
}

const oauthErrors = new Set([
  "invalid_request", "invalid_client", "invalid_grant", "unauthorized_client",
  "unsupported_grant_type", "invalid_scope", "access_denied", "server_error", "temporarily_unavailable",
]);
const fcmErrors = new Set([
  "INVALID_ARGUMENT", "UNAUTHENTICATED", "PERMISSION_DENIED", "NOT_FOUND", "UNREGISTERED",
  "SENDER_ID_MISMATCH", "QUOTA_EXCEEDED", "RESOURCE_EXHAUSTED", "INTERNAL", "UNAVAILABLE",
  "THIRD_PARTY_AUTH_ERROR", "SERVICE_DISABLED", "IAM_PERMISSION_DENIED",
  "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
]);

export function reportFailure(stage, code, status) {
  console.error(JSON.stringify({ event: "linebreak_delivery_failure", stage, code, status }));
}

async function accessToken(env) {
  const cached = tokens.get(env);
  const now = Math.floor(Date.now() / 1000);
  if (cached && now < cached.expiresAt) return cached.value;

  const claims = { iss: env.FCM_CLIENT_EMAIL, scope, aud: oauthUrl, iat: now, exp: now + 3600 };
  const segment = value => base64url(encoder.encode(JSON.stringify(value)));
  const input = segment({ alg: "RS256", typ: "JWT" }) + "." + segment(claims);

  let key;
  try {
    const pem = env.FCM_PRIVATE_KEY.replace(/\\[rn]/g, " ").trim();
    const pkcs8 = /^-----BEGIN PRIVATE KEY-----([\s\S]+)-----END PRIVATE KEY-----$/.exec(pem);
    if (!pkcs8) throw new Error("Expected a PKCS#8 private key");
    const der = Uint8Array.from(atob(pkcs8[1].replace(/\s/g, "")), c => c.charCodeAt(0));
    key = await crypto.subtle.importKey("pkcs8", der,
      { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  } catch {
    reportFailure("pem_import", "invalid_pkcs8");
    return null;
  }

  let signature;
  try {
    signature = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, encoder.encode(input));
  } catch {
    reportFailure("oauth_token", "signing_failed");
    return null;
  }

  let result;
  try {
    result = await fetch(oauthUrl, {
      // Workers with this compatibility date reject the "error" mode before sending.
      method: "POST", redirect: "manual",
      body: new URLSearchParams({
        grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
        assertion: input + "." + base64url(new Uint8Array(signature)),
      }),
    });
  } catch {
    reportFailure("oauth_token", "transport_failed");
    return null;
  }
  const body = await result.json().catch(() => null);
  if (!result.ok) {
    reportFailure("oauth_token", oauthErrors.has(body?.error) ? body.error : "unknown_error", result.status);
    return null;
  }
  const { access_token: value, expires_in: seconds } = body ?? {};
  if (typeof value !== "string" || !value || !Number.isSafeInteger(seconds) || seconds <= 0) {
    reportFailure("oauth_token", "invalid_response", result.status);
    return null;
  }
  tokens.set(env, { value, expiresAt: now + seconds });
  return value;
}

function fcmErrorCode(error) {
  for (const detail of Array.isArray(error?.details) ? error.details : []) {
    const type = detail?.["@type"];
    const code = type === "type.googleapis.com/google.rpc.ErrorInfo" ? detail.reason
      : type === "type.googleapis.com/google.firebase.fcm.v1.FcmError" ? detail.errorCode : null;
    if (fcmErrors.has(code)) return code;
  }
  return fcmErrors.has(error?.status) ? error.status : "unknown_error";
}

function invalidDevice(error) {
  if (!error) return false;
  const details = Array.isArray(error.details) ? error.details : [];
  if (error.status === "UNREGISTERED" || details.some(detail =>
    detail?.["@type"] === "type.googleapis.com/google.firebase.fcm.v1.FcmError" &&
    detail.errorCode === "UNREGISTERED")) return true;
  if (error.status !== "INVALID_ARGUMENT") return false;
  // INVALID_ARGUMENT also covers invalid message fields, which leave the device usable.
  return /registration token is not a valid FCM registration token/i.test(error.message ?? "") ||
    details.some(detail => detail?.["@type"] === "type.googleapis.com/google.rpc.BadRequest" &&
      Array.isArray(detail.fieldViolations) && detail.fieldViolations.some(field => field?.field === "message.token"));
}

export async function dispatch(env, token, envelope) {
  if (!env.FCM_PROJECT_ID || !env.FCM_CLIENT_EMAIL || !env.FCM_PRIVATE_KEY) {
    reportFailure("configuration", "missing_binding");
    return 503;
  }
  const auth = await accessToken(env);
  if (!auth) return 503;

  let result;
  try {
    result = await fetch(
      "https://fcm.googleapis.com/v1/projects/" + encodeURIComponent(env.FCM_PROJECT_ID) + "/messages:send",
      {
        method: "POST", redirect: "manual",
        headers: { authorization: "Bearer " + auth, "content-type": "application/json" },
        body: JSON.stringify({ message: { token, android: { priority: "HIGH" },
          data: { linebreak: JSON.stringify(envelope) } } }),
      },
    );
  } catch {
    reportFailure("fcm_send", "transport_failed");
    return 503;
  }
  if (result.ok) return 204;

  const body = await result.json().catch(() => null);
  reportFailure("fcm_send", fcmErrorCode(body?.error), result.status);
  if (result.status === 404) return 410;
  if (result.status === 429) return 429;
  if (result.status >= 500) return 503;
  if (result.status === 401 && tokens.get(env)?.value === auth) tokens.delete(env);
  return invalidDevice(body?.error) ? 410 : 502;
}
