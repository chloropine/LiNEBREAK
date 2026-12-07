"use strict";

(() => {
  function decodePayload(fragment) {
    if (!/^[A-Za-z0-9_-]+={0,2}$/.test(fragment)) throw new Error();
    const digits = fragment.replace(/=+$/, "");
    const remainder = digits.length % 4;
    if (remainder === 1) throw new Error();
    const padded = digits.padEnd(digits.length + (4 - remainder) % 4, "=");
    if (fragment !== digits && fragment !== padded) throw new Error();

    const binary = atob(padded.replace(/-/g, "+").replace(/_/g, "/"));
    const bytes = Uint8Array.from(binary, char => char.charCodeAt(0));
    return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
  }

  function parseOrigin(raw) {
    // Check spelling first. URL would silently discard empty delimiters,
    // a default port, or a path that normalizes back to the root.
    if (typeof raw !== "string" || /[@\\?#\s\p{Cc}]/u.test(raw)) throw new Error();
    const authority = /^https?:\/\/(?:\[[a-f\d:.]+\]|[^\[\]:/]+)(?::(\d+))?\/?$/i.exec(raw);
    if (!authority) throw new Error();
    if (authority[1] !== undefined) {
      const port = Number(authority[1]);
      if (port < 1 || port > 65535) throw new Error();
    }
    const url = new URL(raw);
    if (!url.hostname || url.origin === "null") throw new Error();
    return url;
  }

  function isLoopback(host) {
    // URL.hostname already canonicalized IPv4 and compressed bracketed IPv6.
    return host === "localhost" || host === "[::1]" ||
      /^127(?:\.\d+){3}$/.test(host) ||
      /^\[::ffff:7f[\da-f]{2}:[\da-f]+\]$/.test(host);
  }

  function parsePairing(fragment) {
    const payload = decodePayload(fragment);
    if (!payload || typeof payload !== "object" || Array.isArray(payload)) throw new Error();
    const { code, urls, name } = payload;
    if (typeof code !== "string" || !/^[A-Za-z0-9_-]+$/.test(code)) throw new Error();
    if (!Array.isArray(urls) || !urls.length) throw new Error();
    if (name != null && typeof name !== "string") throw new Error();
    const label = name?.trim() || "";

    const origins = new Set();
    const remoteOrigins = new Set();
    for (const raw of urls) {
      const url = parseOrigin(raw);
      origins.add(url.origin);
      if (!isLoopback(url.hostname)) remoteOrigins.add(url.origin);
    }
    const params = ["code=" + encodeURIComponent(code)];
    for (const origin of remoteOrigins.size ? remoteOrigins : origins) {
      params.push("url=" + encodeURIComponent(origin));
    }
    if (label) params.push("name=" + encodeURIComponent(label));
    return { label, target: "linebreak://pair?" + params.join("&") };
  }

  const valid = document.getElementById("valid");
  const invalid = document.getElementById("invalid");
  const missing = document.getElementById("missing");
  const openApp = document.getElementById("open-app");
  const namedServer = document.getElementById("named-server");
  const serverName = document.getElementById("server-name");
  const status = document.getElementById("copy-status");
  let copyTarget = "";

  function render() {
    copyTarget = "";
    openApp.removeAttribute("href");
    valid.hidden = invalid.hidden = missing.hidden = namedServer.hidden = true;
    serverName.textContent = "";
    status.textContent = "";

    const fragment = window.location.hash.slice(1);
    if (!fragment) {
      missing.hidden = false;
      return;
    }
    try {
      const { label, target } = parsePairing(fragment);
      openApp.href = target;
      serverName.textContent = label;
      namedServer.hidden = !label;
      copyTarget = "https://linebreak.cc/pair#" + fragment;
      valid.hidden = false;
    } catch {
      invalid.hidden = false;
    }
  }

  document.getElementById("copy-link").addEventListener("click", async () => {
    const target = copyTarget;
    if (!target) return;
    let message;
    try {
      await navigator.clipboard.writeText(target);
      message = "Pairing link copied.";
    } catch {
      message = "Copy the current address from your browser.";
    }
    if (copyTarget === target) status.textContent = message;
  });

  window.addEventListener("hashchange", render);
  render();
})();
