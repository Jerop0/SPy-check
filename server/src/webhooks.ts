import type { FastifyInstance } from "fastify";
import { z } from "zod";
import { refreshPurchase } from "./billing.ts";
import { applyCheck } from "./claims.ts";
import { ApiError, type Ctx, parse } from "./context.ts";
import { GoogleError, type PushVerifier } from "./google.ts";

export function webhookRoutes(app: FastifyInstance, ctx: Ctx, verifyRtdn: PushVerifier | null) {
  // Signatures cover the exact bytes, so bodies are kept raw here.
  app.removeAllContentTypeParsers();
  app.addContentTypeParser("*", { parseAs: "buffer" }, (_req, body, done) => done(null, body));

  const json = (body: unknown) => {
    try {
      return JSON.parse((body as Buffer).toString("utf8"));
    } catch {
      throw new ApiError(400, "invalid", "The body is not JSON.");
    }
  };
  /** Runs the work once per event. If it fails, the event is forgotten so that the retry can work. */
  const once = async (id: string, work: () => Promise<void>) => {
    const first = await ctx.db.query("insert into webhook_events (id) values ($1) on conflict do nothing", [id]);
    if (!first.rowCount) return;
    try {
      await work();
    } catch (e) {
      await ctx.db.query("delete from webhook_events where id = $1", [id]);
      throw e;
    }
  };

  app.post("/didit", async (req) => {
    if (!ctx.didit) throw new ApiError(503, "not_configured", "Didit is not set up.");
    const head = (n: string) => (typeof req.headers[n] === "string" ? (req.headers[n] as string) : undefined);
    if (!ctx.didit.verifyWebhook(req.body as Buffer, head("x-signature"), head("x-timestamp"))) throw new ApiError(401, "bad_signature", "Wrong signature.");
    const e = parse(z.object({ event_id: z.string().min(1).max(200), webhook_type: z.string(), session_id: z.string().max(200).nullish() }), json(req.body));
    const session = e.session_id;
    if (e.webhook_type !== "status.updated" || !session) return {};
    const known = await ctx.db.query("select 1 from identity_checks where session_id = $1", [session]);
    if (!known.rowCount) return {};
    // Events can arrive out of order, so the current status is read from the API instead of the event.
    await once(`didit:${e.event_id}`, async () => applyCheck(ctx, session, await ctx.didit!.status(session)));
    return {};
  });

  app.post("/google-play", async (req) => {
    if (!verifyRtdn || !ctx.google) throw new ApiError(503, "not_configured", "Google Play notifications are not set up.");
    try {
      await verifyRtdn(req.headers.authorization);
    } catch {
      throw new ApiError(401, "bad_signature", "Wrong sender.");
    }
    const { message } = parse(z.object({ message: z.object({ messageId: z.string().max(200), data: z.string() }) }), json(req.body));
    const n = json(Buffer.from(message.data, "base64"));
    const token = n.subscriptionNotification?.purchaseToken ?? n.voidedPurchaseNotification?.purchaseToken;
    if (n.packageName !== ctx.cfg.androidPackage || typeof token !== "string") return {};
    await once(`play:${message.messageId}`, async () => {
      try {
        await refreshPurchase(ctx, token);
      } catch (e) {
        // Google forgets old purchases; retrying those would never succeed.
        if (!(e instanceof GoogleError && [404, 410].includes(e.status))) throw e;
      }
    });
    return {};
  });
}
