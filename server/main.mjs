import { createServer } from "node:http";
import { createServer as createHttpsServer } from "node:https";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { createHash, createHmac, randomBytes, randomInt, randomUUID, timingSafeEqual } from "node:crypto";
import { DatabaseSync } from "node:sqlite";
import { execFile } from "node:child_process";
import { fileURLToPath } from "node:url";
import { createPanel } from "./panel.mjs";
import { periodAt, quotaFor } from "./quota.mjs";

const minute = 60_000;
const digest = value => createHash("sha256").update(value).digest("hex");

class ApiError extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
  }
}

function normalizedEmail(value) {
  const email = typeof value === "string" ? value.trim().toLowerCase() : "";
  if (!/^[a-z0-9_+.%-]+@[a-z0-9-]+(?:\.[a-z0-9-]+)+$/.test(email) || email.length > 254) {
    throw new ApiError(400, "invalid_email");
  }
  return email;
}

async function jsonBody(request) {
  const chunks = [];
  let size = 0;
  for await (const chunk of request) {
    size += chunk.length;
    if (size <= 4096) chunks.push(chunk);
  }
  if (size > 4096) throw new ApiError(413, "large_request");
  try {
    const body = JSON.parse(Buffer.concat(chunks));
    if (body === null || typeof body !== "object" || Array.isArray(body)) throw new Error();
    return body;
  } catch {
    throw new ApiError(400, "invalid_request");
  }
}

