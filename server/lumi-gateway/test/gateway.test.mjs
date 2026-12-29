import test from "node:test";
import assert from "node:assert/strict";
import { createGatewayServer, RateLimiter, resolveCompletionsUrl } from "../src/gateway.mjs";

async function startServer(config) {
  const server = createGatewayServer({ log: () => {}, ...config });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  return {
    baseUrl: `http://127.0.0.1:${port}`,
    close: () => new Promise((resolve) => server.close(resolve)),
  };
}

test("resolveCompletionsUrl normalizes root and /v1 paths", () => {
  assert.equal(resolveCompletionsUrl("https://api.example.com"), "https://api.example.com/v1/chat/completions");
  assert.equal(resolveCompletionsUrl("https://api.example.com/v1/"), "https://api.example.com/v1/chat/completions");
  assert.equal(
    resolveCompletionsUrl("https://api.example.com/v1/chat/completions"),
    "https://api.example.com/v1/chat/completions",
  );
  assert.equal(resolveCompletionsUrl("ftp://bad.example.com"), null);
});

test("healthz reports gateway configuration", async () => {
  const srv = await startServer({
    primaryBaseUrl: "https://primary.example/v1",
    primaryModel: "vlm-primary",
    primaryApiKey: "sk-primary-secret",
    fallbackBaseUrl: "https://fallback.example/v1",
    fallbackModel: "vlm-fallback",
    fallbackApiKey: "sk-fallback-secret",
  });
  try {
    const res = await fetch(`${srv.baseUrl}/healthz`);
    assert.equal(res.status, 200);
    const json = await res.json();
    assert.equal(json.status, "ok");
    assert.equal(json.primaryConfigured, true);
    assert.equal(json.fallbackConfigured, true);
  } finally {
    await srv.close();
  }
});

test("forwards sanitized chat completion with server-injected API key, model name, and safe defaults", async () => {
  const seen = [];
  const srv = await startServer({
    primaryBaseUrl: "https://primary.example/v1",
    primaryModel: "deepseek-v4-flash",
    primaryApiKey: "sk-server-only-key",
    fetchImpl: async (url, init) => {
      seen.push({ url, headers: init.headers, body: JSON.parse(init.body) });
      return new Response(JSON.stringify({ choices: [{ message: { content: "{\"ok\":true}" } }] }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    },
  });
  try {
    const res = await fetch(`${srv.baseUrl}/v1/chat/completions`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Lumi-Client": "android/0.5.0",
      },
      body: JSON.stringify({
        model: "lumi-director",
        stream: true,
        max_tokens: 99999,
        n: 10,
        messages: [{ role: "user", content: "hello" }],
      }),
    });
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("x-lumi-upstream"), "primary");
    assert.equal(seen.length, 1);
    assert.equal(seen[0].url, "https://primary.example/v1/chat/completions");
    assert.equal(seen[0].headers.Authorization, "Bearer sk-server-only-key");
    assert.equal(seen[0].body.model, "deepseek-v4-flash");
    assert.equal(seen[0].body.stream, false);
    assert.equal(seen[0].body.max_tokens, 1536);
    assert.equal(seen[0].body.n, undefined);
    assert.equal(seen[0].body.reasoning_effort, "none");
  } finally {
    await srv.close();
  }
});

test("fails over automatically to fallback model when primary returns 503", async () => {
  const calls = [];
  const srv = await startServer({
    primaryBaseUrl: "https://primary.example/v1",
    primaryModel: "vlm-primary",
    primaryApiKey: "sk-primary",
    fallbackBaseUrl: "https://fallback.example/v1",
    fallbackModel: "vlm-fallback",
    fallbackApiKey: "sk-fallback",
    fetchImpl: async (url, init) => {
      calls.push({ url, model: JSON.parse(init.body).model });
      if (url.includes("primary")) {
        return new Response("{\"error\":\"overloaded\"}", { status: 503 });
      }
      return new Response(JSON.stringify({ choices: [{ message: { content: "fallback-ok" } }] }), { status: 200 });
    },
  });
  try {
    const res = await fetch(`${srv.baseUrl}/v1/chat/completions`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ model: "lumi-director", messages: [{ role: "user", content: "hi" }] }),
    });
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("x-lumi-upstream"), "fallback");
    assert.equal(calls.length, 2);
    assert.equal(calls[1].model, "vlm-fallback");
  } finally {
    await srv.close();
  }
});

