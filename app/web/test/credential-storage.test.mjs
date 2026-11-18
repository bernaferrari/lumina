import assert from "node:assert/strict";
import { readdir, readFile } from "node:fs/promises";
import test from "node:test";

// Controlled Web Storage fixtures: bearer credentials must land in the
// tab-scoped sessionStorage and never in the persistent localStorage.
class MemoryStorage {
  constructor() { this.map = new Map(); }
  getItem(key) { return this.map.has(key) ? this.map.get(key) : null; }
  setItem(key, value) { this.map.set(key, String(value)); }
  removeItem(key) { this.map.delete(key); }
  keys() { return [...this.map.keys()].sort(); }
}

const local = new MemoryStorage();
const session = new MemoryStorage();
globalThis.localStorage = local;
globalThis.sessionStorage = session;
globalThis.location = { origin: "https://viewer.example" };

const credentials = await import("../src/credentials.js");
const sso = await import("../src/sso.js");
const wormhole = await import("../src/wormhole.js");
const { parseGatewayFragment, gatewayTokenFor } = await import("../src/connect.js");

function reset() {
  local.map.clear();
  session.map.clear();
}

/** Minimal location/history for the SSO callback fragment. */
function withLocation(href, run) {
  const url = new URL(href);
  const replaced = [];
  globalThis.window = {
    location: {
      get origin() { return url.origin; },
      get pathname() { return url.pathname; },
      get search() { return url.search; },
      get hash() { return url.hash; },
    },
    history: {
      replaceState(_state, _title, next) {
        replaced.push(next);
        const target = new URL(next, url);
        url.search = target.search;
        url.hash = target.hash;
      },
    },
  };
  try {
    return { result: run(), replaced, href: url.href };
  } finally {
    delete globalThis.window;
  }
}

test("legacy localStorage credentials are deleted, not migrated; preferences stay", () => {
  reset();
  for (const key of credentials.LEGACY_LOCAL_CREDENTIAL_KEYS) local.setItem(key, `legacy-${key}`);
  local.setItem("lumina.wsUrl", "ws://127.0.0.1:8090");
  local.setItem("lumina.relayBaseUrl", "https://relay.example");
  local.setItem("lumina.theme", "dark");
  credentials.purgeLegacyCredentials();
  assert.deepEqual(local.keys(), ["lumina.relayBaseUrl", "lumina.theme", "lumina.wsUrl"]);
  assert.deepEqual(session.keys(), []);
  assert.equal(sso.getRelayToken(), null);
  assert.equal(wormhole.getStoredHostRegistration(), null);
});

test("the legacy key list covers every credential older builds persisted", () => {
  assert.deepEqual([...credentials.LEGACY_LOCAL_CREDENTIAL_KEYS].sort(), [
    "lumina.gatewayAccessToken",
    "lumina.hostDeviceId",
    "lumina.hostDeviceToken",
    "lumina.ssoIdentity",
    "lumina.ssoRelayToken",
  ]);
});

test("the SSO relay token from the callback fragment is tab-scoped and stripped", () => {
  reset();
  const { result, replaced, href } = withLocation(
    "https://viewer.example/?x=1#sso_token=controlled%2Btoken",
    () => { sso.startSsoLogin("https://viewer.example"); return sso.consumeSsoFragment(); },
  );
  assert.deepEqual(result, { token: "controlled+token", error: null });
  assert.deepEqual(replaced, ["/?x=1"]);
  assert.equal(href, "https://viewer.example/?x=1");
  assert.equal(session.getItem("lumina.ssoRelayToken"), "controlled+token");
  assert.deepEqual(local.keys(), []);
  assert.equal(sso.getRelayToken(), "controlled+token");
  assert.equal(sso.isSsoAuthenticated(), true);
  assert.deepEqual(sso.ssoAuthHeaders(), { Authorization: "Bearer controlled+token" });

  session.setItem("lumina.ssoIdentity", JSON.stringify({ email: "user@example.test" }));
  assert.deepEqual(sso.getSsoIdentity(), { email: "user@example.test" });
  sso.clearSsoSession();
  assert.deepEqual(session.keys(), []);
  assert.equal(sso.getRelayToken(), null);
  assert.equal(sso.getSsoIdentity(), null);
});

