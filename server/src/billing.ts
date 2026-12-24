import type { FastifyInstance } from "fastify";
import { z } from "zod";
import { ApiError, type Ctx, limit, notConfigured, parse } from "./context.ts";
import { GoogleError } from "./google.ts";
import { notify } from "./notify.ts";
import { planOf, PRODUCTS } from "./plans.ts";

/**
 * Reads a purchase from Google and stores what it says. Google is always the source of truth;
 * nothing the phone or a webhook claims about a purchase is trusted. Returns the owner's id.
 */
export async function refreshPurchase(ctx: Ctx, token: string): Promise<string | null> {
  const google = ctx.google!;
  const s = await google.getSubscription(token);
  if (!(s.productId in PRODUCTS)) return null;
  // The app puts the account id on each purchase, so a purchase cannot be moved to another account.
  if (!s.accountId || !z.uuid().safeParse(s.accountId).success) return null;
  const userId = s.accountId;
  const stored = await ctx.db.tx(async (q) => {
    const user = await q.query("select 1 from users where id = $1 for update", [userId]);
    if (!user.rowCount) return false;
    const old = (await q.query("select state from subscriptions where purchase_token = $1", [token])).rows[0];
    await q.query(
      `insert into subscriptions (purchase_token, user_id, product_id, state, auto_renewing, expires_at) values ($1, $2, $3, $4, $5, $6)
       on conflict (purchase_token) do update set product_id = excluded.product_id, state = excluded.state,
         auto_renewing = excluded.auto_renewing, expires_at = excluded.expires_at, updated_at = now()`,
      [token, userId, s.productId, s.state, s.autoRenewing, s.expiresAt],
    );
    if (s.linkedToken) await q.query("update subscriptions set replaced = true where purchase_token = $1 and user_id = $2", [s.linkedToken, userId]);
    if (old && old.state !== s.state) {
      if (s.state === "IN_GRACE_PERIOD" || s.state === "ON_HOLD") await notify(q, userId, { type: "billing", title: "There is a problem with your payment", body: "Update your payment method in the Play Store to keep your plan.", email: true });
      if (s.state === "EXPIRED") await notify(q, userId, { type: "billing", title: "Your plan has ended", body: "Your phone checks keep working. Synchronization and extra backups are paused." });
    }
    return true;
  });
  if (!stored) return null;
  if (!s.acknowledged && s.state === "ACTIVE") await google.acknowledge(s.productId, token);
  return userId;
}

export function billingRoutes(app: FastifyInstance, ctx: Ctx) {
  app.post("/billing/google", async (req) => {
    const { purchaseToken } = parse(z.object({ purchaseToken: z.string().min(10).max(2000) }), req.body);
    if (!ctx.google) throw notConfigured("Google Play billing");
    limit(ctx, `billing:${req.auth.userId}`, 30, 600);
    let owner: string | null;
    try {
      owner = await refreshPurchase(ctx, purchaseToken);
    } catch (e) {
      if (e instanceof GoogleError && [400, 404, 410].includes(e.status)) throw new ApiError(400, "bad_purchase", "Google Play does not know this purchase.");
      console.error((e as Error).message);
      throw new ApiError(502, "provider_down", "Google Play does not answer. Your purchase is safe; we will try again.");
    }
    if (owner !== req.auth.userId) throw new ApiError(403, "other_account", "This purchase belongs to a different SpyCheck account.");
    return { plan: await planOf(ctx, ctx.db, req.auth.userId) };
  });
}

/** Catches up on subscriptions whose end date passed without a message from Google. */
export async function refreshLapsed(ctx: Ctx) {
  if (!ctx.google) return;
  const { rows } = await ctx.db.query(
    `select purchase_token from subscriptions where state in ('ACTIVE', 'CANCELED', 'IN_GRACE_PERIOD', 'ON_HOLD', 'PAUSED', 'PENDING') and not replaced
        and expires_at < now() and expires_at > now() - interval '70 days' and updated_at < now() - interval '6 hours' limit 100`,
  );
  for (const r of rows) {
    try {
      await refreshPurchase(ctx, r.purchase_token);
    } catch (e) {
      console.error("subscription refresh failed:", (e as Error).message);
      await ctx.db.query("update subscriptions set updated_at = now() where purchase_token = $1", [r.purchase_token]);
    }
  }
}
