import type { FastifyInstance } from "fastify";
import { z } from "zod";
import { ApiError, type Ctx, fields, limit, parse, uuidParam } from "./context.ts";
import { isUniqueViolation, type Queryable } from "./db.ts";
import { cancelClaims, eraseDocuments } from "./erase.ts";
import { notify } from "./notify.ts";
import { planOf } from "./plans.ts";
import { cleanInviteCode, hashToken, newInviteCode } from "./security.ts";

export type Membership = { family_id: string; role: "owner" | "helper" | "member"; share: boolean; name: string };

export async function membership(q: Queryable, userId: string): Promise<Membership | undefined> {
  const r = await q.query<Membership>(
    "select m.family_id, m.role, m.share, f.name from family_members m join families f on f.id = m.family_id where m.user_id = $1",
    [userId],
  );
  return r.rows[0];
}

const alreadyIn = () => new ApiError(409, "in_family", "You are already in a family. Leave it first.");
const badInvite = () => new ApiError(404, "bad_invite", "This invitation is wrong, used or expired. Ask for a new one.");

export function familyRoutes(app: FastifyInstance, ctx: Ctx) {
  const mine = async (q: Queryable, userId: string) => {
    const m = await membership(q, userId);
    if (!m) throw new ApiError(404, "no_family", "You are not in a family.");
    return m;
  };
  const owned = async (q: Queryable, userId: string) => {
    const m = await mine(q, userId);
    if (m.role !== "owner") throw new ApiError(403, "not_owner", "Only the family owner can do this.");
    return m;
  };

  app.get("/family", async (req) => {
    const m = await membership(ctx.db, req.auth.userId);
    if (!m) return { family: null };
    const members = await ctx.db.query(
      `select m.user_id as "userId", u.name, m.role, m.share, m.joined_at as "joinedAt",
              case when m.share then coalesce((
                select json_agg(json_build_object('device', s.device_name, 'level', d.level, 'danger', d.danger, 'review', d.review,
                                                  'monitoring', d.monitoring, 'scannedAt', d.scanned_at) order by d.updated_at desc)
                  from sessions s join device_status d on d.session_id = s.id where s.user_id = m.user_id), '[]'::json)
              end as devices
         from family_members m join users u on u.id = m.user_id where m.family_id = $1
        order by (m.role = 'owner') desc, m.joined_at`,
      [m.family_id],
    );
    const invites =
      m.role === "owner"
        ? (
            await ctx.db.query(
              `select id, email, role, expires_at as "expiresAt" from family_invites where family_id = $1 and expires_at > now() order by created_at desc`,
              [m.family_id],
            )
          ).rows
        : [];
    return { family: { id: m.family_id, name: m.name, role: m.role, share: m.share, me: req.auth.userId, members: members.rows, invites } };
  });

  app.post("/family", async (req) => {
    const { name } = parse(z.object({ name: fields.name }), req.body);
    return ctx.db.tx(async (q) => {
      if (!(await planOf(ctx, q, req.auth.userId)).limits.familySize) throw new ApiError(402, "needs_plan", "Creating a family is part of the Family plan.");
      const f = (await q.query("insert into families (name) values ($1) returning id", [name])).rows[0]!;
      try {
        await q.query("insert into family_members (user_id, family_id, role) values ($1, $2, 'owner')", [req.auth.userId, f.id]);
      } catch (e) {
        throw isUniqueViolation(e) ? alreadyIn() : e;
      }
      return { id: f.id };
    });
  });

  app.delete("/family", async (req) => {
    await ctx.db.tx(async (q) => {
      const m = await owned(q, req.auth.userId);
      const rest = await q.query("select user_id from family_members where family_id = $1 and user_id <> $2", [m.family_id, req.auth.userId]);
      for (const r of rest.rows) await notify(q, r.user_id, { type: "family", title: "Your family group has ended", body: `${req.auth.name} closed ${m.name}.` });
      await eraseDocuments(q, "family", m.family_id);
      await q.query("delete from families where id = $1", [m.family_id]);
    });
    return {};
  });

  // ---- invitations ----

  app.post("/family/invites", async (req) => {
    const b = parse(z.object({ email: fields.email.nullish(), role: z.enum(["helper", "member"]).default("member") }), req.body);
    limit(ctx, `invite:${req.auth.userId}`, 20, 3600);
    const code = newInviteCode();
    const invite = await ctx.db.tx(async (q) => {
      const m = await owned(q, req.auth.userId);
      await q.query("select 1 from families where id = $1 for update", [m.family_id]);
      const max = (await planOf(ctx, q, req.auth.userId)).limits.familySize;
      if (!max) throw new ApiError(402, "needs_plan", "Inviting people needs the Family plan.");
      const n = (
        await q.query(
          `select (select count(*) from family_members where family_id = $1)::int + (select count(*) from family_invites where family_id = $1 and expires_at > now())::int as n`,
          [m.family_id],
        )
      ).rows[0]!.n;
      if (n >= max) throw new ApiError(409, "family_full", `A family can have ${max} people, including open invitations.`);
      const row = (
        await q.query(
          `insert into family_invites (family_id, created_by, email, role, code_hash, expires_at) values ($1, $2, $3, $4, $5, now() + interval '7 days') returning id, expires_at as "expiresAt"`,
          [m.family_id, req.auth.userId, b.email ?? null, b.role, hashToken(code)],
        )
      ).rows[0]!;
      return { id: row.id as string, expiresAt: row.expiresAt as Date, family: m.name };
    });
    const link = `${ctx.cfg.publicUrl}/invite/${code}`;
    if (b.email) {
      ctx.mail
        ?.send({
          to: b.email,
          subject: `${req.auth.name} invites you to a SpyCheck family`,
          text: `${req.auth.name} invites you to join "${invite.family}" on SpyCheck.\n\nOpen this link on your phone, or enter the code ${code} in the app:\n${link}\n\nJoining shares nothing by itself. You decide whether the family can see if your phone passed its security check, and you can stop at any time.\n\nDo not know this person? Ignore this email.`,
        })
        .catch((e) => console.error("mail failed:", e.message));
    }
    return { id: invite.id, code, link, expiresAt: invite.expiresAt };
  });

  app.delete("/family/invites/:id", async (req) => {
    const m = await owned(ctx.db, req.auth.userId);
    await ctx.db.query("delete from family_invites where family_id = $1 and id = $2", [m.family_id, uuidParam(req)]);
    return {};
  });

  const findInvite = async (q: Queryable, userId: string, email: string, raw: string, lock = "") => {
    limit(ctx, `join:${userId}`, 20, 900);
    const i = (await q.query(`select * from family_invites where code_hash = $1 and expires_at > now() ${lock}`, [hashToken(cleanInviteCode(raw))])).rows[0];
    // An invitation sent to an address only works for the account with that address.
    if (!i || (i.email && i.email !== email)) throw badInvite();
    return i;
  };
  const codeBody = z.object({ code: z.string().max(40) });

  /** Shows who is behind an invitation before anyone joins. */
  app.post("/invites/preview", async (req) => {
    const i = await findInvite(ctx.db, req.auth.userId, req.auth.email, parse(codeBody, req.body).code);
    const r = await ctx.db.query(
      `select f.name as family, u.name as owner, u.email as "ownerEmail", (select count(*)::int from family_members where family_id = f.id) as members
         from families f join family_members m on m.family_id = f.id and m.role = 'owner' join users u on u.id = m.user_id where f.id = $1`,
      [i.family_id],
    );
    return { ...r.rows[0], role: i.role };
  });

  app.post("/invites/accept", async (req) => {
    const b = parse(codeBody.extend({ share: z.boolean().default(false) }), req.body);
    await ctx.db.tx(async (q) => {
      const i = await findInvite(q, req.auth.userId, req.auth.email, b.code, "for update");
      try {
        await q.query("insert into family_members (user_id, family_id, role, share) values ($1, $2, $3, $4)", [req.auth.userId, i.family_id, i.role, b.share]);
      } catch (e) {
        throw isUniqueViolation(e) ? alreadyIn() : e;
      }
      await q.query("delete from family_invites where id = $1", [i.id]);
      const owner = (await q.query("select user_id from family_members where family_id = $1 and role = 'owner'", [i.family_id])).rows[0];
      if (owner) await notify(q, owner.user_id, { type: "family", title: `${req.auth.name} joined your family`, body: "They accepted your invitation." });
    });
    return {};
  });

  // ---- members ----

  /** Sharing is the member's own choice. Nobody else can switch it on, not even the owner. */
  app.put("/family/sharing", async (req) => {
    const { share } = parse(z.object({ share: z.boolean() }), req.body);
    await mine(ctx.db, req.auth.userId);
    await ctx.db.query("update family_members set share = $2 where user_id = $1", [req.auth.userId, share]);
    return {};
  });

  app.put("/family/members/:id", async (req) => {
    const { role } = parse(z.object({ role: z.enum(["helper", "member"]) }), req.body);
    const m = await owned(ctx.db, req.auth.userId);
    const r = await ctx.db.query("update family_members set role = $3 where family_id = $1 and user_id = $2 and role <> 'owner'", [m.family_id, uuidParam(req), role]);
    if (!r.rowCount) throw new ApiError(404, "not_found", "That person is not in your family.");
    return {};
  });

  app.delete("/family/members/:id", async (req) => {
    const id = uuidParam(req);
    await ctx.db.tx(async (q) => {
      const m = await mine(q, req.auth.userId);
      const self = id === req.auth.userId;
      if (self && m.role === "owner") throw new ApiError(409, "owner_stays", "The owner cannot leave. Close the family instead.");
      if (!self && m.role !== "owner") throw new ApiError(403, "not_owner", "Only the family owner can do this.");
      const r = await q.query("delete from family_members where family_id = $1 and user_id = $2 returning user_id", [m.family_id, id]);
      if (!r.rowCount) throw new ApiError(404, "not_found", "That person is not in your family.");
      await cancelClaims(q, m.family_id, id);
      if (self) {
        const owner = (await q.query("select user_id from family_members where family_id = $1 and role = 'owner'", [m.family_id])).rows[0];
        if (owner) await notify(q, owner.user_id, { type: "family", title: `${req.auth.name} left your family`, body: "They no longer share anything with you." });
      } else {
        await notify(q, id, { type: "family", title: `You were removed from ${m.name}`, body: "You no longer share anything with this family." });
      }
    });
    return {};
  });

  /** The phone reports its latest check. It reaches the family only while sharing is on. */
  app.put("/status", async (req) => {
    const b = parse(
      z.object({
        level: z.enum(["OK", "REVIEW", "DANGER"]),
        danger: z.number().int().min(0).max(10_000),
        review: z.number().int().min(0).max(10_000),
        monitoring: z.boolean(),
        scannedAt: z.iso.datetime(),
      }),
      req.body,
    );
    await ctx.db.tx(async (q) => {
      const m = await membership(q, req.auth.userId);
      if (!m?.share) {
        await q.query("delete from device_status where session_id = $1", [req.auth.sessionId]);
        return;
      }
      const before = (await q.query("select level from device_status where session_id = $1 for update", [req.auth.sessionId])).rows[0];
      await q.query(
        `insert into device_status (session_id, level, danger, review, monitoring, scanned_at) values ($1, $2, $3, $4, $5, $6)
         on conflict (session_id) do update set level = excluded.level, danger = excluded.danger, review = excluded.review,
           monitoring = excluded.monitoring, scanned_at = excluded.scanned_at, updated_at = now()`,
        [req.auth.sessionId, b.level, b.danger, b.review, b.monitoring, b.scannedAt],
      );
      if (b.level === "DANGER" && before?.level !== "DANGER") {
        const helpers = await q.query("select user_id from family_members where family_id = $1 and role in ('owner', 'helper') and user_id <> $2", [m.family_id, req.auth.userId]);
        for (const h of helpers.rows) {
          await notify(q, h.user_id, { type: "danger", title: `${req.auth.name}'s phone needs attention`, body: `A security check on ${req.auth.device} found something dangerous. Talk to them in person or call.` });
        }
      }
    });
    return {};
  });
}
