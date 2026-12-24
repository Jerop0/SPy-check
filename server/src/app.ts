import Fastify, { type FastifyInstance } from "fastify";
import { accountRoutes, authenticate, authRoutes } from "./account.ts";
import { billingRoutes } from "./billing.ts";
import { claimRoutes } from "./claims.ts";
import { ApiError, type Auth, type Ctx } from "./context.ts";
import { familyRoutes } from "./family.ts";
import { createRtdnVerifier, type PushVerifier } from "./google.ts";
import { notificationRoutes } from "./notify.ts";
import { pageRoutes } from "./pages.ts";
import { vaultRoutes } from "./vault.ts";
import { webhookRoutes } from "./webhooks.ts";

export function buildApp(ctx: Ctx, verifyRtdn: PushVerifier | null = createRtdnVerifier(ctx.cfg)): FastifyInstance {
  // Only a proxy on this machine or in the container network may state the caller's address.
  const app = Fastify({ trustProxy: "loopback, uniquelocal", bodyLimit: 256 * 1024 });

  app.setErrorHandler((e: unknown, _req, reply) => {
    if (e instanceof ApiError) return reply.status(e.status).send({ error: e.code, message: e.message });
    const status = (e as { statusCode?: number }).statusCode;
    if (status && status < 500) return reply.status(status).send({ error: "invalid", message: (e as Error).message });
    console.error(e);
    return reply.status(500).send({ error: "server", message: "Something went wrong on our side. Please try again." });
  });
  app.setNotFoundHandler((_req, reply) => reply.status(404).send({ error: "not_found", message: "There is nothing here." }));

  app.addHook("onRequest", async (req) => {
    if (!ctx.limiter.take(`ip:${req.ip}`, 600, 60)) throw new ApiError(429, "slow_down", "Too many requests. Please wait a minute.");
  });
  app.addHook("onSend", async (_req, reply) => {
    reply.header("x-content-type-options", "nosniff").header("referrer-policy", "no-referrer").header("cache-control", "no-store");
  });

  app.get("/health", async () => {
    await ctx.db.query("select 1");
    return { ok: true };
  });

  app.register(async (a) => authRoutes(a, ctx), { prefix: "/v1" });
  app.register(
    async (a) => {
      a.decorateRequest("auth", null as unknown as Auth);
      a.addHook("onRequest", async (req) => {
        req.auth = await authenticate(ctx, req.headers.authorization);
      });
      accountRoutes(a, ctx);
      vaultRoutes(a, ctx);
      familyRoutes(a, ctx);
      claimRoutes(a, ctx);
      notificationRoutes(a, ctx);
      billingRoutes(a, ctx);
    },
    { prefix: "/v1" },
  );
  app.register(async (a) => webhookRoutes(a, ctx, verifyRtdn), { prefix: "/webhooks" });
  app.register(async (a) => pageRoutes(a, ctx));
  return app;
}