export function createAccountServer({ file, secret, sendCode, panel, profile, tls, clock = Date.now }) {
  if (Buffer.byteLength(secret) < 32) throw new Error("AUTH_SECRET must contain at least 32 bytes");
  const db = new DatabaseSync(file);
  db.exec(`
    PRAGMA journal_mode = WAL;
    PRAGMA foreign_keys = ON;
    PRAGMA busy_timeout = 3000;
    CREATE TABLE IF NOT EXISTS accounts (email TEXT PRIMARY KEY, first_period TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS unlimited_accounts (email TEXT PRIMARY KEY REFERENCES accounts(email));
    CREATE TABLE IF NOT EXISTS codes (
      email TEXT PRIMARY KEY, verifier TEXT NOT NULL, expires INTEGER NOT NULL, attempts INTEGER NOT NULL
    );
    CREATE TABLE IF NOT EXISTS sessions (
      token TEXT PRIMARY KEY, email TEXT NOT NULL REFERENCES accounts(email), expires INTEGER NOT NULL
    );
    CREATE TABLE IF NOT EXISTS periods (
      email TEXT NOT NULL REFERENCES accounts(email), month TEXT NOT NULL, uuid TEXT NOT NULL UNIQUE,
      panel_name TEXT NOT NULL UNIQUE, quota INTEGER NOT NULL, ends_at INTEGER NOT NULL,
      provisioned INTEGER NOT NULL DEFAULT 0,
      PRIMARY KEY (email, month)
    );
    CREATE TABLE IF NOT EXISTS request_limits (
      bucket TEXT PRIMARY KEY, hits INTEGER NOT NULL, expires INTEGER NOT NULL
    );
  `);
  const sql = statement => db.prepare(statement);
  if (!sql("PRAGMA table_info(periods)").all().some(column => column.name === "provisioned")) {
    db.exec("ALTER TABLE periods ADD COLUMN provisioned INTEGER NOT NULL DEFAULT 0");
  }
  const verifier = (email, code) => createHmac("sha256", secret).update(email + "\0" + code).digest("hex");
  const pending = new Map();

  function limit(bucket, max, duration, now) {
    sql("DELETE FROM request_limits WHERE expires <= ?").run(now);
    const result = sql(`INSERT INTO request_limits VALUES (?, 1, ?)
      ON CONFLICT(bucket) DO UPDATE SET hits = hits + 1 RETURNING hits`).get(bucket, now + duration);
    if (result.hits > max) throw new ApiError(429, "try_later");
  }

  async function requestCode(request, now) {
    const { email: value } = await jsonBody(request);
    const email = normalizedEmail(value);
    limit("ip/" + request.socket.remoteAddress, 30, 60 * minute, now);
    limit("email/" + email, 3, 15 * minute, now);
    limit("cooldown/" + email, 1, minute, now);
    const code = String(randomInt(1_000_000)).padStart(6, "0");
    const hash = verifier(email, code);
    sql("DELETE FROM codes WHERE expires <= ?").run(now);
    sql("INSERT OR REPLACE INTO codes VALUES (?, ?, ?, 5)").run(email, hash, now + 10 * minute);
    try {
      await sendCode(email, code);
    } catch {
      sql("DELETE FROM codes WHERE email = ? AND verifier = ?").run(email, hash);
      throw new ApiError(503, "mail_unavailable");
    }
    return { sent: true };
  }

  async function signIn(request, now) {
    const { email: value, code } = await jsonBody(request);
    const email = normalizedEmail(value);
    if (typeof code !== "string" || !/^\d{6}$/.test(code)) throw new ApiError(400, "invalid_code");
    limit("verify/" + request.socket.remoteAddress, 120, 60 * minute, now);
    const row = sql("SELECT * FROM codes WHERE email = ? AND expires > ? AND attempts > 0").get(email, now);
    if (!row) throw new ApiError(400, "invalid_code");
    if (!timingSafeEqual(Buffer.from(row.verifier), Buffer.from(verifier(email, code)))) {
      sql("UPDATE codes SET attempts = attempts - 1 WHERE email = ?").run(email);
      throw new ApiError(400, "invalid_code");
    }
    const token = randomBytes(32).toString("base64url");
    db.exec("BEGIN");
    try {
      sql("DELETE FROM codes WHERE email = ?").run(email);
      sql("INSERT OR IGNORE INTO accounts VALUES (?, ?)").run(email, periodAt(now).key);
      sql("DELETE FROM sessions WHERE expires <= ?").run(now);
      sql("INSERT INTO sessions VALUES (?, ?, ?)").run(digest(token), email, now + 30 * 24 * 60 * minute);
      db.exec("COMMIT");
    } catch (error) {
      db.exec("ROLLBACK");
      throw error;
    }
    return { token, email };
  }

  function authenticate(request, now) {
    const token = /^Bearer ([A-Za-z0-9_-]{43})$/.exec(request.headers.authorization || "");
    if (!token) throw new ApiError(401, "sign_in_required");
    const hash = digest(token[1]);
    const account = sql(`SELECT accounts.* FROM sessions JOIN accounts USING (email)
      WHERE sessions.token = ? AND sessions.expires > ?`).get(hash, now);
    if (!account) throw new ApiError(401, "sign_in_required");
    return { account, hash };
  }

  async function provision(period, quota) {
    let stats = await panel.stats(period.panel_name);
    if (stats === null && !period.provisioned) {
      try {
        await panel.add({ ...period, quota });
      } catch {
        stats = await panel.stats(period.panel_name);
        if (stats === null) throw new Error("Panel provisioning failed");
      }
      if (stats === null) stats = await panel.stats(period.panel_name);
    }
    if (stats === null) throw new Error("Panel counters are unavailable");
    if (period.quota !== quota) {
      const exhausted = period.quota > 0 && stats.used >= period.quota;
      await panel.setQuota(period, quota, exhausted && !stats.enabled);
      stats = await panel.stats(period.panel_name);
      if (stats === null) throw new Error("Panel counters are unavailable after updating the quota");
    }
    if (!period.provisioned || period.quota !== quota) {
      sql("UPDATE periods SET provisioned = 1, quota = ? WHERE uuid = ?").run(quota, period.uuid);
    }
    return stats;
  }

  async function access(account, now) {
    const current = periodAt(now);
    const unlimited = Boolean(sql("SELECT 1 FROM unlimited_accounts WHERE email = ?").get(account.email));
    const monthlyQuota = quotaFor(account.first_period, current.key);
    let period = sql("SELECT * FROM periods WHERE email = ? AND month = ?").get(account.email, current.key);
    if (!period) {
      const uuid = randomUUID();
      sql("INSERT OR IGNORE INTO periods (email, month, uuid, panel_name, quota, ends_at) VALUES (?, ?, ?, ?, ?, ?)").run(
        account.email, current.key, uuid, "vpn-" + uuid,
        unlimited ? 0 : monthlyQuota, current.endsAt,
      );
      period = sql("SELECT * FROM periods WHERE email = ? AND month = ?").get(account.email, current.key);
    }
    const quota = unlimited ? 0 : period.quota || monthlyQuota;
    let task = pending.get(period.uuid);
    if (!task) {
      task = provision(period, quota).finally(() => pending.delete(period.uuid));
      pending.set(period.uuid, task);
    }
    let stats;
    try {
      stats = await task;
    } catch {
      throw new ApiError(503, "panel_unavailable");
    }
    const remainingBytes = Math.max(0, quota - stats.used);
    const state = !unlimited && remainingBytes === 0 ? "exhausted"
      : !stats.enabled || clock() >= period.ends_at ? "unavailable" : "active";
    return {
      state, unlimited, remainingBytes, quotaBytes: quota,
      renewsAt: new Date(period.ends_at).toISOString(),
      profile: state === "active" ? { ...profile, uuid: period.uuid } : null,
    };
  }

  const makeServer = tls ? createHttpsServer : createServer;
  const server = makeServer({ ...tls, requestTimeout: 15_000, headersTimeout: 10_000 }, async (request, response) => {
    let status = 200;
    let result;
    try {
      const now = clock();
      switch (request.method + " " + request.url) {
        case "GET /health": result = { ok: true }; break;
        case "POST /v1/auth/code": result = await requestCode(request, now); break;
        case "POST /v1/auth/verify": result = await signIn(request, now); break;
        case "GET /v1/access": result = await access(authenticate(request, now).account, now); break;
        case "POST /v1/auth/logout":
          sql("DELETE FROM sessions WHERE token = ?").run(authenticate(request, now).hash);
          result = { ok: true };
          break;
        default: throw new ApiError(404, "not_found");
      }
    } catch (error) {
      status = error instanceof ApiError ? error.status : 500;
      result = { error: status === 500 ? "server_error" : error.message };
      if (status === 500) console.error(error.name);
    }
    response.writeHead(status, { "content-type": "application/json", "cache-control": "no-store" });
    response.end(JSON.stringify(result));
  });
  server.once("close", () => db.close());
  return server;
}