test("a host device registration is remembered only for the tab", () => {
  reset();
  wormhole.rememberHostRegistration("123456789", "controlled-device-token");
  assert.deepEqual(wormhole.getStoredHostRegistration(), { deviceId: "123456789", token: "controlled-device-token" });
  assert.deepEqual(session.keys(), ["lumina.hostDeviceId", "lumina.hostDeviceToken"]);
  assert.deepEqual(local.keys(), []);
  // Empty values leave the previous registration in place (unchanged contract).
  wormhole.rememberHostRegistration("", "");
  assert.equal(wormhole.getStoredHostRegistration()?.token, "controlled-device-token");
});

test("credentials fall back to memory when sessionStorage is unavailable", () => {
  reset();
  const blocked = {
    getItem() { throw new Error("blocked"); },
    setItem() { throw new Error("blocked"); },
    removeItem() { throw new Error("blocked"); },
  };
  globalThis.sessionStorage = blocked;
  try {
    credentials.writeSessionCredential("lumina.gatewayAccessToken", "controlled-gateway-token");
    assert.equal(credentials.readSessionCredential("lumina.gatewayAccessToken"), "controlled-gateway-token");
    credentials.removeSessionCredential("lumina.gatewayAccessToken");
    assert.equal(credentials.readSessionCredential("lumina.gatewayAccessToken"), null);
    assert.deepEqual(local.keys(), []);
  } finally {
    globalThis.sessionStorage = session;
  }
});

test("gateway viewer links carry the gateway URL and its access token", () => {
  const wsUrl = "ws://127.0.0.1:8090";
  assert.deepEqual(
    parseGatewayFragment(`#gateway=${encodeURIComponent(wsUrl)}&gatewayToken=abc_DEF-123`),
    { wsUrl, token: "abc_DEF-123" },
  );
  // Percent-encoded tokens round-trip exactly (as the gateway emits them).
  assert.deepEqual(
    parseGatewayFragment("gateway=wss%3A%2F%2Fgw.example%3A8443%2Fws&gatewayToken=a%2Bb%2Fc%3D%26d%20e"),
    { wsUrl: "wss://gw.example:8443/ws", token: "a+b/c=&d e" },
  );
  // A gateway link without a token still prefills the gateway.
  assert.deepEqual(parseGatewayFragment(`#gateway=${encodeURIComponent(wsUrl)}`), { wsUrl, token: null });
});

test("other fragments are not gateway links", () => {
  for (const hash of ["", "#", "#code=123456", "#sso_token=x", "#code=123456&device=123456789&key=k"]) {
    assert.equal(parseGatewayFragment(hash), null, hash);
  }
});

test("malformed gateway links are recognised (so they get stripped) but yield nothing usable", () => {
  const cases = [
    "#gateway=https%3A%2F%2Fgw.example&gatewayToken=t",
    "#gateway=javascript%3Aalert(1)&gatewayToken=t",
    "#gateway=ws%3A%2F%2Fuser%3Apass%40gw.example&gatewayToken=t",
    "#gateway=ws%3A%2F%2Fgw.example%23frag&gatewayToken=t",
    "#gateway=not%20a%20url&gatewayToken=t",
    "#gateway=ws%3A%2F%2Fa.example&gateway=ws%3A%2F%2Fb.example&gatewayToken=t",
    "#gatewayToken=orphan-token",
  ];
  for (const hash of cases) assert.deepEqual(parseGatewayFragment(hash), { wsUrl: null, token: null }, hash);
  const wsUrl = encodeURIComponent("ws://gw.example");
  for (const token of ["", "%20%20", "a%0Ab", "x&gatewayToken=y", "a".repeat(4097)]) {
    assert.equal(parseGatewayFragment(`#gateway=${wsUrl}&gatewayToken=${token}`).token, null, token);
  }
});

test("a gateway token is only sent to the gateway that issued it", () => {
  assert.equal(gatewayTokenFor("ws://127.0.0.1:8090", "t", "ws://127.0.0.1:8090"), "t");
  assert.equal(gatewayTokenFor("ws://127.0.0.1:8090/", "t", "ws://127.0.0.1:8090"), "t");
  assert.equal(gatewayTokenFor("ws://127.0.0.1:8091", "t", "ws://127.0.0.1:8090"), null);
  assert.equal(gatewayTokenFor("wss://127.0.0.1:8090", "t", "ws://127.0.0.1:8090"), null);
  assert.equal(gatewayTokenFor("ws://evil.example:8090", "t", "ws://127.0.0.1:8090"), null);
  assert.equal(gatewayTokenFor("ws://127.0.0.1:8090", "t", null), "t");
  assert.equal(gatewayTokenFor("ws://127.0.0.1:8090", null, "ws://127.0.0.1:8090"), null);
});

