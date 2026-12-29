import crypto from "node:crypto";
import http from "node:http";
import { isIPv4 } from "node:net";

const MAX_MESSAGES = 16;
const MAX_TOKENS_CAP = 1536;
const MAX_UPSTREAM_BYTES = 131_072; // 128 KB (aligned above Android's 64 KB cap)
const ALLOWED_REASONING_EFFORTS = new Set(["none", "minimal", "low"]);
const DEEPSEEK_REASONING_MODELS = new Set([
  "deepseek-flash",
  "deepseek-v4.1-flash",
  "deepseek-v4-flash",
  "deepseek-v4-flash-vision-exp",
  "deepseek-v4-pro",
]);

/**
 * Normalizes an OpenAI-compatible base URL into its /chat/completions endpoint.
 */
export function resolveCompletionsUrl(baseUrl) {
  if (!baseUrl || typeof baseUrl !== "string") return null;
  const trimmed = baseUrl.trim().replace(/\/+$/, "");
  if (!trimmed) return null;
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    return null;
  }
  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") return null;
  if (trimmed.endsWith("/chat/completions")) return trimmed;
  if (parsed.pathname === "" || parsed.pathname === "/") {
    return `${trimmed}/v1/chat/completions`;
  }
  return `${trimmed}/chat/completions`;
}

function timingSafeTokenMatch(provided, expected) {
  if (typeof provided !== "string" || typeof expected !== "string" || !expected) return false;
  const a = crypto.createHash("sha256").update(provided, "utf8").digest();
  const b = crypto.createHash("sha256").update(expected, "utf8").digest();
  return crypto.timingSafeEqual(a, b);
}

function modelNeedsReasoningDisable(model) {
  if (typeof model !== "string") return false;
  const shortName = model.split("/").pop().toLowerCase();
  return DEEPSEEK_REASONING_MODELS.has(shortName);
}

/**
 * Bounded fixed-window rate limiter with O(1) LRU eviction to prevent OOM / O(N^2) CPU DoS.
 */
export class RateLimiter {
  constructor({ maxRequests = 30, windowMs = 60_000, maxBuckets = 4096, now = () => Date.now() } = {}) {
    this.maxRequests = Math.max(1, Number.isFinite(maxRequests) ? Math.floor(maxRequests) : 30);
    this.windowMs = Math.max(1000, Number.isFinite(windowMs) ? Math.floor(windowMs) : 60_000);
    this.maxBuckets = Math.max(64, Number.isFinite(maxBuckets) ? Math.floor(maxBuckets) : 4096);
    this.now = now;
    this.buckets = new Map();
    this.lastPruneMs = 0;
  }

  check(key) {
    const t = this.now();
    const existing = this.buckets.get(key);
    if (!existing || t - existing.windowStart >= this.windowMs) {
      if (existing) this.buckets.delete(key);
      if (this.buckets.size >= this.maxBuckets) {
        if (t - this.lastPruneMs >= Math.min(this.windowMs, 10_000)) {
          this.prune(t);
          this.lastPruneMs = t;
        }
        // Evict oldest entry (Map preserves insertion order) if still at capacity.
        while (this.buckets.size >= this.maxBuckets) {
          const oldestKey = this.buckets.keys().next().value;
          if (oldestKey === undefined) break;
          this.buckets.delete(oldestKey);
        }
      }
      this.buckets.set(key, { count: 1, windowStart: t });
      return { allowed: true, remaining: this.maxRequests - 1, retryAfterSec: 0 };
    }
    if (existing.count >= this.maxRequests) {
      const retryAfterSec = Math.max(1, Math.ceil((this.windowMs - (t - existing.windowStart)) / 1000));
      return { allowed: false, remaining: 0, retryAfterSec };
    }
    existing.count += 1;
    // Refresh recency for LRU ordering.
    this.buckets.delete(key);
    this.buckets.set(key, existing);
    return { allowed: true, remaining: this.maxRequests - existing.count, retryAfterSec: 0 };
  }

  prune(t) {
    for (const [key, bucket] of this.buckets.entries()) {
      if (t - bucket.windowStart >= this.windowMs) {
        this.buckets.delete(key);
      }
    }
  }
}

