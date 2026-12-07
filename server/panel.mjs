import { request as httpsRequest } from "node:https";

function panelUrl(value) {
  const url = new URL(value);
  const local = ["127.0.0.1", "[::1]", "localhost"].includes(url.hostname);
  if ((url.protocol !== "https:" && !(local && url.protocol === "http:")) ||
      url.username || url.password || url.search || url.hash) {
    throw new Error("Invalid PANEL_URL");
  }
  return url.href.replace(/\/$/, "");
}

export function createPanel({ url, inboundId, token, loopback = false }) {
  const base = panelUrl(url);
  if (!Number.isSafeInteger(inboundId) || inboundId < 1 || !token?.trim()) {
    throw new Error("Configure PANEL_INBOUND_ID and PANEL_TOKEN");
  }
  if (loopback && !base.startsWith("https:")) throw new Error("Loopback override requires HTTPS");

  function requestLocally(url, method, headers, body, signal) {
    return new Promise((resolve, reject) => {
      const request = httpsRequest(url, {
        method, headers, signal, family: 4,
        lookup(_hostname, _options, callback) { callback(null, "127.0.0.1", 4); },
      }, response => {
        const chunks = [];
        let size = 0;
        response.on("error", reject);
        response.on("data", chunk => {
          size += chunk.length;
          if (size > 65536) response.destroy(new Error("Panel response too large"));
          else chunks.push(chunk);
        });
        response.on("end", () => {
          try {
            resolve({ ok: response.statusCode >= 200 && response.statusCode < 300, data: JSON.parse(Buffer.concat(chunks)) });
          } catch (error) {
            reject(error);
          }
        });
      });
      request.on("error", reject);
      request.end(body);
    });
  }

  async function call(path, body) {
    const url = base + "/panel/api/clients" + path;
    const method = body ? "POST" : "GET";
    const headers = { authorization: "Bearer " + token, "content-type": "application/json" };
    const payload = body ? JSON.stringify(body) : undefined;
    const signal = AbortSignal.timeout(5000);
    let result;
    if (loopback) {
      result = await requestLocally(url, method, headers, payload, signal);
    } else {
      const response = await fetch(url, { method, headers, body: payload, redirect: "manual", signal });
      result = { ok: response.ok, data: await response.json() };
    }
    if (!result.ok || result.data.success !== true) {
      throw new Error("Panel API rejected request");
    }
    return result.data.obj;
  }

  return {
    async add(period) {
      const client = {
        id: period.uuid, email: period.panel_name, flow: "", enable: true,
        expiryTime: period.ends_at, totalGB: period.quota, limitIp: 0, trafficReset: "never",
      };
      await call("/add", { client, inboundIds: [inboundId] });
    },
    async setQuota(period, quota, enable) {
      const name = encodeURIComponent(period.panel_name);
      const record = await call("/get/" + name);
      const client = record?.client;
      if (client?.uuid !== period.uuid || client.email !== period.panel_name ||
          record.inboundIds?.length !== 1 || record.inboundIds[0] !== inboundId) {
        throw new Error("Panel profile does not match this account period");
      }
      if (client.totalGB === quota && (!enable || client.enable)) return;
      // The GET response serializes these WireGuard fields as strings. Our VLESS profile does not use them.
      const { allowedIPs, forwardedPorts, ...settings } = client;
      await call("/update/" + name, { ...settings, id: period.uuid, totalGB: quota, enable: enable || client.enable });
      const updated = (await call("/get/" + name))?.client;
      if (updated?.uuid !== period.uuid || updated.totalGB !== quota || updated.expiryTime !== client.expiryTime) {
        throw new Error("Panel did not apply the traffic quota");
      }
    },
    async stats(name) {
      const stats = await call("/traffic/" + encodeURIComponent(name));
      if (stats == null) return null;
      if (!Number.isSafeInteger(stats.up) || stats.up < 0 ||
          !Number.isSafeInteger(stats.down) || stats.down < 0 ||
          typeof stats.enable !== "boolean" || !Number.isSafeInteger(stats.up + stats.down)) {
        throw new Error("Unexpected traffic data");
      }
      return { used: stats.up + stats.down, enabled: stats.enable };
    },
  };
}