test("no viewer module keeps a credential in localStorage", async () => {
  const srcDir = new URL("../src/", import.meta.url);
  const names = (await readdir(srcDir)).filter(name => name.endsWith(".js"));
  const allowed = new Set([
    "lumina.wsUrl", "lumina.relayBaseUrl", "lumina.host", "RECENTS_KEY", "RELAY_RECENTS_KEY", "THEME_STORAGE_KEY",
  ]);
  for (const name of names) {
    const text = await readFile(new URL(name, srcDir), "utf8");
    for (const [, key] of text.matchAll(/localStorage\.(?:getItem|setItem)\(\s*["']?([\w.]+)/g)) {
      assert.ok(allowed.has(key), `${name} uses localStorage for ${key}`);
    }
    assert.doesNotMatch(text, /localStorage[^\n]*(?:[Tt]oken|[Pp]assword|[Ss]ecret)/, name);
  }
  const app = await readFile(new URL("app.js", srcDir), "utf8");
  const bootstrap = app.slice(app.indexOf("function bootstrap()"));
  assert.match(bootstrap, /^function bootstrap\(\) \{\s*(?:\/\/[^\n]*\n\s*)*purgeLegacyCredentials\(\);/);
  assert.match(bootstrap, /parseGatewayFragment\(location\.hash\)/);
  assert.match(bootstrap, /if \(pairingFragment \|\| invitation \|\| wormholeCode \|\| gatewayLink\) history\.replaceState\(null, "", location\.pathname \+ location\.search\);/);
});


test("SSO credentials are never sent to another relay operator", () => {
  reset();
  withLocation("https://relay-a.example/#sso_token=controlled-token", () => {
    sso.startSsoLogin("https://relay-a.example");
    sso.consumeSsoFragment();
  });
  assert.equal(sso.getRelayToken("https://relay-a.example"), "controlled-token");
  assert.equal(sso.getRelayToken("https://relay-b.example"), null);
  assert.equal(sso.getRelayToken("https://relay-a.example.attacker.test"), null);
  assert.equal(sso.getRelayToken("http://relay-a.example"), null);
});

test("an independently hosted viewer cannot start a relay SSO callback", async () => {
  reset();
  const { result, href } = withLocation("https://viewer.example/", () => {
    assert.throws(() => sso.startSsoLogin("https://relay-a.example"), /viewer hosted by your relay/);
    return sso.fetchSsoConfig("https://relay-a.example");
  });
  assert.deepEqual(await result, { enabled: false });
  assert.equal(href, "https://viewer.example/");
  assert.deepEqual(session.keys(), []);
});

test("unsolicited and malformed SSO callbacks are stripped without throwing", () => {
  reset();
  const unsolicited = withLocation("https://viewer.example/#sso_token=controlled-token", () => sso.consumeSsoFragment());
  assert.equal(unsolicited.result.token, null);
  assert.ok(unsolicited.result.error);
  assert.equal(unsolicited.href, "https://viewer.example/");
  const malformed = withLocation("https://viewer.example/#sso_token=%broken", () => {
    sso.startSsoLogin("https://viewer.example");
    return sso.consumeSsoFragment();
  });
  assert.equal(malformed.result.token, null);
  assert.ok(malformed.result.error);
  assert.equal(malformed.href, "https://viewer.example/");
});


test("write-denied storage cannot hide newer memory credentials or undo sign-out", () => {
  reset();
  const backing = new Map([["controlled-key", "stale-token"]]);
  globalThis.sessionStorage = {
    getItem(key) { return backing.get(key) ?? null; },
    setItem() { throw new Error("quota"); },
    removeItem() { throw new Error("blocked"); },
  };
  try {
    credentials.writeSessionCredential("controlled-key", "fresh-token");
    assert.equal(credentials.readSessionCredential("controlled-key"), "fresh-token");
    credentials.writeSessionCredential("new-controlled-key", "new-token");
    assert.equal(credentials.readSessionCredential("new-controlled-key"), "new-token");
    credentials.removeSessionCredential("controlled-key");
    assert.equal(credentials.readSessionCredential("controlled-key"), null);
    assert.equal(backing.get("controlled-key"), "stale-token");
  } finally {
    globalThis.sessionStorage = session;
    credentials.removeSessionCredential("controlled-key");
    credentials.removeSessionCredential("new-controlled-key");
  }
});
