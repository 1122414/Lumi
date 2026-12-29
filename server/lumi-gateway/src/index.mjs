import { createGatewayServer } from "./gateway.mjs";

function parsePositiveInt(raw, fallback) {
  if (!raw) return fallback;
  const parsed = Number.parseInt(raw, 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

const port = parsePositiveInt(process.env.PORT, 8787);
const server = createGatewayServer({
  primaryBaseUrl: process.env.PRIMARY_BASE_URL || "",
  primaryModel: process.env.PRIMARY_MODEL || "",
  primaryApiKey: process.env.PRIMARY_API_KEY || "",
  fallbackBaseUrl: process.env.FALLBACK_BASE_URL || "",
  fallbackModel: process.env.FALLBACK_MODEL || "",
  fallbackApiKey: process.env.FALLBACK_API_KEY || "",
  appToken: process.env.GATEWAY_APP_TOKEN || "",
  trustProxy: process.env.TRUST_PROXY === "true",
  primaryTimeoutMs: parsePositiveInt(process.env.PRIMARY_TIMEOUT_MS, 9_000),
  fallbackTimeoutMs: parsePositiveInt(process.env.FALLBACK_TIMEOUT_MS, 9_000),
  rateLimitMax: parsePositiveInt(process.env.RATE_LIMIT_MAX, 30),
  rateLimitWindowMs: parsePositiveInt(process.env.RATE_LIMIT_WINDOW_MS, 60_000),
});

const host = process.env.HOST || "0.0.0.0";
server.listen(port, host, () => {
  console.log(`[lumi-gateway] listening on ${host}:${port}`);
});

function shutdown(signal) {
  console.log(`[lumi-gateway] received ${signal}, shutting down gracefully`);
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(1), 5_000).unref();
}

process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));