function mailSender(from, program) {
  if (normalizedEmail(from) !== from) throw new Error("Configure MAIL_FROM");
  return (email, code) => new Promise((resolve, reject) => {
    const child = execFile(program, ["-i", "-f", from, "--", email], { timeout: 12_000 },
      error => error ? reject(error) : resolve());
    child.stdin.on("error", reject);
    child.stdin.end([
      "From: " + from, "To: " + email, "Subject: VPN sign-in code",
      "Content-Type: text/plain; charset=UTF-8", "", "Your VPN sign-in code: " + code,
      "This code expires in 10 minutes.", "",
    ].join("\r\n"));
  });
}

function cloudflareMailSender(from, accountId, token) {
  if (normalizedEmail(from) !== from || !/^[0-9a-f]{32}$/i.test(accountId || "") || !token?.trim()) {
    throw new Error("Configure MAIL_FROM, CF_MAIL_ACCOUNT_ID and CF_MAIL_TOKEN");
  }
  const endpoint = `https://api.cloudflare.com/client/v4/accounts/${accountId}/email/sending/send`;
  return async (email, code) => {
    const response = await fetch(endpoint, {
      method: "POST",
      redirect: "error",
      headers: { authorization: "Bearer " + token, "content-type": "application/json" },
      body: JSON.stringify({
        from, to: email, subject: "Код входа в Мой VPN",
        text: `Твой код входа в Мой VPN: ${code}. Код действует 10 минут.`,
      }),
      signal: AbortSignal.timeout(12_000),
    });
    const data = await response.json();
    const delivered = data.result?.delivered ?? [];
    const queued = data.result?.queued ?? [];
    if (!response.ok || data.success !== true || ![...delivered, ...queued].includes(email)) {
      throw new Error("Cloudflare rejected the sign-in email");
    }
  };
}

function fromEnvironment(env, tls) {
  const port = Number(env.VPN_PORT || 443);
  const wsPath = env.VPN_WS_PATH;
  if (!env.VPN_HOST || !Number.isInteger(port) || port < 1 || port > 65535 ||
      !wsPath?.startsWith("/") || /[\r\n]/.test(wsPath)) {
    throw new Error("Configure VPN_HOST, VPN_PORT and VPN_WS_PATH");
  }
  return createAccountServer({
    tls,
    file: env.DB_PATH || "accounts.sqlite", secret: env.AUTH_SECRET || "",
    sendCode: env.CF_MAIL_ACCOUNT_ID || env.CF_MAIL_TOKEN
      ? cloudflareMailSender(env.MAIL_FROM, env.CF_MAIL_ACCOUNT_ID, env.CF_MAIL_TOKEN)
      : mailSender(env.MAIL_FROM, env.SENDMAIL_PATH || "/usr/sbin/sendmail"),
    panel: createPanel({
      url: env.PANEL_URL, token: env.PANEL_TOKEN, inboundId: Number(env.PANEL_INBOUND_ID),
      loopback: env.PANEL_LOOPBACK === "1",
    }),
    profile: {
      server: env.VPN_HOST, port, tlsName: env.VPN_TLS_NAME || env.VPN_HOST,
      wsHost: env.VPN_WS_HOST || env.VPN_HOST, wsPath,
    },
  });
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const { MYVPN_TLS_PORT, CREDENTIALS_DIRECTORY, PORT } = process.env;
  const port = Number(MYVPN_TLS_PORT || PORT || 8787);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error("Invalid API port");
  let tls;
  if (MYVPN_TLS_PORT) {
    if (!CREDENTIALS_DIRECTORY) throw new Error("TLS credentials directory missing");
    tls = {
      cert: readFileSync(join(CREDENTIALS_DIRECTORY, "myvpn-cert.pem")),
      key: readFileSync(join(CREDENTIALS_DIRECTORY, "myvpn-key.pem")),
      minVersion: "TLSv1.2",
    };
  }
  const host = tls ? "0.0.0.0" : "127.0.0.1";
  fromEnvironment(process.env, tls).listen(port, host, () => console.log("VPN API listening on " + host + ":" + port));
}

