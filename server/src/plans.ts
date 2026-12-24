import type { Ctx } from "./context.ts";
import type { Queryable } from "./db.ts";

/** Play Store product ids. Each has a monthly and a yearly base plan. */
export const PRODUCTS = { spycheck_premium: "premium", spycheck_family: "family" } as const;
export type PlanName = "free" | (typeof PRODUCTS)[keyof typeof PRODUCTS];

export const LIMITS: Record<PlanName, { backups: number; sync: boolean; familySize: number }> = {
  free: { backups: 1, sync: false, familySize: 0 },
  premium: { backups: 30, sync: true, familySize: 0 },
  family: { backups: 30, sync: true, familySize: 6 },
};

export type Plan = {
  name: PlanName;
  viaFamily: boolean;
  productId: string | null;
  expiresAt: Date | null;
  autoRenewing: boolean;
  limits: (typeof LIMITS)[PlanName];
};

/** Cancelled subscriptions stay valid until they run out; grace period means payment is being retried. */
export const LIVE = "state in ('ACTIVE', 'CANCELED', 'IN_GRACE_PERIOD') and expires_at > now() and not replaced";

export async function planOf(ctx: Ctx, q: Queryable, userId: string): Promise<Plan> {
  const make = (name: PlanName, row?: Record<string, any>, viaFamily = false): Plan => ({
    name,
    viaFamily,
    productId: viaFamily ? null : (row?.product_id ?? null),
    expiresAt: row?.expires_at ?? null,
    autoRenewing: !viaFamily && (row?.auto_renewing ?? false),
    limits: LIMITS[name],
  });
  if (!ctx.cfg.requireSubscription) return make("family");

  const own = await q.query(
    `select product_id, expires_at, auto_renewing from subscriptions where user_id = $1 and ${LIVE}
     order by (product_id = 'spycheck_family') desc, expires_at desc limit 1`,
    [userId],
  );
  const mine = own.rows[0];
  if (mine) return make(PRODUCTS[mine.product_id as keyof typeof PRODUCTS], mine);

  // Everyone in a family gets premium through the owner's family plan.
  const shared = await q.query(
    `select s.expires_at from family_members me
       join family_members o on o.family_id = me.family_id and o.role = 'owner' and o.user_id <> me.user_id
       join subscriptions s on s.user_id = o.user_id
      where me.user_id = $1 and s.product_id = 'spycheck_family' and ${LIVE.replace("state", "s.state").replace("expires_at", "s.expires_at")}
      order by s.expires_at desc limit 1`,
    [userId],
  );
  return shared.rows[0] ? make("premium", shared.rows[0], true) : make("free");
}