function sendJson(res, statusCode, body, extraHeaders = {}) {
  if (res.writableEnded || res.destroyed) return;
  const data = Buffer.from(JSON.stringify(body), "utf8");
  res.writeHead(statusCode, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": String(data.length),
    "Cache-Control": "no-store",
    ...extraHeaders,
  });
  res.end(data);
}

async function readBody(req, maxBytes) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) {
      const err = new Error("Payload too large");
      err.code = "PAYLOAD_TOO_LARGE";
      throw err;
    }
    chunks.push(chunk);
  }
  return Buffer.concat(chunks).toString("utf8");
}

async function readBoundedResponseText(response, maxBytes = MAX_UPSTREAM_BYTES) {
  if (!response.body || typeof response.body.getReader !== "function") {
    const text = await response.text();
    if (Buffer.byteLength(text, "utf8") > maxBytes) {
      const err = new Error("Upstream response too large");
      err.code = "UPSTREAM_TOO_LARGE";
      throw err;
    }
    return text;
  }
  const reader = response.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel().catch(() => {});
        const err = new Error("Upstream response too large");
        err.code = "UPSTREAM_TOO_LARGE";
        throw err;
      }
      chunks.push(Buffer.from(value));
    }
  } finally {
    reader.releaseLock();
  }
  return Buffer.concat(chunks).toString("utf8");
}

function buildSanitizedUpstreamPayload(payload, model) {
  const outgoing = {
    model,
    messages: payload.messages,
    stream: false,
  };
  if (typeof payload.max_tokens === "number" && Number.isFinite(payload.max_tokens)) {
    outgoing.max_tokens = Math.max(1, Math.min(MAX_TOKENS_CAP, Math.floor(payload.max_tokens)));
  }
  if (typeof payload.temperature === "number" && Number.isFinite(payload.temperature)) {
    outgoing.temperature = Math.max(0, Math.min(2, payload.temperature));
  }
  if (typeof payload.reasoning_effort === "string" && ALLOWED_REASONING_EFFORTS.has(payload.reasoning_effort)) {
    outgoing.reasoning_effort = payload.reasoning_effort;
  } else if (modelNeedsReasoningDisable(model)) {
    outgoing.reasoning_effort = "none";
    if (outgoing.max_tokens === undefined) {
      outgoing.max_tokens = 440;
    }
  }
  return outgoing;
}

function shouldFailoverStatus(status) {
  return status === 408 || status === 429 || (status >= 500 && status <= 599);
}

async function callUpstream({ endpoint, apiKey, model, payload, timeoutMs, fetchImpl, clientSignal, maxUpstreamBytes }) {
  const controller = new AbortController();
  const onClientAbort = () => controller.abort(new Error("Client disconnected"));
  if (clientSignal) {
    if (clientSignal.aborted) {
      controller.abort(new Error("Client disconnected"));
    } else {
      clientSignal.addEventListener("abort", onClientAbort, { once: true });
    }
  }
  const timer = setTimeout(() => controller.abort(new Error("Upstream timeout")), timeoutMs);
  const outgoing = buildSanitizedUpstreamPayload(payload, model);
  try {
    const response = await fetchImpl(endpoint, {
      method: "POST",
      redirect: "error",
      headers: {
        "Content-Type": "application/json; charset=utf-8",
        Authorization: `Bearer ${apiKey}`,
      },
      body: JSON.stringify(outgoing),
      signal: controller.signal,
    });
    const text = await readBoundedResponseText(response, maxUpstreamBytes);
    return { ok: response.ok, status: response.status, text };
  } finally {
    clearTimeout(timer);
    if (clientSignal) clientSignal.removeEventListener("abort", onClientAbort);
  }
}

