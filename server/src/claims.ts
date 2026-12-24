import type { FastifyInstance } from "fastify";
import { randomBytes } from "node:crypto";
import { z } from "zod";
import { ApiError, type Ctx, limit, notConfigured, parse, uuidParam } from "./context.ts";
import { isUniqueViolation, type Queryable } from "./db.ts";
import { eraseDocuments } from "./erase.ts";
import { membership } from "./family.ts";
import { notify } from "./notify.ts";

/**
 * Ownership claims. When a family's owner cannot be reached any more, a helper can ask to take
 * over: they prove who they are with Didit, then the owner has some days to object.
 *
 *   identity --(Didit approves)--> waiting --(no objection in time)--> approved
 *       \--(Didit declines)--> rejected <--(owner objects)--/
 */
export function claimRoutes(app: FastifyInstance, ctx: Ctx) {
  const didit = () => {
    if (!ctx.didit) throw notConfigured("Identity checks");
    return ctx.didit;
  };
  const callback = `${ctx.cfg.publicUrl}/verified`;

  const startCheck = async (claimId: string, userId: string) => {
    let s;
    try {
      s = await didit().createSession(claimId, callback);
    } catch (e) {
      console.error((e as Error).message);
      throw new ApiError(502, "provider_down", "The identity service does not answer. Please try again later.");
    }
    await ctx.db.query(
      `insert into identity_checks (session_id, claim_id, user_id, status) values ($1, $2, $3, $4)
       on conflict (session_id) do update set updated_at = now()`,
      [s.id, claimId, userId, s.status],
    );
    return s.url;
  };

  /** A one-time value that ties a Play Integrity answer to this request. */
  app.post("/integrity/nonce", async (req) => {
    const nonce = randomBytes(24).toString("base64url");
    await ctx.db.query("update sessions set integrity_nonce = $2 where id = $1", [req.auth.sessionId, nonce]);
    return { nonce };
  });

  const checkIntegrity = async (sessionId: string, token: string | undefined) => {
    if (!ctx.cfg.requireIntegrity) return;
    if (!ctx.google) throw notConfigured("Play Integrity");
    const refused = new ApiError(403, "integrity", "Claims only work from the original app on a phone that passes Google's integrity check.");
    const row = (
      await ctx.db.query(
        `update sessions s set integrity_nonce = null from (select id, integrity_nonce from sessions where id = $1 for update) old
          where s.id = old.id returning old.integrity_nonce as nonce`,
        [sessionId],
      )
    ).rows[0];
    if (!token || !row?.nonce) throw refused;
    const v = await ctx.google.decodeIntegrity(token);
    // Google may return the nonce with base64 padding.
    const ok =
      v.nonce.replace(/=+$/, "") === row.nonce && v.packageName === ctx.cfg.androidPackage && v.app === "PLAY_RECOGNIZED" && v.device.includes("MEETS_DEVICE_INTEGRITY");
    if (!ok) throw refused;
  };

  app.get("/claims", async (req) => {
    const m = await membership(ctx.db, req.auth.userId);
    const { rows } = await ctx.db.query(
      `select c.id, c.status, c.reason, c.created_at as "createdAt", c.objection_until as "objectionUntil", c.decided_at as "decidedAt",
              u.name as claimant, f.name as family, c.claimant_id = $1 as mine,
              (select i.status from identity_checks i where i.claim_id = c.id order by i.created_at desc limit 1) as identity
         from claims c join users u on u.id = c.claimant_id join families f on f.id = c.family_id
        where c.claimant_id = $1 or (c.family_id = $2 and $3) order by c.created_at desc limit 50`,
      [req.auth.userId, m?.family_id ?? null, m?.role === "owner"],
    );
    return { claims: rows };
  });

  app.post("/claims", async (req) => {
    const b = parse(z.object({ reason: z.string().trim().max(500).default(""), integrityToken: z.string().max(20_000).optional() }), req.body);
    didit();
    limit(ctx, `claim:${req.auth.userId}`, 5, 86_400);
    await checkIntegrity(req.auth.sessionId, b.integrityToken);
    const m = await membership(ctx.db, req.auth.userId);
    if (m?.role !== "helper") throw new ApiError(403, "not_helper", "Only a helper in the family can claim it.");
    let id: string;
    try {
      id = await ctx.db.tx(async (q) => {
        const c = (await q.query("insert into claims (family_id, claimant_id, reason) values ($1, $2, $3) returning id", [m.family_id, req.auth.userId, b.reason])).rows[0]!;
        await notifyOwner(q, m.family_id, {
          title: `${req.auth.name} wants to take over ${m.name}`,
          body: "They say you can no longer manage the family. If you still do, open SpyCheck and choose Object.",
        });
        return c.id as string;
      });
    } catch (e) {
      throw isUniqueViolation(e) ? new ApiError(409, "claim_open", "There is already an open claim for this family.") : e;
    }
    return { id, url: await startCheck(id, req.auth.userId) };
  });

  const open = async (userId: string, claimId: string) => {
    const c = (await ctx.db.query("select * from claims where id = $1", [claimId])).rows[0];
    if (!c || c.claimant_id !== userId) throw new ApiError(404, "not_found", "This claim does not exist.");
    return c;
  };

  /** Starts or continues the identity check. */
  app.post("/claims/:id/verify", async (req) => {
    const c = await open(req.auth.userId, uuidParam(req));
    if (c.status !== "identity") throw new ApiError(409, "claim_state", "The identity check for this claim is finished.");
    limit(ctx, `verify:${req.auth.userId}`, 10, 86_400);
    return { url: await startCheck(c.id, req.auth.userId) };
  });

  /** Asks Didit for the result now, for when the webhook is late. */
  app.post("/claims/:id/refresh", async (req) => {
    const c = await open(req.auth.userId, uuidParam(req));
    limit(ctx, `refresh:${req.auth.userId}`, 60, 600);
    const s = (await ctx.db.query("select session_id from identity_checks where claim_id = $1 order by created_at desc limit 1", [c.id])).rows[0];
    if (s && c.status === "identity") await applyCheck(ctx, s.session_id, await didit().status(s.session_id));
    return {};
  });

  app.post("/claims/:id/cancel", async (req) => {
    const c = await open(req.auth.userId, uuidParam(req));
    await close(ctx, c.id, "cancelled");
    return {};
  });

  app.post("/claims/:id/object", async (req) => {
    const m = await membership(ctx.db, req.auth.userId);
    const c = (await ctx.db.query("select * from claims where id = $1", [uuidParam(req)])).rows[0];
    if (!c || m?.role !== "owner" || c.family_id !== m.family_id) throw new ApiError(404, "not_found", "This claim does not exist.");
    if (!(await close(ctx, c.id, "rejected"))) throw new ApiError(409, "claim_state", "This claim is already decided.");
    await notify(ctx.db, c.claimant_id, { type: "claim", title: "Your claim was turned down", body: `${req.auth.name} still manages the family and objected.` });
    return {};
  });
}

