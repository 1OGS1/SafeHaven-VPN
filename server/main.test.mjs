import { once } from "node:events";
import { createServer } from "node:http";
import test from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, rmSync, rmdirSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { createAccountServer } from "./main.mjs";
import { createPanel } from "./panel.mjs";

async function listen(server) {
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  return "http://127.0.0.1:" + server.address().port;
}

test("shared email quota, single provisioning, exhaustion and renewal", async t => {
  const traffic = new Map();
  let creates = 0;
  const panelServer = createServer(async (request, response) => {
    assert.equal(request.headers.authorization, "Bearer panel-test");
    response.setHeader("content-type", "application/json");
    if (request.method === "POST" && request.url === "/panel/api/clients/add") {
      const chunks = [];
      for await (const chunk of request) chunks.push(chunk);
      const payload = JSON.parse(Buffer.concat(chunks));
      assert.deepEqual(payload.inboundIds, [24]);
      const { client } = payload;
      assert.match(client.id, /^[0-9a-f-]{36}$/);
      assert.equal(client.flow, "");
      assert.equal(client.trafficReset, "never");
      assert.equal(client.totalGB, creates === 0 ? 5_000_000_000 : 2_000_000_000);
      assert.equal(client.expiryTime, Date.parse(
        creates === 0 ? "2027-01-31T21:00:00Z" : "2027-02-28T21:00:00Z"));
      traffic.set(client.email, { up: 0, down: 0, enable: true });
      creates++;
      response.end(JSON.stringify({ success: true }));
    } else {
      assert.equal(request.method, "GET");
      assert.match(request.url, /^\/panel\/api\/clients\/traffic\/vpn-[0-9a-f-]{36}$/);
      const email = request.url.split("/").pop();
      response.end(JSON.stringify({ success: true, obj: traffic.get(email) ?? null }));
    }
  });
  t.after(() => panelServer.close());
  const panel = createPanel({ url: await listen(panelServer), inboundId: 24, token: "panel-test" });
  let sentCode;
  let now = Date.parse("2027-01-31T20:58:00Z");
  const server = createAccountServer({
    file: ":memory:", secret: "x".repeat(32), clock: () => now, panel,
    profile: { server: "vpn.example.test", port: 443, wsPath: "/ws" },
    sendCode: async (email, code) => {
      assert.equal(email, "person@example.test");
      sentCode = code;
    },
  });
  t.after(() => server.close());
  const base = await listen(server);
  async function call(path, body, token) {
    const headers = body ? { "content-type": "application/json" } : {};
    if (token) headers.authorization = "Bearer " + token;
    const response = await fetch(base + path, { headers, method: body ? "POST" : "GET", body: body && JSON.stringify(body) });
    return [response.status, await response.json()];
  }
  const email = "Person@Example.test";
  assert.equal((await call("/v1/access"))[0], 401);
  assert.deepEqual(await call("/v1/auth/code", { email }), [200, { sent: true }]);
  const wrongCode = sentCode === "123456" ? "654321" : "123456";
  assert.equal((await call("/v1/auth/verify", { email, code: wrongCode }))[0], 400);
  const signIn = () => call("/v1/auth/verify", { email, code: sentCode });
  const [firstStatus, firstUser] = await signIn();
  assert.equal(firstStatus, 200);
  assert.equal((await signIn())[0], 400);
  now += 60_000;
  await call("/v1/auth/code", { email });
  const [secondStatus, secondUser] = await signIn();
  assert.equal(secondStatus, 200);
  assert.notEqual(firstUser.token, secondUser.token);
  const access = token => call("/v1/access", undefined, token);
  const [a, b] = await Promise.all([access(firstUser.token), access(secondUser.token)]);
  assert.equal(creates, 1);
  assert.deepEqual(a, b);
  assert.equal(a[1].remainingBytes, 5_000_000_000);
  const firstPanelEmail = "vpn-" + a[1].profile.uuid;
  const stats = traffic.get(firstPanelEmail);
  stats.up = 900_000_000;
  stats.down = 4_100_000_001;
  const exhausted = (await access(secondUser.token))[1];
  assert.equal(exhausted.state, "exhausted");
  assert.equal(exhausted.remainingBytes, 0);
  assert.equal(exhausted.profile, null);
  traffic.delete(firstPanelEmail);
  assert.deepEqual(await access(secondUser.token), [503, { error: "panel_unavailable" }]);
  assert.equal(creates, 1);
  now += 60_000;
  const renewed = (await access(firstUser.token))[1];
  assert.equal(renewed.state, "active");
  assert.equal(renewed.remainingBytes, 2_000_000_000);
  assert.notEqual(renewed.profile.uuid, a[1].profile.uuid);
  assert.equal((await call("/v1/auth/logout", {}, firstUser.token))[0], 200);
  assert.equal((await access(firstUser.token))[0], 401);
  assert.equal((await access(secondUser.token))[0], 200);
});

test("an account grant removes the existing cap and carries over to the next month", async t => {
  const folder = mkdtempSync(join(tmpdir(), "safehaven-unlimited-"));
  const file = join(folder, "accounts.sqlite");
  const clients = new Map();
  const email = "owner@example.test";
  let now = Date.parse("2027-01-31T20:59:00Z");
  let code;
  let changes = 0;
  const server = createAccountServer({
    file, secret: "x".repeat(32), clock: () => now, profile: { server: "vpn.example.test" },
    sendCode: async (_email, digits) => { code = digits; },
    panel: {
      add(period) { clients.set(period.panel_name, { used: 0, enabled: true, quota: period.quota }); },
      stats(name) { return clients.get(name) ?? null; },
      setQuota(period, quota, enable) {
        const client = clients.get(period.panel_name);
        client.quota = quota;
        client.enabled ||= enable;
        changes++;
      },
    },
  });
  t.after(async () => {
    await new Promise(resolve => server.close(resolve));
    for (const suffix of ["", "-wal", "-shm"]) rmSync(file + suffix, { force: true });
    rmdirSync(folder);
  });
  const base = await listen(server);
  const post = (path, data) => fetch(base + path, {
    method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(data),
  }).then(response => response.json());
  await post("/v1/auth/code", { email });
  const { token } = await post("/v1/auth/verify", { email, code });
  const access = () => fetch(base + "/v1/access", {
    headers: { authorization: "Bearer " + token },
  }).then(response => response.json());
  const first = await access();
  const current = clients.get("vpn-" + first.profile.uuid);
  current.used = first.quotaBytes;
  current.enabled = false;
  assert.equal((await access()).state, "exhausted");
  const db = new DatabaseSync(file);
  try { db.prepare("INSERT INTO unlimited_accounts VALUES (?)").run(email); }
  finally { db.close(); }
  const [unlimited, concurrent] = await Promise.all([access(), access()]);
  assert.equal(unlimited.state, "active");
  assert.equal(unlimited.unlimited, true);
  assert.equal(unlimited.profile.uuid, first.profile.uuid);
  assert.deepEqual(concurrent, unlimited);
  assert.equal(changes, 1);
  assert.equal(current.quota, 0);
  assert.equal(current.used, first.quotaBytes);
  now += 60_000;
  const renewed = await access();
  assert.equal(renewed.state, "active");
  assert.equal(renewed.unlimited, true);
  assert.equal(clients.get("vpn-" + renewed.profile.uuid).quota, 0);
});