export function createGatewayHandler(config) {
  const {
    primaryBaseUrl,
    primaryModel,
    primaryApiKey,
    fallbackBaseUrl = "",
    fallbackModel = "",
    fallbackApiKey = "",
    appToken = "",
    trustProxy = false,
    primaryTimeoutMs = 9_000,
    fallbackTimeoutMs = 9_000,
    maxBodyBytes = 4 * 1024 * 1024,
    maxUpstreamBytes = MAX_UPSTREAM_BYTES,
    rateLimitMax = 30,
    rateLimitWindowMs = 60_000,
    fetchImpl = globalThis.fetch,
    log = (entry) => console.log(JSON.stringify(entry)),
    now = () => Date.now(),
  } = config;

  const safePrimaryTimeoutMs = Number.isFinite(primaryTimeoutMs) && primaryTimeoutMs > 0 ? primaryTimeoutMs : 9_000;
  const safeFallbackTimeoutMs = Number.isFinite(fallbackTimeoutMs) && fallbackTimeoutMs > 0 ? fallbackTimeoutMs : 9_000;
  const primaryEndpoint = resolveCompletionsUrl(primaryBaseUrl);
  const fallbackEndpoint = resolveCompletionsUrl(fallbackBaseUrl);
  const hasPrimary = Boolean(primaryEndpoint && primaryModel && primaryApiKey);
  const hasFallback = Boolean(fallbackEndpoint && fallbackModel && fallbackApiKey);
  const startedAtMs = now();
  const limiter = new RateLimiter({ maxRequests: rateLimitMax, windowMs: rateLimitWindowMs, now });

  return async function handleRequest(req, res) {
    const clientAbort = new AbortController();
    const onResClose = () => {
      if (!res.writableEnded) clientAbort.abort();
    };
    res.on("close", onResClose);

    try {
      const reqStartMs = now();
      const urlPath = (req.url || "/").split("?")[0];
      const clientVersion = String(req.headers["x-lumi-client"] || "unknown").slice(0, 64);

      if (req.method === "GET" && urlPath === "/healthz") {
        return sendJson(res, 200, {
          status: "ok",
          primaryConfigured: hasPrimary,
          fallbackConfigured: hasFallback,
          authEnabled: Boolean(appToken),
          uptimeSec: Math.max(0, Math.floor((now() - startedAtMs) / 1000)),
        });
      }

      if (req.method !== "POST" || (urlPath !== "/v1/chat/completions" && urlPath !== "/chat/completions")) {
        return sendJson(res, 404, { error: { message: "Route not found" } });
      }

      if (appToken) {
        const auth = String(req.headers.authorization || "");
        const provided = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
        if (!timingSafeTokenMatch(provided, appToken)) {
          return sendJson(res, 401, { error: { message: "Unauthorized client token" } });
        }
      }

      const forwardedIp = trustProxy
        ? req.headers["x-forwarded-for"]?.toString().split(",")[0].trim()
        : "";
      const clientKey = String(forwardedIp || req.socket?.remoteAddress || "anon").slice(0, 128);
      const rate = limiter.check(clientKey);
      if (!rate.allowed) {
        return sendJson(
          res,
          429,
          { error: { message: "Rate limit exceeded. Please retry shortly." } },
          { "Retry-After": String(rate.retryAfterSec) },
        );
      }

      if (!hasPrimary) {
        return sendJson(res, 503, { error: { message: "Gateway upstream not configured" } });
      }

      let rawBody;
      try {
        rawBody = await readBody(req, maxBodyBytes);
      } catch (err) {
        if (err?.code === "PAYLOAD_TOO_LARGE") {
          sendJson(
            res,
            413,
            { error: { message: "Request body exceeds maximum allowed size" } },
            { Connection: "close" },
          );
          req.resume();
          return;
        }
        return sendJson(res, 400, { error: { message: "Unable to read request body" } });
      }

      let payload;
      try {
        payload = JSON.parse(rawBody);
        if (!payload || typeof payload !== "object" || !Array.isArray(payload.messages)) {
          return sendJson(res, 400, { error: { message: "Invalid chat completion request: messages[] required" } });
        }
        if (payload.messages.length > MAX_MESSAGES) {
          return sendJson(res, 400, { error: { message: `Too many messages (max ${MAX_MESSAGES})` } });
        }
      } catch {
        return sendJson(res, 400, { error: { message: "Malformed JSON body" } });
      }

      let finalResponse = null;
      let usedUpstream = "primary";
      let didFailover = false;

      try {
        const primaryRes = await callUpstream({
          endpoint: primaryEndpoint,
          apiKey: primaryApiKey,
          model: primaryModel,
          payload,
          timeoutMs: safePrimaryTimeoutMs,
          fetchImpl,
          clientSignal: clientAbort.signal,
          maxUpstreamBytes,
        });
        if (primaryRes.ok || !hasFallback || !shouldFailoverStatus(primaryRes.status)) {
          finalResponse = primaryRes;
        } else {
          didFailover = true;
        }
      } catch (err) {
        if (clientAbort.signal.aborted) return;
        if (err?.code === "UPSTREAM_TOO_LARGE") {
          return sendJson(res, 502, { error: { message: "Upstream response exceeded size limit" } });
        }
        if (!hasFallback) {
          log({
            ts: new Date(now()).toISOString(),
            client: clientVersion,
            upstream: "primary",
            failover: false,
            status: 504,
            latencyMs: now() - reqStartMs,
          });
          return sendJson(res, 504, { error: { message: "Primary vision model timed out" } });
        }
        didFailover = true;
      }

      if (!finalResponse && hasFallback) {
        if (clientAbort.signal.aborted) return;
        usedUpstream = "fallback";
        try {
          finalResponse = await callUpstream({
            endpoint: fallbackEndpoint,
            apiKey: fallbackApiKey,
            model: fallbackModel,
            payload,
            timeoutMs: safeFallbackTimeoutMs,
            fetchImpl,
            clientSignal: clientAbort.signal,
            maxUpstreamBytes,
          });
        } catch (err) {
          if (clientAbort.signal.aborted) return;
          if (err?.code === "UPSTREAM_TOO_LARGE") {
            return sendJson(res, 502, { error: { message: "Fallback upstream response exceeded size limit" } });
          }
          log({
            ts: new Date(now()).toISOString(),
            client: clientVersion,
            upstream: "fallback",
            failover: true,
            status: 504,
            latencyMs: now() - reqStartMs,
          });
          return sendJson(res, 504, { error: { message: "Both primary and fallback vision models timed out" } });
        }
      }

      if (res.writableEnded || res.destroyed || !finalResponse) return;

      log({
        ts: new Date(now()).toISOString(),
        client: clientVersion,
        upstream: usedUpstream,
        failover: didFailover,
        status: finalResponse.status,
        latencyMs: now() - reqStartMs,
      });

      const bodyBuf = Buffer.from(finalResponse.text, "utf8");
      res.writeHead(finalResponse.status, {
        "Content-Type": "application/json; charset=utf-8",
        "Content-Length": String(bodyBuf.length),
        "Cache-Control": "no-store",
        "X-Lumi-Upstream": usedUpstream,
      });
      res.end(bodyBuf);
    } catch (err) {
      log({
        ts: new Date(now()).toISOString(),
        error: err?.message || "Internal gateway error",
        status: 500,
      });
      if (!res.headersSent && !res.writableEnded && !res.destroyed) {
        sendJson(res, 500, { error: { message: "Internal gateway error" } });
      }
    } finally {
      res.off("close", onResClose);
    }
  };
}