test("enforces rate limiting by socket IP (ignoring spoofed X-Lumi-Device) and optional client app token", async () => {
  const srv = await startServer({
    primaryBaseUrl: "https://primary.example/v1",
    primaryModel: "vlm-primary",
    primaryApiKey: "sk-primary",
    appToken: "lumi-beta-token",
    rateLimitMax: 2,
    rateLimitWindowMs: 60_000,
    fetchImpl: async () => new Response(JSON.stringify({ choices: [] }), { status: 200 }),
  });
  try {
    const unauth = await fetch(`${srv.baseUrl}/v1/chat/completions`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ messages: [] }),
    });
    assert.equal(unauth.status, 401);

    const makeHeaders = (deviceId) => ({
      "Content-Type": "application/json",
      Authorization: "Bearer lumi-beta-token",
      "X-Lumi-Device": deviceId,
    });
    const r1 = await fetch(`${srv.baseUrl}/v1/chat/completions`, { method: "POST", headers: makeHeaders("dev-1"), body: JSON.stringify({ messages: [] }) });
    const r2 = await fetch(`${srv.baseUrl}/v1/chat/completions`, { method: "POST", headers: makeHeaders("dev-2"), body: JSON.stringify({ messages: [] }) });
    const r3 = await fetch(`${srv.baseUrl}/v1/chat/completions`, { method: "POST", headers: makeHeaders("dev-3"), body: JSON.stringify({ messages: [] }) });
    assert.equal(r1.status, 200);
    assert.equal(r2.status, 200);
    assert.equal(r3.status, 429);
    assert.ok(Number(r3.headers.get("retry-after")) >= 1);
  } finally {
    await srv.close();
  }
});

test("rejects oversized upstream response with 502 instead of unbounded buffering", async () => {
  const srv = await startServer({
    primaryBaseUrl: "https://primary.example/v1",
    primaryModel: "vlm-primary",
    primaryApiKey: "sk-primary",
    maxUpstreamBytes: 256,
    fetchImpl: async () => new Response("x".repeat(1024), { status: 200 }),
  });
  try {
    const res = await fetch(`${srv.baseUrl}/v1/chat/completions`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ messages: [{ role: "user", content: "hi" }] }),
    });
    assert.equal(res.status, 502);
  } finally {
    await srv.close();
  }
});

test("RateLimiter bounds bucket map size under unique-key flood", () => {
  const limiter = new RateLimiter({ maxRequests: 5, windowMs: 60_000, maxBuckets: 64, now: () => 1_000 });
  for (let i = 0; i < 300; i++) {
    limiter.check(`ip-${i}`);
  }
  assert.ok(limiter.buckets.size <= 64);
});

test("public listeners require auth and TLS for both remote upstreams", () => {
  for (const args of [[0], [0, "0.0.0.0"], [{ port: 0, host: "::" }]]) {
    assert.throws(() => createGatewayServer({ appToken: " " }).listen(...args), /GATEWAY_APP_TOKEN/);
  }
  for (const setting of ["primaryBaseUrl", "fallbackBaseUrl"]) {
    for (const remote of ["127.example.org", "localhost.example.org", "192.0.2.1"]) {
      const server = createGatewayServer({ appToken: "test", [setting]: `http://${remote}/v1` });
      assert.throws(() => server.listen(0, "0.0.0.0"), /HTTPS/);
    }
  }
});

test("loopback development accepts local HTTP without a token", async () => {
  const srv = await startServer({ primaryBaseUrl: "http://127.0.0.1:9000" });
  await srv.close();
});