async function notifyOwner(q: Queryable, familyId: string, n: { title: string; body: string }) {
  const o = (await q.query("select user_id from family_members where family_id = $1 and role = 'owner'", [familyId])).rows[0];
  if (o) await notify(q, o.user_id, { type: "claim", ...n, email: true });
}

/** Ends an open claim and has Didit erase the documents. Returns false if it was already decided. */
async function close(ctx: Ctx, claimId: string, status: "cancelled" | "rejected") {
  return ctx.db.tx(async (q) => {
    const r = await q.query("update claims set status = $2, decided_at = now() where id = $1 and status in ('identity', 'waiting')", [claimId, status]);
    if (r.rowCount) await eraseDocuments(q, "claim", claimId);
    return Boolean(r.rowCount);
  });
}

/** Applies a status that was read from Didit's API. Repeating it changes nothing. */
export async function applyCheck(ctx: Ctx, sessionId: string, status: string) {
  await ctx.db.tx(async (q) => {
    const c = (
      await q.query(
        `select c.id, c.status, c.family_id, c.claimant_id, u.name from identity_checks i
           join claims c on c.id = i.claim_id join users u on u.id = c.claimant_id where i.session_id = $1 for update of c, i`,
        [sessionId],
      )
    ).rows[0];
    if (!c) return;
    await q.query("update identity_checks set status = $2, updated_at = now() where session_id = $1", [sessionId, status]);
    if (c.status !== "identity") return;
    if (status === "Approved") {
      const days = ctx.cfg.claimWaitDays;
      await q.query("update claims set status = 'waiting', objection_until = now() + make_interval(days => $2) where id = $1", [c.id, days]);
      await notify(q, c.claimant_id, { type: "claim", title: "Your identity is confirmed", body: `The owner now has ${days} days to object. After that the family is yours.` });
      await notifyOwner(q, c.family_id, {
        title: `${c.name} will take over your family in ${days} days`,
        body: "Their identity was confirmed. If you still manage the family, open SpyCheck and choose Object.",
      });
    } else if (status === "Declined") {
      await q.query("update claims set status = 'rejected', decided_at = now() where id = $1", [c.id]);
      await eraseDocuments(q, "claim", c.id);
      await notify(q, c.claimant_id, { type: "claim", title: "Your identity could not be confirmed", body: "The claim was closed. You can start a new one." });
    }
  });
}

/** Hands over families whose waiting time has passed without an objection. */
export async function settleClaims(ctx: Ctx) {
  const due = await ctx.db.query("select id from claims where status = 'waiting' and objection_until < now()");
  for (const { id } of due.rows) {
    await ctx.db.tx(async (q) => {
      const c = (await q.query("select * from claims where id = $1 and status = 'waiting' for update", [id])).rows[0];
      if (!c) return;
      const owner = (await q.query("select user_id from family_members where family_id = $1 and role = 'owner' for update", [c.family_id])).rows[0];
      if (owner) await q.query("update family_members set role = 'member' where user_id = $1", [owner.user_id]);
      await q.query("update family_members set role = 'owner' where user_id = $1 and family_id = $2", [c.claimant_id, c.family_id]);
      await q.query("update claims set status = 'approved', decided_at = now() where id = $1", [id]);
      await eraseDocuments(q, "claim", id);
      await notify(q, c.claimant_id, { type: "claim", title: "You now manage the family", body: "The waiting time passed without an objection.", email: true });
      if (owner) await notify(q, owner.user_id, { type: "claim", title: "You no longer manage the family", body: "A helper took over after the waiting time. You are still a member.", email: true });
    });
  }
}