function isLoopback(host) {
  const name = (host ?? "").toLowerCase();
  return name === "localhost" || name === "::1" || name === "[::1]" ||
    (isIPv4(name) && name.startsWith("127."));
}

function validateListener(config, host) {
  if (isLoopback(host)) return;
  if (!config.appToken?.trim()) {
    throw new Error("Non-loopback listeners require GATEWAY_APP_TOKEN. For local development set HOST=127.0.0.1.");
  }
  for (const [setting, url] of [["PRIMARY_BASE_URL", config.primaryBaseUrl], ["FALLBACK_BASE_URL", config.fallbackBaseUrl]]) {
    if (!url) continue;
    const endpoint = resolveCompletionsUrl(url);
    if (!endpoint) throw new Error(`${setting} must be a valid HTTP(S) URL.`);
    const upstream = new URL(endpoint);
    if (upstream.protocol === "http:" && !isLoopback(upstream.hostname)) {
      throw new Error(`${setting} must use HTTPS for a non-loopback upstream.`);
    }
  }
}

export function createGatewayServer(settings) {
  const config = { ...settings };
  // Validate the actual bind address, including listen(port) which binds all interfaces.
  class GatewayServer extends http.Server {
    listen(...args) {
      const host = typeof args[0] === "object" ? args[0]?.host :
        (typeof args[1] === "string" ? args[1] : undefined);
      validateListener(config, host);
      return super.listen(...args);
    }
  }
  const server = new GatewayServer(createGatewayHandler(config));
  server.headersTimeout = 10_000;
  server.requestTimeout = 25_000;
  return server;
}
